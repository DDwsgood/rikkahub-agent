package me.rerere.rikkahub.data.ai.tools

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import me.rerere.workspace.RootfsPatchOptions
import me.rerere.workspace.RootfsPatcher
import me.rerere.workspace.WorkspaceSafeFiles

/** Maximum accepted size when seeding the standalone uv executable into task-private HOME. */
internal const val SCRATCH_UV_MAX_BYTES: Long = 64L * 1024 * 1024

private const val SCRATCH_ETC_FILE_MODE = "rw-r--r--"
private const val SCRATCH_EXECUTABLE_MODE = "rwx------"
private const val SCRATCH_APK_DB_MAX_BYTES: Long = 16L * 1024 * 1024
private const val SCRATCH_APK_DB_MAX_FILES: Int = 4096
private const val SCRATCH_DPKG_STATUS_MAX_BYTES: Long = 8L * 1024 * 1024

private data class SafeEtcCopySpec(val relPath: String, val maxBytes: Long)

/**
 * Explicit allow-list of workspace-rootfs `/etc` entries that are safe to seed into the
 * task-private `/etc`. Everything else (notably `/etc/profile`, `/etc/shadow`, `/etc/ssh`
 * private keys, `/etc/ssl/private`, package configs, user configs) is intentionally NOT copied.
 */
private val SCRATCH_SAFE_ETC_FILES: List<SafeEtcCopySpec> = listOf(
    SafeEtcCopySpec("ld.so.cache", 8L * 1024 * 1024),
    SafeEtcCopySpec("ssl/certs/ca-certificates.crt", 4L * 1024 * 1024),
    SafeEtcCopySpec("ssl/cert.pem", 4L * 1024 * 1024),
    SafeEtcCopySpec("os-release", 64L * 1024),
    SafeEtcCopySpec("alpine-release", 64L * 1024),
    SafeEtcCopySpec("debian_version", 64L * 1024),
    SafeEtcCopySpec("services", 512L * 1024),
    SafeEtcCopySpec("protocols", 512L * 1024),
)

private const val SCRATCH_ETC_PROFILE = """# Task-private scratch profile (synthesized; workspace /etc/profile is never read).
PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
export PATH
umask 022
"""

private const val SCRATCH_ETC_PASSWD = """root:x:0:0:root:/root:/bin/sh
nobody:x:65534:65534:nobody:/nonexistent:/sbin/nologin
"""

private const val SCRATCH_ETC_GROUP = """root:x:0:
nobody:x:65534:
"""

private const val SCRATCH_ETC_NSSWITCH = """passwd: files
group: files
shadow: files
hosts: files dns
"""

private enum class CopyOutcome { MISSING, COPIED, FAILED }

/**
 * Builds the task-private static overlay before the first scratch command:
 * - Synthesizes a minimal safe `/etc` (profile/passwd/group/nsswitch) and copies only an
 *   explicit allow-list of non-sensitive system files (CA bundle, ld.so cache, apk repos).
 * - Never copies workspace `/etc/profile`, `shadow`, `/etc/ssh` keys, or `/etc/ssl/private`.
 * - Copies Alpine `/lib/apk/db` and Debian/Ubuntu `/var/lib/dpkg/status` into task-private
 *   locations when present so package-manager metadata is readable and writes do not pollute
 *   the user's workspace rootfs (package installs into shared `/usr` still need care).
 * - Seeds `uv`/`fd` symlinks into the task-private `/usr/local/bin` (or private `/root/.local/bin`)
 *   from safe regular executables in the bound workspace rootfs.
 */
