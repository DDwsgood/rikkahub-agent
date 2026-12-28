package me.rerere.rikkahub.data.ai.tools

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import me.rerere.workspace.RootfsPatchOptions
import me.rerere.workspace.RootfsPatcher
import me.rerere.workspace.WorkspaceSafeFiles

/** Maximum accepted size when seeding the standalone uv executable into task-private HOME. */
internal const val SCRATCH_UV_MAX_BYTES: Long = 64L * 1024 * 1024

internal const val SCRATCH_OVERLAY_MARKER_FILE = ".rikkahub-scratch-marker"
internal const val SCRATCH_ETC_PROFILE_MARKER_LINE = "# RIKKA_SCRATCH_PROFILE_MARKER=task-private-v1"
internal const val SCRATCH_ETC_OVERLAY_MARKER = "RIKKA_SCRATCH_ETC_MARKER=task-private-v1"
internal const val SCRATCH_VAR_OVERLAY_MARKER = "RIKKA_SCRATCH_VAR_MARKER=task-private-v1"
internal const val SCRATCH_ROOT_OVERLAY_MARKER = "RIKKA_SCRATCH_ROOT_MARKER=task-private-v1"
internal const val SCRATCH_USR_LOCAL_OVERLAY_MARKER = "RIKKA_SCRATCH_USR_LOCAL_MARKER=task-private-v1"
internal const val SCRATCH_OPT_OVERLAY_MARKER = "RIKKA_SCRATCH_OPT_MARKER=task-private-v1"

private const val SCRATCH_ETC_FILE_MODE = "rw-r--r--"
private const val SCRATCH_EXECUTABLE_MODE = "rwx------"
private const val SCRATCH_APK_DB_MAX_BYTES: Long = 16L * 1024 * 1024
private const val SCRATCH_APK_DB_MAX_FILES: Int = 4096
private const val SCRATCH_DPKG_STATUS_MAX_BYTES: Long = 8L * 1024 * 1024
private const val SCRATCH_APK_KEY_MAX_BYTES: Long = 64L * 1024
private const val SCRATCH_APK_KEYS_MAX_FILES: Int = 64
private const val SCRATCH_APK_KEYS_MAX_TOTAL_BYTES: Long = 1024L * 1024
private val SCRATCH_APK_PUBLIC_KEY_NAME = Regex("[A-Za-z0-9._@+-]+\\.pub")
private val SCRATCH_APK_ARCH = Regex("[A-Za-z0-9_-]{1,32}")
private val SCRATCH_ALPINE_VERSION = Regex("[0-9]+\\.[0-9]+")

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

