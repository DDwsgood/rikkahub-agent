package me.rerere.workspace

import java.io.File
import java.nio.ByteBuffer
import java.nio.file.AccessDeniedException
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID

class RootfsPatcher {
    fun patch(
        linuxDir: File,
        options: RootfsPatchOptions = RootfsPatchOptions(),
        recoverableGeneratedFiles: Boolean = false,
    ) = synchronized(patchLock) {
        // Fail closed when /etc is missing, a symlink, or not a directory: silently returning
        // would leave an unpatched/DNS-less rootfs (and hid missing private overlay dirs).
        val etcAttrs = try {
            WorkspaceSafeFiles.statEntryNoFollow(linuxDir, "etc", "/etc")
        } catch (e: NoSuchFileException) {
            throw IllegalArgumentException("Rootfs /etc is missing; refusing to patch: ${linuxDir.name}", e)
        }
        require(!etcAttrs.isSymbolicLink) { "Rootfs /etc is a symbolic link; refusing to patch" }
        require(etcAttrs.isDirectory) { "Rootfs /etc is not a directory: ${linuxDir.name}" }
        // PRoot runs under the app UID. Never chmod a guest-controlled pathname.
        // 客机 /tmp 由 ProotShellRunner/TerminalSession 绑定到应用私有的 <workspace>/tmp/guest,
        // 启动清理也只清 rootfs tmp/var/tmp 内容而不重建 0777; 故不移植上游对 rootfs tmp 的
        // 宿主机 chmod 1777 (宿主路径会跟随客机软链接, 且没有 world-writable 目录需要粘滞位)。
        for (path in listOf("tmp", "var/tmp", "root")) {
            WorkspaceSafeFiles.withPinnedDir(linuxDir, path.split('/'), createMissing = true) { _, _ -> }
        }
        val signature = options.signature()
        val marker = readConfig(linuxDir, MARKER_FILE, recoverableGeneratedFiles)?.trim()
        if (marker == signature) {
            if (!recoverableGeneratedFiles) return@synchronized
            // Task-private overlay: keep healing generated/patched files even when the signature
            // marker is intact (e.g. guest chmod 000/mkdir/symlink on /etc/hosts, /etc/default/locale,
            // resolv.conf or the marker's sibling generated files). The idempotent ensure* calls
            // only rewrite when an entry is missing/tampered/content needs updating; this adds a
            // handful of pinned NOFOLLOW reads per scratch command, traded for guaranteed
            // self-healing (can be collapsed into a single pinned traversal in a future pass).
            ensureRootfsDns(linuxDir, options.nameservers, recoverableGeneratedFiles)
            ensureAlpineCommunityRepo(linuxDir, recoverableGeneratedFiles)
            ensureHosts(linuxDir, options.hostname, recoverableGeneratedFiles)
            ensureHostname(linuxDir, options.hostname, recoverableGeneratedFiles)
            ensureLocale(linuxDir, options.locale, recoverableGeneratedFiles)
            ensureGroupNames(
                linuxDir,
                options.groupIds.ifEmpty { currentSupplementaryGroupIds() },
                recoverableGeneratedFiles,
            )
            return@synchronized
        }
        ensureRootfsDns(linuxDir, options.nameservers, recoverableGeneratedFiles)
        ensureAlpineCommunityRepo(linuxDir, recoverableGeneratedFiles)
        ensureHosts(linuxDir, options.hostname, recoverableGeneratedFiles)
        ensureHostname(linuxDir, options.hostname, recoverableGeneratedFiles)
        ensureLocale(linuxDir, options.locale, recoverableGeneratedFiles)
        ensureGroupNames(
            linuxDir,
            options.groupIds.ifEmpty { currentSupplementaryGroupIds() },
            recoverableGeneratedFiles,
        )
        writeAtomically(linuxDir, MARKER_FILE, "$signature\n", recoverableGeneratedFiles)
    }