internal fun prepareScratchStaticOverlay(
    sourceRootfs: File,
    layout: ScratchDirLayout,
    uvMaxBytes: Long = SCRATCH_UV_MAX_BYTES,
): List<String> {
    val warnings = mutableListOf<String>()

    // Synthesized safe /etc files (no workspace /etc content is ever copied as-is).
    writeScratchEtcText(layout, "profile", SCRATCH_ETC_PROFILE)
    writeScratchEtcText(layout, "passwd", SCRATCH_ETC_PASSWD)
    writeScratchEtcText(layout, "group", SCRATCH_ETC_GROUP)
    writeScratchEtcText(layout, "nsswitch.conf", SCRATCH_ETC_NSSWITCH)

    // Explicit allow-list of safe regular files from the workspace rootfs /etc.
    for (spec in SCRATCH_SAFE_ETC_FILES) {
        copySafeRegularFileIfPresent(
            sourceRootfs = sourceRootfs,
            sourceRel = "etc/${spec.relPath}",
            destRoot = layout.etcRootDir,
            destRel = "etc/${spec.relPath}",
            maxBytes = spec.maxBytes,
            warnings = warnings,
            label = "etc/${spec.relPath}",
            fileMode = SCRATCH_ETC_FILE_MODE,
        )
    }
    val certBundle = File(layout.etcDir, "ssl/certs/ca-certificates.crt")
    val certPem = File(layout.etcDir, "ssl/cert.pem")
    if (Files.isRegularFile(certBundle.toPath(), LinkOption.NOFOLLOW_LINKS) &&
        !Files.exists(certPem.toPath(), LinkOption.NOFOLLOW_LINKS)
    ) {
        createScratchSymlink(certPem, "certs/ca-certificates.crt", warnings, "etc/ssl/cert.pem")
    }
    // Synthesize official Alpine repositories from the release version instead of copying
    // user-controlled /etc/apk/repositories (which may contain private mirror credentials).
    val alpineVersion = runCatching {
        File(layout.etcDir, "alpine-release").takeIf { it.isFile }?.readText()?.trim()
            ?.split('.')?.take(2)?.joinToString(".")
            ?.takeIf { it.isNotBlank() }
    }.getOrNull()
    if (alpineVersion != null) {
        writeScratchEtcText(
            layout,
            "apk/repositories",
            "https://dl-cdn.alpinelinux.org/alpine/v$alpineVersion/main\n" +
                "https://dl-cdn.alpinelinux.org/alpine/v$alpineVersion/community\n",
        )
    }
    // Provide /etc/os-release when the workspace rootfs has the standard /usr/lib/os-release.
    val osRelease = File(layout.etcDir, "os-release")
    if (!Files.exists(osRelease.toPath(), LinkOption.NOFOLLOW_LINKS) &&
        isExecutableOrReadableRegularFile(sourceRootfs, "usr/lib/os-release")
    ) {
        createScratchSymlink(osRelease, "/usr/lib/os-release", warnings, "etc/os-release")
    }

    // Alpine apk database: copy regular files into a task-private directory so `apk` reads
    // installed-package metadata without mutating the shared rootfs database.
    val apkDbPresent = runCatching {
        WorkspaceSafeFiles.statEntryNoFollow(sourceRootfs, "lib/apk/db").isDirectory
    }.getOrDefault(false)
    if (apkDbPresent) {
        copyTreeRegularFilesNoFollow(
            sourceRootfs = sourceRootfs,
            sourceRelDir = "lib/apk/db",
            destRoot = layout.apkDbDir,
            destRelDir = "",
            maxTotalBytes = SCRATCH_APK_DB_MAX_BYTES,
            maxFiles = SCRATCH_APK_DB_MAX_FILES,
            warnings = warnings,
        )
    }

    // Debian/Ubuntu dpkg status: copy only the status database so `dpkg -l` is consistent and
    // task-local; `/var/lib/apt/lists` and `/var/cache/apt` stay task-private/clean.
    copySafeRegularFileIfPresent(
        sourceRootfs = sourceRootfs,
        sourceRel = "var/lib/dpkg/status",
        destRoot = layout.varDir,
        destRel = "lib/dpkg/status",
        maxBytes = SCRATCH_DPKG_STATUS_MAX_BYTES,
        warnings = warnings,
        label = "var/lib/dpkg/status",
        fileMode = SCRATCH_ETC_FILE_MODE,
    )

    warnings += prepareScratchToolchainOverlay(sourceRootfs, layout, uvMaxBytes)
    return warnings
}

