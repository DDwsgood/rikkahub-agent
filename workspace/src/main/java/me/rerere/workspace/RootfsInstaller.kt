package me.rerere.workspace

import java.io.BufferedInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.GZIPInputStream
import kotlin.concurrent.withLock
import org.tukaani.xz.XZInputStream

class RootfsInstaller(
    private val manager: WorkspaceManager,
    private val patcher: RootfsPatcher = RootfsPatcher(),
    private val patchAction: (File) -> Unit = { patcher.patch(it) },
) {
    private val workspaceInstallLocks = ConcurrentHashMap<String, ReentrantLock>()

    private fun lockForWorkspace(root: String): ReentrantLock =
        workspaceInstallLocks.computeIfAbsent(root) { ReentrantLock() }

    /**
     * Dual-mode rootfs installer: tries a pre-bundled asset stream first (zero-network offline
     * unpack when built with `bundleCoreRootfs=true`), falling back to downloading from [url].
     * When [expectedSha256] is non-blank, the archive digest is verified before extraction.
     *
     * P1-15 safety guarantees:
     * - Serializes the ENTIRE install flow per workspace via [lockForWorkspace] (no temp/archive clashes).
     * - Uses unique per-invocation archive/staging/backup names.
     * - Downloads, verifies SHA-256, and extracts BEFORE taking the process lifecycle lock or stopping processes.
     * - Keeps the previous rootfs backup until AFTER [patcher.patch] AND post-patch validation succeed.
     * - If replacement or patching fails, attempts rollback and NEVER deletes the backup if rollback fails.
     */
    fun installFromAssetOrUrl(
        root: String,
        assetName: String,
        openBundledAsset: (String) -> InputStream?,
        url: String?,
        expectedSha256: String? = null,
        onProgress: (RootfsInstallProgress) -> Unit = {},
    ) {
        lockForWorkspace(root).withLock {
            manager.ensureWorkspace(root)
            val bundled = runCatching { openBundledAsset(assetName) }.getOrNull()
            val formatSource = if (bundled != null) assetName else url.orEmpty()
            require(bundled != null || !url.isNullOrBlank()) {
                "Neither bundled rootfs asset '$assetName' nor download url is available"
            }
            val format = ArchiveFormat.fromUrl(formatSource)
            val tempDir = manager.tempDir(root)
            val nonce = UUID.randomUUID().toString().replace("-", "").take(8)
            val archive = File(tempDir, "rootfs-$nonce.${format.extension}")
            val stagingDir = File(tempDir, "rootfs-staging-$nonce")
            val backupDir = File(tempDir, "rootfs-old-$nonce")
            val failedNewDir = File(tempDir, "rootfs-failed-$nonce")
            val linuxDir = manager.linuxDir(root)
            var keepBackupForRecovery = false

            try {
                WorkspaceSafeFiles.deleteRecursivelyNoFollow(stagingDir)
                stagingDir.mkdirs()
                if (bundled != null) {
                    archive.parentFile?.mkdirs()
                    bundled.use { input ->
                        archive.outputStream().use { output ->
                            val buffer = ByteArray(BUFFER_SIZE)
                            var bytesRead = 0L
                            var lastReport = 0L
                            while (true) {
                                checkInterrupted()
                                val read = input.read(buffer)
                                if (read < 0) break
                                output.write(buffer, 0, read)
                                bytesRead += read
                                if (bytesRead - lastReport >= PROGRESS_STEP_BYTES) {
                                    lastReport = bytesRead
                                    onProgress(
                                        RootfsInstallProgress(
                                            stage = RootfsInstallStage.DOWNLOADING,
                                            bytesRead = bytesRead,
                                            totalBytes = null,
                                        )
                                    )
                                }
                            }
                        }
                    }
                } else {
                    download(url!!, archive, onProgress)
                }
                val normalizedExpected = expectedSha256?.trim()?.lowercase(Locale.ROOT).orEmpty()
                if (normalizedExpected.isNotEmpty()) {
                    val actual = sha256Hex(archive)
                    require(actual == normalizedExpected) {
                        "Rootfs SHA-256 mismatch: expected $normalizedExpected, got $actual"
                    }
                }
                extractTar(archive, stagingDir, format, onProgress)
                require(hasUsableRootfsDir(stagingDir)) {
                    "Rootfs archive does not contain a usable bin/sh"
                }

                manager.withProcessLifecycleLock {
                    manager.killAllForeground(root)
                    manager.killAllBackground(root)
                    manager.closeAllManagedProcesses(root)
                    WorkspaceSafeFiles.deleteRecursivelyNoFollow(backupDir)
                    val hadOldRootfs = linuxDir.exists()
                    if (hadOldRootfs && !linuxDir.renameTo(backupDir)) {
                        throw IOException("Failed to preserve existing rootfs before replacement")
                    }
                    if (!stagingDir.renameTo(linuxDir)) {
                        val restored = !hadOldRootfs || (backupDir.exists() && backupDir.renameTo(linuxDir))
                        if (!restored && backupDir.exists()) {
                            keepBackupForRecovery = true
                        }
                        throw IOException(
                            "Failed to move rootfs into workspace" +
                                if (restored) " (previous rootfs restored)"
                                else " (previous rootfs preserved at ${backupDir.name})"
                        )
                    }
                    try {
                        patchAction(linuxDir)
                        require(hasUsableRootfsDir(linuxDir)) {
                            "Patched rootfs validation failed (missing bin/sh)"
                        }
                    } catch (patchErr: Throwable) {
                        if (hadOldRootfs && backupDir.exists()) {
                            val movedAside = !linuxDir.exists() || linuxDir.renameTo(failedNewDir)
                            val restored = movedAside && backupDir.renameTo(linuxDir)
                            if (!restored && backupDir.exists()) {
                                keepBackupForRecovery = true
                            }
                        }
                        throw patchErr
                    }
                    // Only remove the last known-good backup AFTER replacement + patch + validation all passed.
                    WorkspaceSafeFiles.deleteRecursivelyNoFollow(backupDir)
                    onProgress(RootfsInstallProgress(stage = RootfsInstallStage.INSTALLED))
                }
            } finally {
                archive.delete()
                WorkspaceSafeFiles.deleteRecursivelyNoFollow(stagingDir)
                WorkspaceSafeFiles.deleteRecursivelyNoFollow(failedNewDir)
                if (!keepBackupForRecovery) {
                    WorkspaceSafeFiles.deleteRecursivelyNoFollow(backupDir)
                }
            }
        }
    }

    private fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(BUFFER_SIZE)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun install(
        root: String,
        url: String,
        onProgress: (RootfsInstallProgress) -> Unit = {},
    ) {
        require(url.isNotBlank()) { "Rootfs download url is required" }
        installFromAssetOrUrl(
            root = root,
            assetName = "",
            openBundledAsset = { null },
            url = url,
            expectedSha256 = null,
            onProgress = onProgress,
        )
    }

    private fun download(
        url: String,
        target: File,
        onProgress: (RootfsInstallProgress) -> Unit,
    ) {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = CONNECT_TIMEOUT_MS
        connection.readTimeout = READ_TIMEOUT_MS
        connection.instanceFollowRedirects = true
        try {
            val code = connection.responseCode
            require(code in 200..299) { "Rootfs download failed: HTTP $code" }
            val totalBytes = connection.contentLengthLong.takeIf { it > 0 }
            target.parentFile?.mkdirs()
            connection.inputStream.use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    var bytesRead = 0L
                    var lastReportBytes = 0L
                    while (true) {
                        checkInterrupted()
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        bytesRead += read
                        if (bytesRead - lastReportBytes >= PROGRESS_STEP_BYTES || bytesRead == totalBytes) {
                            lastReportBytes = bytesRead
                            onProgress(
                                RootfsInstallProgress(
                                    stage = RootfsInstallStage.DOWNLOADING,
                                    bytesRead = bytesRead,
                                    totalBytes = totalBytes,
                                )
                            )
                        }
                    }
                    if (bytesRead == 0L) {
                        onProgress(
                            RootfsInstallProgress(
                                stage = RootfsInstallStage.DOWNLOADING,
                                bytesRead = 0,
                                totalBytes = totalBytes,
                            )
                        )
                    }
                }
            }
        } finally {
            connection.disconnect()
        }
    }

    internal fun extractTar(
        archive: File,
        targetDir: File,
        format: ArchiveFormat = ArchiveFormat.fromFile(archive),
        onProgress: (RootfsInstallProgress) -> Unit,
    ) {
        format.wrapStream(BufferedInputStream(archive.inputStream())).use { input ->
            var entries = 0
            var pendingName: String? = null
            var pendingLinkName: String? = null
            while (true) {
                checkInterrupted()
                val rawHeader = input.readTarHeader() ?: break
                val header = rawHeader.copy(
                    name = pendingName ?: rawHeader.name,
                    linkName = pendingLinkName ?: rawHeader.linkName,
                )
                pendingName = null
                pendingLinkName = null
                if (header.name.isBlank()) {
                    input.skipFully(header.size.paddedTarSize())
                    continue
                }
                if (header.type == TarEntryType.LONG_NAME) {
                    pendingName = input.readExactly(header.size).toString(Charsets.UTF_8).trimEnd('\u0000', '\n')
                    input.skipFully(header.size.paddingSize())
                    continue
                }
                if (header.type == TarEntryType.LONG_LINK) {
                    pendingLinkName = input.readExactly(header.size).toString(Charsets.UTF_8).trimEnd('\u0000', '\n')
                    input.skipFully(header.size.paddingSize())
                    continue
                }
                if (header.type == TarEntryType.PAX) {
                    val pax = parsePax(input.readExactly(header.size).toString(Charsets.UTF_8))
                    pendingName = pax["path"]
                    pendingLinkName = pax["linkpath"]
                    input.skipFully(header.size.paddingSize())
                    continue
                }
                val target = targetDir.safeResolve(header.name)
                target.parentFile?.mkdirs()
                when (header.type) {
                    TarEntryType.DIRECTORY -> target.mkdirs()
                    TarEntryType.SYMLINK -> createSymlink(targetDir, target, header.linkName)
                    TarEntryType.HARDLINK -> createHardLink(targetDir, target, header.linkName)
                    TarEntryType.FILE -> {
                        target.outputStream().use { output ->
                            input.copyExactly(output, header.size)
                        }
                        target.applyMode(header.mode)
                    }

                    // LONG_NAME/LONG_LINK/PAX 已在上方 continue, 这里只有 OTHER 可达;
                    // 数据区统一由下方的非 FILE skip 跳过, 这里再 skip 会双重跳过导致后续 header 错位
                    TarEntryType.LONG_NAME,
                    TarEntryType.LONG_LINK,
                    TarEntryType.PAX,
                    TarEntryType.OTHER -> Unit
                }
                if (header.type != TarEntryType.FILE) {
                    input.skipFully(header.size)
                }
                input.skipFully(header.size.paddingSize())
                if (header.modTime > 0 && header.type != TarEntryType.SYMLINK) {
                    target.setLastModified(header.modTime * 1000)
                }
                entries++
                onProgress(
                    RootfsInstallProgress(
                        stage = RootfsInstallStage.EXTRACTING,
                        entriesExtracted = entries,
                        currentEntry = header.name,
                    )
                )
            }
        }
    }

    private fun createSymlink(root: File, target: File, linkName: String) {
        if (linkName.isBlank()) return
        val linkTarget = if (File(linkName).isAbsolute) {
            File(linkName)
        } else {
            val resolved = File(target.parentFile ?: root, linkName).canonicalFile
            val rootFile = root.canonicalFile
            require(resolved.path == rootFile.path || resolved.path.startsWith(rootFile.path + File.separator)) {
                "Symlink escapes rootfs: ${target.name}"
            }
            (target.parentFile ?: root).toPath().relativize(resolved.toPath()).toFile()
        }
        target.delete()
        Files.createSymbolicLink(target.toPath(), linkTarget.toPath())
    }

    private fun createHardLink(root: File, target: File, linkName: String) {
        if (linkName.isBlank()) return
        val source = root.safeResolve(linkName)
        if (!source.exists()) return
        target.delete()
        runCatching {
            Files.createLink(target.toPath(), source.toPath())
        }.recoverCatching { error ->
            if (error !is IOException &&
                error !is UnsupportedOperationException &&
                error !is SecurityException
            ) {
                throw error
            }
            source.copyTo(target, overwrite = true)
            target.setReadable(source.canRead(), false)
            target.setWritable(source.canWrite(), true)
            target.setExecutable(source.canExecute(), false)
        }.getOrThrow()
    }

    private fun InputStream.readTarHeader(): TarHeader? {
        val header = ByteArray(TAR_BLOCK_SIZE)
        val read = readFullyOrEnd(header)
        if (read == 0) return null
        if (read < TAR_BLOCK_SIZE) throw EOFException("Unexpected EOF while reading tar header")
        if (header.all { it == 0.toByte() }) return null

        val name = header.string(0, 100)
        val prefix = header.string(345, 155)
        val fullName = listOf(prefix, name)
            .filter { it.isNotBlank() }
            .joinToString("/")
        return TarHeader(
            name = normalizeTarPath(fullName),
            mode = header.octal(100, 8).toInt(),
            size = header.octal(124, 12),
            modTime = header.octal(136, 12),
            type = when (header[156].toInt().toChar()) {
                '0', '\u0000' -> TarEntryType.FILE
                '5' -> TarEntryType.DIRECTORY
                '2' -> TarEntryType.SYMLINK
                '1' -> TarEntryType.HARDLINK
                'L' -> TarEntryType.LONG_NAME
                'K' -> TarEntryType.LONG_LINK
                'x' -> TarEntryType.PAX
                else -> TarEntryType.OTHER
            },
            linkName = header.string(157, 100),
        )
    }

    private fun parsePax(text: String): Map<String, String> {
        val result = mutableMapOf<String, String>()
        var index = 0
        while (index < text.length) {
            val space = text.indexOf(' ', index)
            if (space < 0) break
            val length = text.substring(index, space).toIntOrNull() ?: break
            val end = (index + length).coerceAtMost(text.length)
            val record = text.substring(space + 1, end).trimEnd('\n')
            val equals = record.indexOf('=')
            if (equals > 0) {
                result[record.substring(0, equals)] = record.substring(equals + 1)
            }
            index += length
        }
        return result
    }

    // 协程取消时调用方通过 runInterruptible 将取消转成线程中断, 这里在阻塞循环中检测并尽早退出,
    // 避免离开页面后仍继续下载/解压并向已清空的 StateFlow 推送进度
    private fun checkInterrupted() {
        if (Thread.currentThread().isInterrupted) {
            throw InterruptedException("Rootfs install cancelled")
        }
    }

    private fun InputStream.copyExactly(output: java.io.OutputStream, bytes: Long) {
        val buffer = ByteArray(BUFFER_SIZE)
        var remaining = bytes
        while (remaining > 0) {
            checkInterrupted()
            val read = read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (read < 0) throw EOFException("Unexpected EOF while extracting tar entry")
            output.write(buffer, 0, read)
            remaining -= read
        }
    }

    private fun InputStream.readExactly(bytes: Long): ByteArray {
        // 只用于 LONG_NAME/LONG_LINK/PAX 这类元数据条目; 正常路径不过几 KB,
        // 加一个硬上限防止恶意归档声明巨型 size 直接撑爆内存
        require(bytes <= MAX_META_ENTRY_BYTES) { "Tar meta entry is too large to buffer: $bytes" }
        val buffer = ByteArray(bytes.toInt())
        val read = readFullyOrEnd(buffer)
        if (read != buffer.size) throw EOFException("Unexpected EOF while reading tar entry")
        return buffer
    }

    private fun InputStream.skipFully(bytes: Long) {
        var remaining = bytes
        while (remaining > 0) {
            checkInterrupted()
            val skipped = skip(remaining)
            if (skipped > 0) {
                remaining -= skipped
            } else if (read() >= 0) {
                remaining--
            } else {
                throw EOFException("Unexpected EOF while skipping tar data")
            }
        }
    }

    private fun InputStream.readFullyOrEnd(buffer: ByteArray): Int {
        var offset = 0
        while (offset < buffer.size) {
            val read = read(buffer, offset, buffer.size - offset)
            if (read < 0) break
            offset += read
        }
        return offset
    }

    private fun File.safeResolve(path: String): File {
        val normalized = normalizeTarPath(path)
        val root = canonicalFile
        val target = File(root, normalized).canonicalFile
        require(target.path == root.path || target.path.startsWith(root.path + File.separator)) {
            "Rootfs entry escapes target directory: $path"
        }
        return target
    }

    private fun File.applyMode(mode: Int) {
        setReadable(mode and 0b100_000_000 != 0, false)
        setWritable(mode and 0b010_000_000 != 0, true)
        setExecutable(mode and 0b001_000_000 != 0, false)
    }

    private fun normalizeTarPath(path: String): String {
        val normalized = path
            .replace('\\', '/')
            .trim()
            .trimStart('/')
            .removePrefix("./")
        require(normalized.isNotBlank()) { "Rootfs entry path is blank" }
        require(!normalized.contains('\u0000')) { "Rootfs entry path contains invalid character" }
        require(normalized.split('/').none { it == ".." }) { "Rootfs entry escapes target directory: $path" }
        return normalized
    }

    private fun ByteArray.string(offset: Int, length: Int): String {
        val end = (offset until offset + length)
            .firstOrNull { this[it] == 0.toByte() }
            ?: (offset + length)
        return copyOfRange(offset, end).toString(Charsets.UTF_8).trim()
    }

    private fun ByteArray.octal(offset: Int, length: Int): Long {
        val value = string(offset, length)
            .trim()
            .lowercase(Locale.US)
            .trimEnd('\u0000')
        return if (value.isBlank()) 0L else value.toLong(8)
    }

    private fun Long.paddingSize(): Long = (TAR_BLOCK_SIZE - (this % TAR_BLOCK_SIZE)).let {
        if (it == TAR_BLOCK_SIZE.toLong()) 0L else it
    }

    private fun Long.paddedTarSize(): Long = this + paddingSize()

    private data class TarHeader(
        val name: String,
        val mode: Int,
        val size: Long,
        val modTime: Long,
        val type: TarEntryType,
        val linkName: String,
    )

    private enum class TarEntryType {
        FILE,
        DIRECTORY,
        SYMLINK,
        HARDLINK,
        LONG_NAME,
        LONG_LINK,
        PAX,
        OTHER,
    }

    enum class ArchiveFormat(val extension: String) {
        TAR_GZ("tar.gz") {
            override fun wrapStream(input: InputStream): InputStream = GZIPInputStream(input)
        },
        TAR_XZ("tar.xz") {
            override fun wrapStream(input: InputStream): InputStream = XZInputStream(input)
        };

        abstract fun wrapStream(input: InputStream): InputStream

        companion object {
            fun fromUrl(url: String): ArchiveFormat {
                val path = url.substringBefore('?').substringBefore('#')
                return when {
                    path.endsWith(".tar.xz") || path.endsWith(".txz") -> TAR_XZ
                    else -> TAR_GZ
                }
            }

            fun fromFile(file: File): ArchiveFormat = fromUrl(file.name)
        }
    }

    companion object {
        private const val TAR_BLOCK_SIZE = 512
        private const val BUFFER_SIZE = 64 * 1024
        private const val MAX_META_ENTRY_BYTES = 1024L * 1024
        private const val PROGRESS_STEP_BYTES = 512 * 1024
        private const val CONNECT_TIMEOUT_MS = 30_000
        private const val READ_TIMEOUT_MS = 60_000
    }
}

/**
 * [linuxDir] 是否是一个可用的 rootfs: 存在 bin/sh(普通文件或符号链接皆可;
 * 指向 rootfs 内相对路径的符号链接此处尚未就位, 故只看链接本身是否存在)。
 * 解压后、替换旧 rootfs 前校验, 也是单测直接覆盖的判定点。
 */
internal fun hasUsableRootfsDir(linuxDir: File): Boolean {
    val sh = File(linuxDir, "bin/sh").toPath()
    return Files.isRegularFile(sh) || Files.isSymbolicLink(sh)
}