private val SCRATCH_ETC_PROFILE = SCRATCH_ETC_PROFILE_MARKER_LINE + "\n" +
    """# Task-private scratch profile (synthesized; workspace /etc/profile is never read).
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

private enum class CopyOutcome { MISSING, COPIED, ALREADY_PRESENT, FAILED }

private enum class ExistingExecutableDestination { MISSING, VALID, INVALID }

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
    writeScratchOverlayMarker(layout.etcDir, SCRATCH_ETC_OVERLAY_MARKER, "/etc/$SCRATCH_OVERLAY_MARKER_FILE")
    writeScratchOverlayMarker(layout.varDir, SCRATCH_VAR_OVERLAY_MARKER, "/var/$SCRATCH_OVERLAY_MARKER_FILE")
    writeScratchOverlayMarker(layout.homeDir, SCRATCH_ROOT_OVERLAY_MARKER, "/root/$SCRATCH_OVERLAY_MARKER_FILE")
    writeScratchOverlayMarker(
        layout.usrLocalDir,
        SCRATCH_USR_LOCAL_OVERLAY_MARKER,
        "/usr/local/$SCRATCH_OVERLAY_MARKER_FILE",
    )
    writeScratchOverlayMarker(layout.optDir, SCRATCH_OPT_OVERLAY_MARKER, "/opt/$SCRATCH_OVERLAY_MARKER_FILE")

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
    val certBundlePresent = runCatching {
        WorkspaceSafeFiles.statRegularFileNoFollow(
            layout.etcRootDir,
            "etc/ssl/certs/ca-certificates.crt",
            "etc/ssl/certs/ca-certificates.crt",
        ).isRegularFile
    }.getOrDefault(false)
    if (certBundlePresent) {
        // Mirror os-release handling: when the workspace rootfs supplies a regular allowlisted
        // cert.pem (copied above), keep that regular file and skip symlink creation silently.
        val sourceRegularCertPem = runCatching {
            val attrs = WorkspaceSafeFiles.statRegularFileNoFollow(
                sourceRootfs,
                "etc/ssl/cert.pem",
                "etc/ssl/cert.pem",
            )
            attrs.isRegularFile && attrs.size() > 0L && attrs.size() <= 4L * 1024 * 1024
        }.getOrDefault(false)
        val existingCertPem = runCatching { entryAttrsNoFollow(layout.etcRootDir, "etc/ssl/cert.pem") }
            .getOrNull()
        val copiedRegularCertPem = sourceRegularCertPem &&
            existingCertPem != null &&
            !existingCertPem.isSymbolicLink &&
            existingCertPem.isRegularFile
        if (!copiedRegularCertPem) {
            createScratchSymlink(
                root = layout.etcRootDir,
                relPath = "etc/ssl/cert.pem",
                target = "certs/ca-certificates.crt",
                warnings = warnings,
                label = "etc/ssl/cert.pem",
            )
        }
    }
    // Synthesize official Alpine repositories from the release version instead of copying
    // user-controlled /etc/apk/repositories (which may contain private mirror credentials).
    val alpineRelease = readScratchSmallFileNoFollow(layout.etcRootDir, "etc/alpine-release", 64L * 1024)
    val alpineVersion = alpineRelease?.trim()
        ?.split('.')
        ?.takeIf { it.size >= 2 }
        ?.let { "${it[0]}.${it[1]}" }
        ?.takeIf { SCRATCH_ALPINE_VERSION.matches(it) }
    if (alpineRelease != null && alpineVersion == null) {
        warnings += "etc/alpine-release version is invalid; skipped /etc/apk/repositories generation"
    }
    if (alpineVersion != null) {
        writeScratchEtcText(
            layout,
            "apk/repositories",
            "https://dl-cdn.alpinelinux.org/alpine/v$alpineVersion/main\n" +
                "https://dl-cdn.alpinelinux.org/alpine/v$alpineVersion/community\n",
        )
        readSafeAlpineArch(sourceRootfs)?.let { arch ->
            writeScratchEtcText(layout, "apk/arch", "$arch\n")
        }
    }
    // Provide /etc/os-release when the workspace rootfs has the standard /usr/lib/os-release.
    if (isExecutableOrReadableRegularFile(sourceRootfs, "usr/lib/os-release")) {
        val existingOsRelease = runCatching {
            entryAttrsNoFollow(layout.etcRootDir, "etc/os-release")
        }.getOrNull()
        val regularCopiedOsRelease = existingOsRelease != null &&
            !existingOsRelease.isSymbolicLink &&
            existingOsRelease.isRegularFile
        if (!regularCopiedOsRelease) {
            createScratchSymlink(
                root = layout.etcRootDir,
                relPath = "etc/os-release",
                target = "/usr/lib/os-release",
                warnings = warnings,
                label = "etc/os-release",
            )
        }
    }
    // Alpine apk verifies repository signatures with public keys in /etc/apk/keys (apk-tools 3
    // trusts only /etc/apk/keys; newer key packages also install under /usr/share/apk/keys).
    // Copy only bounded regular *.pub files; private keys/user configs are never copied.
    copySafeAlpinePublicKeys(sourceRootfs, layout, warnings)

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
        if (localUv != CopyOutcome.COPIED && localUv != CopyOutcome.ALREADY_PRESENT) {
            val homeUv = copyExecutableFileNoFollow(
                sourceRootfs = sourceRootfs,
                sourceRel = "root/.local/bin/uv",
                destRoot = layout.homeDir,
                destRel = ".local/bin/uv",
                maxBytes = uvMaxBytes,
                warnings = warnings,
                label = "uv (/root/.local/bin/uv)",
            )
            if (homeUv == CopyOutcome.COPIED || homeUv == CopyOutcome.ALREADY_PRESENT) {
                val linked = createScratchSymlink(
                    root = layout.usrLocalDir,
                    relPath = "bin/uv",
                    target = "/root/.local/bin/uv",
                    warnings = warnings,
                    label = "usr/local/bin/uv",
                )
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
                root = layout.usrLocalDir,
                relPath = "bin/fd",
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

internal data class ScratchOverlayPreparation(
    val repaired: List<String>,
    val warnings: List<String>?,
    val reseeded: Boolean,
)

/**
 * Validates/repairs all task-private bind sources before every restricted scratch launch and
 * reseeds the static overlay (including DNS patch) whenever a source tree was repaired or any
 * required generated marker is missing/invalid. Must run under the caller's preparation lock.
 */
internal fun prepareScratchOverlayForCommand(
    sourceRootfs: File,
    layout: ScratchDirLayout,
    dnsServers: List<String>,
): ScratchOverlayPreparation {
    val repaired = layout.ensurePreparedForLaunch()
    val needsSeed = repaired.isNotEmpty() || !scratchOverlayMarkersValid(layout)
    val warnings = if (needsSeed) prepareScratchStaticOverlay(sourceRootfs, layout) else null
    applyScratchDnsPatch(layout, dnsServers)
    return ScratchOverlayPreparation(
        repaired = repaired,
        warnings = warnings,
        reseeded = needsSeed,
    )
}

/** True only when the generated profile marker and all task-private overlay content markers match. */
internal fun scratchOverlayMarkersValid(layout: ScratchDirLayout): Boolean {
    if (!hasOwnerReadAccessNoFollow(layout.etcRootDir, "etc/profile")) return false
    val profile = readScratchSmallFileNoFollow(layout.etcRootDir, "etc/profile", 64L * 1024) ?: return false
    if (profile.lineSequence().none { it.trim() == SCRATCH_ETC_PROFILE_MARKER_LINE }) return false
    return markerMatches(layout.etcDir, SCRATCH_ETC_OVERLAY_MARKER) &&
        markerMatches(layout.varDir, SCRATCH_VAR_OVERLAY_MARKER) &&
        markerMatches(layout.homeDir, SCRATCH_ROOT_OVERLAY_MARKER) &&
        markerMatches(layout.usrLocalDir, SCRATCH_USR_LOCAL_OVERLAY_MARKER) &&
        markerMatches(layout.optDir, SCRATCH_OPT_OVERLAY_MARKER)
}

private fun markerMatches(root: File, expected: String): Boolean {
    if (!hasOwnerReadAccessNoFollow(root, SCRATCH_OVERLAY_MARKER_FILE)) return false
    val content = readScratchSmallFileNoFollow(root, SCRATCH_OVERLAY_MARKER_FILE, 4096) ?: return false
    return content.trim() == expected
}

/**
 * Generated marker/profile files must keep owner read permission to be considered valid, so a
 * guest `chmod 000` is detected even when tests/processes with elevated host privileges could
 * still open the file.
 */
private fun hasOwnerReadAccessNoFollow(root: File, relPath: String): Boolean {
    val segments = try {
        WorkspaceSafeFiles.parseRelativeSegments(relPath)
    } catch (_: Throwable) {
        return false
    }
    if (segments.isEmpty()) return false
    val parentSegments = segments.dropLast(1)
    val leaf = segments.last()
    return try {
        WorkspaceSafeFiles.withPinnedDir(root, parentSegments, createMissing = false) { sds, dirPath ->
            val leafName = dirPath.fileSystem.getPath(leaf)
            val attrs = sds.getFileAttributeView(
                leafName,
                BasicFileAttributeView::class.java,
                LinkOption.NOFOLLOW_LINKS,
            ).readAttributes()
            if (attrs.isSymbolicLink || !attrs.isRegularFile) return@withPinnedDir false
            val permissions = sds.getFileAttributeView(
                leafName,
                PosixFileAttributeView::class.java,
                LinkOption.NOFOLLOW_LINKS,
            ).readAttributes().permissions()
            PosixFilePermission.OWNER_READ in permissions
        }
    } catch (_: Throwable) {
        false
    }
}

private fun readScratchSmallFileNoFollow(root: File, relPath: String, maxBytes: Long): String? {
    return try {
        val attrs = WorkspaceSafeFiles.statRegularFileNoFollow(root, relPath, relPath)
        if (!attrs.isRegularFile || attrs.size() <= 0L || attrs.size() > maxBytes) return null
        WorkspaceSafeFiles.openInputStreamNoFollow(root, relPath, relPath).use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(1024)
            var total = 0L
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxBytes) return null
                out.write(buffer, 0, read)
            }
            String(out.toByteArray(), Charsets.UTF_8)
        }
    } catch (_: Throwable) {
        null
    }
}

private fun writeScratchOverlayMarker(rootDir: File, marker: String, displayPath: String) {
    // Generated overlay markers are replaceable: heal chmod 000/symlink/directory tampering via
    // pinned FD-relative unlink+CREATE_NEW without following any symlink.
    WorkspaceSafeFiles.replaceFileNoFollowWithMeta(
        root = rootDir,
        relPath = SCRATCH_OVERLAY_MARKER_FILE,
        bytes = (marker + "\n").toByteArray(Charsets.UTF_8),
        displayPath = displayPath,
        permissions = PosixFilePermissions.fromString(SCRATCH_ETC_FILE_MODE),
    )
}

private fun readSafeAlpineArch(sourceRootfs: File): String? = runCatching {
    val attrs = WorkspaceSafeFiles.statRegularFileNoFollow(sourceRootfs, "etc/apk/arch", "etc/apk/arch")
    if (!attrs.isRegularFile || attrs.size() <= 0L || attrs.size() > 64L) return@runCatching null
    WorkspaceSafeFiles.openInputStreamNoFollow(sourceRootfs, "etc/apk/arch", "etc/apk/arch")
        .use { input -> readScratchAlpineArchFromStream(input) }
}.getOrNull()

internal fun readScratchAlpineArchFromStream(input: InputStream, maxBytes: Int = 64): String? {
    val out = ByteArrayOutputStream()
    val buf = ByteArray(64)
    var total = 0
    while (true) {
        val n = input.read(buf)
        if (n < 0) break
        if (n == 0) continue
        total += n
        if (total > maxBytes) return null
        out.write(buf, 0, n)
    }
    if (total <= 0) return null
    return String(out.toByteArray(), Charsets.UTF_8).trim().takeIf { SCRATCH_APK_ARCH.matches(it) }
}

private fun copySafeAlpinePublicKeys(
    sourceRootfs: File,
    layout: ScratchDirLayout,
    warnings: MutableList<String>,
) {
    val arch = readSafeAlpineArch(sourceRootfs)
    val sourceDirs = buildList {
        add("etc/apk/keys")
        add("usr/share/apk/keys")
        if (arch != null) add("usr/share/apk/keys/$arch")
    }
    val seenNames = mutableSetOf<String>()
    var copied = 0
    var totalBytes = 0L
    var limitWarned = false
    for (srcDir in sourceDirs) {
        if (copied >= SCRATCH_APK_KEYS_MAX_FILES) break
        val entries = runCatching { WorkspaceSafeFiles.listDirNoFollow(sourceRootfs, srcDir) }.getOrNull()
            ?: continue
        for (entry in entries.sortedBy { it.name }) {
            if (copied >= SCRATCH_APK_KEYS_MAX_FILES) {
                if (!limitWarned) {
                    warnings += "apk public keys copy stopped: file limit $SCRATCH_APK_KEYS_MAX_FILES reached"
                    limitWarned = true
                }
                break
            }
            val name = entry.name
            if (entry.isSymbolicLink || !entry.isRegularFile || entry.sizeBytes <= 0L) continue
            if (!SCRATCH_APK_PUBLIC_KEY_NAME.matches(name) || name in seenNames) continue
            if (entry.sizeBytes > SCRATCH_APK_KEY_MAX_BYTES) {
                warnings += "apk public key skipped (exceeds $SCRATCH_APK_KEY_MAX_BYTES bytes): $name"
                continue
            }
            if (totalBytes + entry.sizeBytes > SCRATCH_APK_KEYS_MAX_TOTAL_BYTES) {
                warnings += "apk public keys copy stopped: total size limit reached"
                limitWarned = true
                break
            }
            val copiedOk = copySafeRegularFileIfPresent(
                sourceRootfs = sourceRootfs,
                sourceRel = "$srcDir/$name",
                destRoot = layout.etcRootDir,
                destRel = "etc/apk/keys/$name",
                maxBytes = SCRATCH_APK_KEY_MAX_BYTES,
                warnings = warnings,
                label = "etc/apk/keys/$name",
                fileMode = SCRATCH_ETC_FILE_MODE,
            )
            if (copiedOk) {
                seenNames += name
                copied++
                totalBytes += entry.sizeBytes
            }
        }
    }
}

private fun writeScratchEtcText(layout: ScratchDirLayout, relPath: String, content: String) {
    // Generated /etc files (profile/passwd/group/nsswitch/apk metadata) must self-heal from
    // chmod 000, symlink, or directory tampering; ancestors remain pinned NOFOLLOW.
    WorkspaceSafeFiles.replaceFileNoFollowWithMeta(
        root = layout.etcRootDir,
        relPath = "etc/$relPath",
        bytes = content.toByteArray(Charsets.UTF_8),
        displayPath = "/etc/$relPath",
        permissions = PosixFilePermissions.fromString(SCRATCH_ETC_FILE_MODE),
    )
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
        if (entryExistsNoFollow(destRoot, destRel)) return@runCatching false
        WorkspaceSafeFiles.openInputStreamNoFollow(sourceRootfs, sourceRel, sourceRel).use { input ->
            WorkspaceSafeFiles.importStreamNoFollowWithMeta(
                root = destRoot,
                relPath = destRel,
                inputStream = input,
                maxBytes = maxBytes,
                permissions = PosixFilePermissions.fromString(fileMode),
            )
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
        when (existingExecutableDestinationState(destRoot, destRel)) {
            ExistingExecutableDestination.VALID -> return@runCatching CopyOutcome.ALREADY_PRESENT
            ExistingExecutableDestination.INVALID -> {
                warnings += "$label rejected: existing destination is not a regular executable " +
                    "with expected permissions"
                return@runCatching CopyOutcome.FAILED
            }
            ExistingExecutableDestination.MISSING -> Unit
        }
        WorkspaceSafeFiles.openInputStreamNoFollow(sourceRootfs, sourceRel, sourceRel).use { input ->
            WorkspaceSafeFiles.importStreamNoFollowWithMeta(
                root = destRoot,
                relPath = destRel,
                inputStream = input,
                maxBytes = maxBytes,
                permissions = PosixFilePermissions.fromString(SCRATCH_EXECUTABLE_MODE),
            )
            CopyOutcome.COPIED
        }
    }.getOrElse { error ->
        warnings += "$label copy failed: ${error.message}"
        CopyOutcome.FAILED
    }
}

private fun existingExecutableDestinationState(
    root: File,
    relPath: String,
): ExistingExecutableDestination {
    val segments = try {
        WorkspaceSafeFiles.parseRelativeSegments(relPath)
    } catch (_: Throwable) {
        return ExistingExecutableDestination.INVALID
    }
    if (segments.isEmpty()) return ExistingExecutableDestination.INVALID
    val parentSegments = segments.dropLast(1)
    val leaf = segments.last()
    return try {
        WorkspaceSafeFiles.withPinnedDir(root, parentSegments, createMissing = false) { sds, dirPath ->
            val leafName = dirPath.fileSystem.getPath(leaf)
            val attrs = try {
                sds.getFileAttributeView(
                    leafName,
                    BasicFileAttributeView::class.java,
                    LinkOption.NOFOLLOW_LINKS,
                ).readAttributes()
            } catch (_: NoSuchFileException) {
                return@withPinnedDir ExistingExecutableDestination.MISSING
            }
            if (attrs.isSymbolicLink || !attrs.isRegularFile || attrs.size() <= 0L) {
                return@withPinnedDir ExistingExecutableDestination.INVALID
            }
            val permissions = sds.getFileAttributeView(
                leafName,
                PosixFileAttributeView::class.java,
                LinkOption.NOFOLLOW_LINKS,
            ).readAttributes().permissions()
            if (permissions == PosixFilePermissions.fromString(SCRATCH_EXECUTABLE_MODE)) {
                ExistingExecutableDestination.VALID
            } else {
                ExistingExecutableDestination.INVALID
            }
        }
    } catch (_: NoSuchFileException) {
        ExistingExecutableDestination.MISSING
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

private fun entryAttrsNoFollow(root: File, relPath: String): BasicFileAttributes? {
    val segments = WorkspaceSafeFiles.parseRelativeSegments(relPath)
    if (segments.isEmpty()) return null
    val parentSegments = segments.dropLast(1)
    val leaf = segments.last()
    return try {
        WorkspaceSafeFiles.withPinnedDir(root, parentSegments, createMissing = false) { sds, dirPath ->
            val leafSeg = dirPath.fileSystem.getPath(leaf)
            try {
                sds.getFileAttributeView(leafSeg, BasicFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
                    .readAttributes()
            } catch (_: NoSuchFileException) {
                null
            }
        }
    } catch (_: NoSuchFileException) {
        null
    }
}

private fun entryExistsNoFollow(root: File, relPath: String): Boolean =
    entryAttrsNoFollow(root, relPath) != null

private fun verifyPinnedDirPath(sds: SecureDirectoryStream<Path>, dirPath: Path, label: String) {
    val streamAttrs = runCatching {
        sds.getFileAttributeView(BasicFileAttributeView::class.java).readAttributes()
    }.getOrNull()
    val pathAttrs = runCatching {
        Files.readAttributes(dirPath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    }.getOrNull()
    if (streamAttrs == null || pathAttrs == null || pathAttrs.isSymbolicLink || !pathAttrs.isDirectory) {
        throw IllegalStateException("$label path is no longer a real directory")
    }
    val streamKey = streamAttrs.fileKey()
    val pathKey = pathAttrs.fileKey()
    if (streamKey != null && pathKey != null && streamKey != pathKey) {
        throw IllegalStateException("$label directory identity changed")
    }
}

private fun readExistingSymlinkTargetNoFollow(
    parentSds: SecureDirectoryStream<Path>,
    parentPath: Path,
    leafSeg: Path,
    expectedFileKey: Any?,
): Path {
    val parentAbs = parentPath.toAbsolutePath()
    verifyPinnedDirPath(parentSds, parentAbs, "symlink parent")
    val before = parentSds.getFileAttributeView(
        leafSeg,
        BasicFileAttributeView::class.java,
        LinkOption.NOFOLLOW_LINKS,
    ).readAttributes()
    if (!before.isSymbolicLink) throw IllegalStateException("Existing entry is not a symbolic link")
    val beforeKey = before.fileKey()
    if (expectedFileKey != null && beforeKey != null && beforeKey != expectedFileKey) {
        throw IllegalStateException("Existing entry identity changed")
    }
    val target = Files.readSymbolicLink(parentAbs.resolve(leafSeg))
    val after = parentSds.getFileAttributeView(
        leafSeg,
        BasicFileAttributeView::class.java,
        LinkOption.NOFOLLOW_LINKS,
    ).readAttributes()
    if (!after.isSymbolicLink) throw IllegalStateException("Existing entry changed during validation")
    val afterKey = after.fileKey()
    if (beforeKey != null && afterKey != null && beforeKey != afterKey) {
        throw IllegalStateException("Existing entry identity changed during validation")
    }
    return target
}

private fun createScratchSymlink(
    root: File,
    relPath: String,
    target: String,
    warnings: MutableList<String>,
    label: String,
): Boolean {
    val segments = try {
        WorkspaceSafeFiles.parseRelativeSegments(relPath)
    } catch (error: Throwable) {
        warnings += "$label symlink failed: ${error.message}"
        return false
    }
    if (segments.isEmpty()) {
        warnings += "$label symlink failed: empty link path"
        return false
    }
    val parentSegments = segments.dropLast(1)
    val leaf = segments.last()
    return try {
        WorkspaceSafeFiles.withPinnedDirAndRoot(root, parentSegments, createMissing = true) { rootSds, rootPath, parentSds, parentPath, _ ->
            val fs = parentPath.fileSystem
            val leafSeg = fs.getPath(leaf)
            val targetSeg = fs.getPath(target)
            val existing = runCatching {
                parentSds.getFileAttributeView(
                    leafSeg,
                    BasicFileAttributeView::class.java,
                    LinkOption.NOFOLLOW_LINKS,
                ).readAttributes()
            }.getOrNull()
            if (existing != null) {
                if (!existing.isSymbolicLink) {
                    throw IllegalStateException("Existing entry is not a symbolic link")
                }
                val existingTarget = readExistingSymlinkTargetNoFollow(
                    parentSds = parentSds,
                    parentPath = parentPath,
                    leafSeg = leafSeg,
                    expectedFileKey = existing.fileKey(),
                )
                if (existingTarget != targetSeg) {
                    throw IllegalStateException(
                        "Existing symlink target mismatch: $existingTarget (expected $targetSeg)",
                    )
                }
                return@withPinnedDirAndRoot true
            }

            val rootAbs = rootPath.toAbsolutePath()
            verifyPinnedDirPath(rootSds, rootAbs, "symlink staging root")
            var stageSeg: Path? = null
            var stageAbs: Path? = null
            while (stageSeg == null) {
                val candidate = ".rk_symlink_${UUID.randomUUID()}"
                val candidateSeg = fs.getPath(candidate)
                val candidateAbs = rootAbs.resolve(candidate)
                val exists = runCatching {
                    rootSds.getFileAttributeView(
                        candidateSeg,
                        BasicFileAttributeView::class.java,
                        LinkOption.NOFOLLOW_LINKS,
                    ).readAttributes()
                }.isSuccess
                if (!exists && !Files.exists(candidateAbs, LinkOption.NOFOLLOW_LINKS)) {
                    stageSeg = candidateSeg
                    stageAbs = candidateAbs
                }
            }
            var moved = false
            try {
                Files.createSymbolicLink(stageAbs!!, targetSeg)
                val stagedAttrs = rootSds.getFileAttributeView(
                    stageSeg!!,
                    BasicFileAttributeView::class.java,
                    LinkOption.NOFOLLOW_LINKS,
                ).readAttributes()
                if (!stagedAttrs.isSymbolicLink) {
                    throw IllegalStateException("Staged symlink verification failed")
                }
                verifyPinnedDirPath(parentSds, parentPath.toAbsolutePath(), "symlink parent")
                val recheck = runCatching {
                    parentSds.getFileAttributeView(
                        leafSeg,
                        BasicFileAttributeView::class.java,
                        LinkOption.NOFOLLOW_LINKS,
                    ).readAttributes()
                }.getOrNull()
                if (recheck != null) {
                    throw IllegalStateException("Target entry appeared during symlink creation")
                }
                rootSds.move(stageSeg!!, parentSds, leafSeg)
                moved = true
                val placed = parentSds.getFileAttributeView(
                    leafSeg,
                    BasicFileAttributeView::class.java,
                    LinkOption.NOFOLLOW_LINKS,
                ).readAttributes()
                if (!placed.isSymbolicLink) {
                    throw IllegalStateException("Placed symlink verification failed")
                }
                true
            } finally {
                if (!moved) {
                    runCatching { rootSds.deleteFile(stageSeg!!) }
                }
            }
        }
    } catch (error: Throwable) {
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
    val segments = WorkspaceSafeFiles.parseRelativeSegments(rel)
    if (segments.isEmpty()) return@runCatching false
    val dirSegments = segments.dropLast(1)
    val leaf = segments.last()
    val permissions = WorkspaceSafeFiles.withPinnedDir(root, dirSegments, createMissing = false) { sds, dirPath ->
        val leafSeg = dirPath.fileSystem.getPath(leaf)
        val attrs = sds.getFileAttributeView(
            leafSeg,
            BasicFileAttributeView::class.java,
            LinkOption.NOFOLLOW_LINKS,
        ).readAttributes()
        require(!attrs.isSymbolicLink && attrs.isRegularFile) { "Not a regular file: $rel" }
        sds.getFileAttributeView(
            leafSeg,
            PosixFileAttributeView::class.java,
            LinkOption.NOFOLLOW_LINKS,
        ).readAttributes().permissions()
    }
    permissions.any {
        it == PosixFilePermission.OWNER_EXECUTE ||
            it == PosixFilePermission.GROUP_EXECUTE ||
            it == PosixFilePermission.OTHERS_EXECUTE
    }
}.getOrDefault(false)