/**
 * Seeds the non-system toolchain shims that workspace onboarding creates under `/usr/local/bin`
 * or `/root/.local/bin`: `fd` (Debian fdfind symlink) and `uv`.
 *
 * Only regular executable files inside the workspace rootfs are copied; symlinks are refused.
 * Returns human-readable warnings for diagnostics (missing/non-executable/too large/copy errors).
 */
internal fun prepareScratchToolchainOverlay(
    sourceRootfs: File,
    layout: ScratchDirLayout,
    uvMaxBytes: Long = SCRATCH_UV_MAX_BYTES,
): List<String> {
    val warnings = mutableListOf<String>()

    val sharedUv = listOf("usr/bin/uv", "bin/uv").any { isExecutableRegularFile(sourceRootfs, it) }
    if (!sharedUv) {
        val localUv = copyExecutableFileNoFollow(
            sourceRootfs = sourceRootfs,
            sourceRel = "usr/local/bin/uv",
            destRoot = layout.usrLocalDir,
            destRel = "bin/uv",
            maxBytes = uvMaxBytes,
            warnings = warnings,
            label = "uv (/usr/local/bin/uv)",
        )
        if (localUv != CopyOutcome.COPIED) {
            val homeUv = copyExecutableFileNoFollow(
                sourceRootfs = sourceRootfs,
                sourceRel = "root/.local/bin/uv",
                destRoot = layout.homeDir,
                destRel = ".local/bin/uv",
                maxBytes = uvMaxBytes,
                warnings = warnings,
                label = "uv (/root/.local/bin/uv)",
            )
            if (homeUv == CopyOutcome.COPIED) {
                val link = File(File(layout.usrLocalDir, "bin"), "uv")
                val linked = createScratchSymlink(link, "/root/.local/bin/uv", warnings, "usr/local/bin/uv")
                if (!linked) {
                    // Avoid a missing/dangling uv symlink: place the executable directly in PATH.
                    copyExecutableFileNoFollow(
                        sourceRootfs = sourceRootfs,
                        sourceRel = "root/.local/bin/uv",
                        destRoot = layout.usrLocalDir,
                        destRel = "bin/uv",
                        maxBytes = uvMaxBytes,
                        warnings = warnings,
                        label = "uv (/usr/local/bin/uv fallback)",
                    )
                }
            } else if (localUv == CopyOutcome.MISSING && homeUv == CopyOutcome.MISSING) {
                warnings += "uv unavailable in scratch: no regular executable found in bound workspace rootfs " +
                    "(checked /usr/bin/uv, /usr/local/bin/uv, /root/.local/bin/uv; symlinks are not followed)"
            }
        }
    }

    val sharedFd = listOf("usr/bin/fd", "bin/fd").any { isExecutableRegularFile(sourceRootfs, it) }
    if (!sharedFd) {
        val fdfind = listOf("usr/bin/fdfind", "bin/fdfind")
            .firstOrNull { isExecutableRegularFile(sourceRootfs, it) }
        if (fdfind != null) {
            createScratchSymlink(
                link = File(File(layout.usrLocalDir, "bin"), "fd"),
                target = "/$fdfind",
                warnings = warnings,
                label = "usr/local/bin/fd",
            )
        } else {
            warnings += "fd unavailable in scratch: no regular executable found in bound workspace rootfs " +
                "(checked /usr/bin/fd and /usr/bin/fdfind)"
        }
    }

    return warnings
}

/** Applies device DNS / hosts / locale / group patches to the task-private `/etc` overlay only. */
internal fun applyScratchDnsPatch(layout: ScratchDirLayout, dnsServers: List<String>) {
    RootfsPatcher().patch(
        layout.etcRootDir,
        RootfsPatchOptions(nameservers = dnsServers),
    )
}