    // A distro may ship resolv.conf as a symlink. Ignore linked leaves and replace
    // the directory entry itself on write. Never follow a linked ancestor.
    // In task-private overlay mode (recoverableGeneratedFiles = true) damaged generated entries
    // (chmod 000 regular files, directories, FIFOs) are treated as needing regeneration; shared
    // workspace rootfs patching keeps failing closed.
    private fun readConfig(root: File, name: String, recoverable: Boolean = false): String? = try {
        val segments = name.split('/')
        WorkspaceSafeFiles.withPinnedDir(root, listOf("etc") + segments.dropLast(1)) { dir, path ->
            val leaf = path.fileSystem.getPath(segments.last())
            val attrs = dir.getFileAttributeView(leaf, BasicFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
                .readAttributes()
            if (attrs.isSymbolicLink) return@withPinnedDir null
            require(attrs.isRegularFile && attrs.size() <= MAX_CONFIG_BYTES) { "Invalid rootfs config: $name" }
            dir.newByteChannel(leaf, setOf(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)).use { channel ->
                val buffer = ByteBuffer.allocate(attrs.size().toInt() + 1)
                while (buffer.hasRemaining() && channel.read(buffer) >= 0) { /* bounded read */ }
                check(buffer.position().toLong() == attrs.size()) { "Rootfs config changed during patch: $name" }
                String(buffer.array(), 0, buffer.position(), Charsets.UTF_8)
            }
        }
    } catch (_: NoSuchFileException) {
        null
    } catch (e: AccessDeniedException) {
        if (recoverable) null else throw e
    } catch (e: IllegalArgumentException) {
        if (recoverable) null else throw e
    }

    private fun writeAtomically(
        root: File,
        name: String,
        content: String,
        recoverable: Boolean = false,
    ) {
        if (recoverable) {
            // Task-private generated config: pinned FD-relative temp+rename replacement that
            // safely replaces 000 regular files, symlinks, and (restricted) directory leaves
            // without following symlinks or writing outside /etc.
            WorkspaceSafeFiles.replaceFileNoFollowWithMeta(
                root = root,
                relPath = "etc/$name",
                bytes = content.toByteArray(Charsets.UTF_8),
                displayPath = "/etc/$name",
                permissions = PosixFilePermissions.fromString(TASK_CONFIG_FILE_MODE),
            )
            return
        }
        val segments = name.split('/')
        WorkspaceSafeFiles.withPinnedDir(root, listOf("etc") + segments.dropLast(1), createMissing = true) { dir, path ->
            val leaf = path.fileSystem.getPath(segments.last())
            val tmp = path.fileSystem.getPath(".rk-patch-${UUID.randomUUID()}")
            val options = setOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
            val channel = dir.newByteChannel(tmp, options)
            try {
                channel.use {
                    val bytes = ByteBuffer.wrap(content.toByteArray())
                    while (bytes.hasRemaining()) it.write(bytes)
                }
                dir.move(tmp, dir, leaf)
            } catch (failure: Throwable) {
                runCatching { dir.deleteFile(tmp) }
                throw failure
            }
        }
    }

    private fun entryExistsNoFollow(root: File, name: String): Boolean {
        val segments = name.split('/')
        return try {
            WorkspaceSafeFiles.withPinnedDir(root, listOf("etc") + segments.dropLast(1)) { dir, path ->
                val leaf = path.fileSystem.getPath(segments.last())
                try {
                    dir.getFileAttributeView(leaf, BasicFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
                        .readAttributes()
                    true
                } catch (_: NoSuchFileException) {
                    false
                }
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun ensureRootfsDns(
        root: File,
        nameservers: List<String>,
        recoverable: Boolean = false,
    ) {
        val current = readConfig(root, "resolv.conf", recoverable)
        val configured = current.orEmpty().lineSequence()
            .filter { it.trimStart().startsWith("nameserver ") }
            .any { line ->
                val server = line.trim().removePrefix("nameserver").trim()
                server.isNotBlank() && server !in LOCAL_RESOLVERS
            }
        val deviceServers = nameservers.filter { it.isNotBlank() }
        val record = readConfig(root, RESOLV_RECORD_FILE, recoverable)
        val lastWritten = record ?: readConfig(root, MARKER_FILE, recoverable)?.let { marker ->
            renderResolvConf(
                marker.substringBefore('|')
                    .split(',')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() },
            )
        }
        val unmodified = current != null && current == lastWritten
        // Without device addresses the defaults are only a first guess, never a replacement.
        if (configured && (deviceServers.isEmpty() || !unmodified)) {
            if (recoverable && record == null) {
                // Heal a tampered/missing record file even while preserving a custom resolv.conf.
                writeAtomically(
                    root,
                    RESOLV_RECORD_FILE,
                    lastWritten ?: renderResolvConf(deviceServers),
                    recoverable,
                )
            }
            return
        }

        val content = renderResolvConf(deviceServers)
        // 先记录再写入: 中途被杀时记录与文件不一致, 只会被当作用户修改而保留, 不会误覆盖。
        if (!recoverable || record != content) {
            writeAtomically(root, RESOLV_RECORD_FILE, content, recoverable)
        }
        // 原子写: 先写同目录临时文件再 rename, 进程中途被杀也不会留下半个 resolv.conf。
        // Replace the directory entry itself (never write through a symlink target).
        if (content != current) writeAtomically(root, "resolv.conf", content, recoverable)
    }

    private fun renderResolvConf(nameservers: List<String>): String = buildString {
        appendLine("# Generated by RikkaHub workspace.")
        nameservers.distinct().take(MAX_DNS_SERVERS).ifEmpty { DEFAULT_DNS_SERVERS }
            .forEach { appendLine("nameserver $it") }
        appendLine("options edns0 trust-ad")
    }

    /**
     * Alpine minirootfs often ships with only the `main` repository enabled (or `community`
     * commented out), which prevents installing common developer packages such as `ripgrep`,
     * `fd`, `jq`, and `nodejs`. Ensure the matching `community` repo is enabled when `main`
     * is present in `/etc/apk/repositories`.
     */
    private fun ensureAlpineCommunityRepo(root: File, recoverable: Boolean = false) {
        val current = readConfig(root, "apk/repositories", recoverable)
        if (current == null) {
            if (recoverable && entryExistsNoFollow(root, "apk/repositories")) {
                // A directory/symlink/unreadable entry at the generated repositories path: replace
                // it safely with an empty file so a corrupted entry cannot stick forever (Alpine
                // static reseed writes the real repositories content before this patch runs).
                writeAtomically(root, "apk/repositories", "", recoverable)
            }
            return
        }
        val lines = current.trimEnd('\n').lines()
        var changed = false
        val updated = lines.map { line ->
            val trimmed = line.trim()
            if (trimmed.startsWith("#") && trimmed.contains("/community")) {
                val uncommented = trimmed.trimStart('#').trim()
                if (uncommented.startsWith("http://") || uncommented.startsWith("https://")) {
                    changed = true
                    uncommented
                } else {
                    line
                }
            } else {
                line
            }
        }.toMutableList()

        val hasActiveCommunity = updated.any { line ->
            val t = line.trim()
            t.isNotEmpty() && !t.startsWith("#") && t.endsWith("/community")
        }
        if (!hasActiveCommunity) {
            val mainLine = updated.firstOrNull { line ->
                val t = line.trim()
                t.isNotEmpty() && !t.startsWith("#") && t.endsWith("/main")
            }?.trim()
            if (mainLine != null) {
                updated += mainLine.removeSuffix("/main") + "/community"
                changed = true
            }
        }
        if (changed) {
            writeAtomically(
                root,
                "apk/repositories",
                updated.joinToString(separator = "\n", postfix = "\n"),
                recoverable,
            )
        }
    }

    private fun ensureHosts(root: File, hostname: String, recoverable: Boolean = false) {
        val original = readConfig(root, "hosts", recoverable).orEmpty()
        val lines = original.lines()
        val hasIpv4Localhost = lines.any { line ->
            val normalized = line.substringBefore('#').trim().split(WHITESPACE_REGEX)
            normalized.firstOrNull() == "127.0.0.1" && "localhost" in normalized.drop(1)
        }
        val hasIpv6Localhost = lines.any { line ->
            val normalized = line.substringBefore('#').trim().split(WHITESPACE_REGEX)
            normalized.firstOrNull() == "::1" && "localhost" in normalized.drop(1)
        }
        if (hasIpv4Localhost && hasIpv6Localhost) return

        writeAtomically(
            root,
            "hosts",
            buildString {
                append(original)
                if (original.isNotEmpty() && !original.endsWith('\n')) {
                    appendLine()
                }
                if (!hasIpv4Localhost) {
                    append("127.0.0.1 localhost")
                    if (hostname.isNotBlank() && hostname != "localhost") {
                        append(" ")
                        append(hostname)
                    }
                    appendLine()
                }
                if (!hasIpv6Localhost) {
                    appendLine("::1 localhost ip6-localhost ip6-loopback")
                }
            },
            recoverable,
        )
    }

    private fun ensureHostname(root: File, hostname: String, recoverable: Boolean = false) {
        if (!readConfig(root, "hostname", recoverable).isNullOrBlank()) return
        writeAtomically(root, "hostname", "${hostname.ifBlank { DEFAULT_HOSTNAME }}\n", recoverable)
    }

    private fun ensureLocale(root: File, locale: String, recoverable: Boolean = false) {
        val lines = readConfig(root, "default/locale", recoverable)?.trimEnd('\n')?.lines().orEmpty().toMutableList()
        if (lines.any { it.trim().startsWith("LANG=") }) return
        lines += "LANG=$locale"
        writeAtomically(
            root,
            "default/locale",
            lines.joinToString(separator = "\n", postfix = "\n"),
            recoverable,
        )
    }

    private fun ensureGroupNames(root: File, groupIds: List<Long>, recoverable: Boolean = false) {
        val existing = readConfig(root, "group", recoverable)
        val original = existing ?: "root:x:0:\n"
        val lines = original.lines()
        val existingIds = lines.mapNotNull { line ->
            line.split(':').getOrNull(2)?.toLongOrNull()
        }.toSet()
        val existingNames = lines.mapNotNull { line ->
            line.substringBefore(':').takeIf { it.isNotBlank() }
        }.toSet()
        val additions = groupIds
            .filter { it > 0 && it !in existingIds }
            .distinct()
            .map { id ->
                val baseName = "android_gid_$id"
                val name = if (baseName in existingNames) "${baseName}_workspace" else baseName
                "$name:x:$id:"
            }
        if (existing != null && additions.isEmpty()) return
        writeAtomically(
            root,
            "group",
            buildString {
                append(original)
                if (original.isNotEmpty() && !original.endsWith('\n')) appendLine()
                additions.forEach { appendLine(it) }
            },
            recoverable,
        )
    }

    private fun currentSupplementaryGroupIds(): List<Long> {
        val status = File("/proc/self/status")
        if (!status.isFile) return emptyList()
        val groups = status.readLines().firstOrNull { it.startsWith("Groups:") } ?: return emptyList()
        return groups
            .removePrefix("Groups:")
            .trim()
            .split(WHITESPACE_REGEX)
            .mapNotNull { it.toLongOrNull() }
    }

    private companion object {
        val patchLock = Any()
        const val MAX_CONFIG_BYTES = 4 * 1024 * 1024
        const val TASK_CONFIG_FILE_MODE = "rw-r--r--"
        private const val MAX_DNS_SERVERS = 3
        private const val MARKER_FILE = ".rikkahub-patched"
        private const val RESOLV_RECORD_FILE = ".rikkahub-resolv.conf"
        private const val DEFAULT_HOSTNAME = "localhost"
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val LOCAL_RESOLVERS = setOf(
            "127.0.0.1",
            "127.0.0.53",
            "::1",
        )
        private val DEFAULT_DNS_SERVERS = listOf(
            "1.1.1.1",
            "8.8.8.8",
            "223.5.5.5",
        )
    }
}

data class RootfsPatchOptions(
    val nameservers: List<String> = emptyList(),
    val hostname: String = "localhost",
    val locale: String = "C.UTF-8",
    val groupIds: List<Long> = emptyList(),
) {
    /** patch 幂等标记的内容签名: options 任一字段变化都会触发重新 patch。 */
    internal fun signature(): String =
        listOf(
            nameservers.joinToString(","),
            hostname,
            locale,
            groupIds.joinToString(","),
        ).joinToString("|")
}