private fun writeScratchEtcText(layout: ScratchDirLayout, relPath: String, content: String) {
    val written = WorkspaceSafeFiles.writeBytesNoFollowWithMeta(
        root = layout.etcRootDir,
        relPath = "etc/$relPath",
        bytes = content.toByteArray(Charsets.UTF_8),
        overwrite = true,
        displayPath = "/etc/$relPath",
    )
    runCatching {
        Files.setPosixFilePermissions(written.file.toPath(), PosixFilePermissions.fromString(SCRATCH_ETC_FILE_MODE))
    }
}

private fun copySafeRegularFileIfPresent(
    sourceRootfs: File,
    sourceRel: String,
    destRoot: File,
    destRel: String,
    maxBytes: Long,
    warnings: MutableList<String>,
    label: String,
    fileMode: String,
): Boolean {
    val attrs = runCatching {
        WorkspaceSafeFiles.statRegularFileNoFollow(sourceRootfs, sourceRel, sourceRel)
    }.getOrNull() ?: return false
    if (!attrs.isRegularFile || attrs.size() <= 0L) return false
    if (attrs.size() > maxBytes) {
        warnings += "$label skipped: size ${attrs.size()} exceeds $maxBytes bytes"
        return false
    }
    return runCatching {
        if (Files.exists(File(destRoot, destRel).toPath(), LinkOption.NOFOLLOW_LINKS)) return@runCatching false
        WorkspaceSafeFiles.openInputStreamNoFollow(sourceRootfs, sourceRel, sourceRel).use { input ->
            val written = WorkspaceSafeFiles.importStreamNoFollowWithMeta(
                root = destRoot,
                relPath = destRel,
                inputStream = input,
                maxBytes = maxBytes,
            )
            runCatching {
                Files.setPosixFilePermissions(written.file.toPath(), PosixFilePermissions.fromString(fileMode))
            }
            true
        }
    }.getOrElse { error ->
        warnings += "$label copy failed: ${error.message}"
        false
    }
}

private fun copyExecutableFileNoFollow(
    sourceRootfs: File,
    sourceRel: String,
    destRoot: File,
    destRel: String,
    maxBytes: Long,
    warnings: MutableList<String>,
    label: String,
): CopyOutcome {
    val attrs = runCatching {
        WorkspaceSafeFiles.statRegularFileNoFollow(sourceRootfs, sourceRel, sourceRel)
    }.getOrNull() ?: return CopyOutcome.MISSING
    if (!attrs.isRegularFile || attrs.size() <= 0L) return CopyOutcome.MISSING
    if (attrs.size() > maxBytes) {
        warnings += "$label rejected: size ${attrs.size()} exceeds $maxBytes bytes"
        return CopyOutcome.FAILED
    }
    if (!hasExecutablePermission(sourceRootfs, sourceRel)) {
        warnings += "$label rejected: source is not executable"
        return CopyOutcome.FAILED
    }
    return runCatching {
        if (Files.exists(File(destRoot, destRel).toPath(), LinkOption.NOFOLLOW_LINKS)) {
            return@runCatching CopyOutcome.FAILED
        }
        WorkspaceSafeFiles.openInputStreamNoFollow(sourceRootfs, sourceRel, sourceRel).use { input ->
            val written = WorkspaceSafeFiles.importStreamNoFollowWithMeta(
                root = destRoot,
                relPath = destRel,
                inputStream = input,
                maxBytes = maxBytes,
            )
            runCatching {
                Files.setPosixFilePermissions(
                    written.file.toPath(),
                    PosixFilePermissions.fromString(SCRATCH_EXECUTABLE_MODE),
                )
            }
            CopyOutcome.COPIED
        }
    }.getOrElse { error ->
        warnings += "$label copy failed: ${error.message}"
        CopyOutcome.FAILED
    }
}

private fun copyTreeRegularFilesNoFollow(
    sourceRootfs: File,
    sourceRelDir: String,
    destRoot: File,
    destRelDir: String,
    maxTotalBytes: Long,
    maxFiles: Int,
    warnings: MutableList<String>,
) {
    var remainingBytes = maxTotalBytes
    var remainingFiles = maxFiles
    val stack = mutableListOf(sourceRelDir to destRelDir)
    while (stack.isNotEmpty()) {
        val (srcDirRel, dstDirRel) = stack.removeAt(stack.lastIndex)
        val entries = runCatching { WorkspaceSafeFiles.listDirNoFollow(sourceRootfs, srcDirRel) }.getOrNull()
            ?: continue
        for (entry in entries) {
            if (remainingFiles <= 0) {
                warnings += "overlay copy skipped rest of $sourceRelDir: file limit $maxFiles reached"
                stack.clear()
                break
            }
            if (entry.isSymbolicLink) {
                warnings += "overlay copy skipped symlink: $srcDirRel/${entry.name}"
                continue
            }
            val srcRel = if (srcDirRel.isEmpty()) entry.name else "$srcDirRel/${entry.name}"
            val dstRel = if (dstDirRel.isEmpty()) entry.name else "$dstDirRel/${entry.name}"
            if (entry.isDirectory) {
                stack.add(srcRel to dstRel)
            } else if (entry.isRegularFile && entry.sizeBytes > 0L) {
                if (entry.sizeBytes > remainingBytes) {
                    warnings += "overlay copy skipped $srcRel: total size limit reached"
                    continue
                }
                val copied = copySafeRegularFileIfPresent(
                    sourceRootfs = sourceRootfs,
                    sourceRel = srcRel,
                    destRoot = destRoot,
                    destRel = dstRel,
                    maxBytes = minOf(remainingBytes, entry.sizeBytes + 1L),
                    warnings = warnings,
                    label = "overlay:$srcRel",
                    fileMode = SCRATCH_ETC_FILE_MODE,
                )
                if (copied) {
                    remainingBytes -= entry.sizeBytes
                    remainingFiles--
                }
            }
        }
    }
}

private fun createScratchSymlink(
    link: File,
    target: String,
    warnings: MutableList<String>,
    label: String,
): Boolean {
    if (Files.exists(link.toPath(), LinkOption.NOFOLLOW_LINKS)) return true
    return runCatching {
        link.parentFile?.mkdirs()
        val parent = link.parentFile ?: error("Symlink has no parent: $label")
        Files.createSymbolicLink(link.toPath(), parent.toPath().fileSystem.getPath(target))
        true
    }.getOrElse { error ->
        warnings += "$label symlink failed: ${error.message}"
        false
    }
}

private fun isExecutableRegularFile(root: File, rel: String): Boolean {
    val attrs = runCatching {
        WorkspaceSafeFiles.statRegularFileNoFollow(root, rel, rel)
    }.getOrNull() ?: return false
    if (!attrs.isRegularFile || attrs.size() <= 0L) return false
    return hasExecutablePermission(root, rel)
}

private fun isExecutableOrReadableRegularFile(root: File, rel: String): Boolean {
    val attrs = runCatching {
        WorkspaceSafeFiles.statRegularFileNoFollow(root, rel, rel)
    }.getOrNull() ?: return false
    return attrs.isRegularFile && attrs.size() > 0L
}

private fun hasExecutablePermission(root: File, rel: String): Boolean = runCatching {
    val permissions = Files.getPosixFilePermissions(
        File(root, rel).toPath(),
        LinkOption.NOFOLLOW_LINKS,
    )
    permissions.any {
        it == PosixFilePermission.OWNER_EXECUTE ||
            it == PosixFilePermission.GROUP_EXECUTE ||
            it == PosixFilePermission.OTHERS_EXECUTE
    }
}.getOrDefault(false)
