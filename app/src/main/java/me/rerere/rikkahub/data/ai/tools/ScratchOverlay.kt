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
private val SCRATCH_ETC_FILE_PERMISSIONS = PosixFilePermissions.fromString(SCRATCH_ETC_FILE_MODE)
private const val SCRATCH_EXECUTABLE_MODE = "rwx------"
private val SCRATCH_EXECUTABLE_PERMISSIONS = PosixFilePermissions.fromString(SCRATCH_EXECUTABLE_MODE)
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
    val certBundlePresent = hasOwnerReadAccessNoFollow(
        layout.etcRootDir,
        "etc/ssl/certs/ca-certificates.crt",
    )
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
            alpineRepositoriesContent(alpineVersion),
        )
        readSafeAlpineArch(sourceRootfs)?.let { arch ->
            writeScratchEtcText(layout, "apk/arch", "$arch\n")
        }
    }
    // Provide /etc/os-release when the workspace rootfs has the standard /usr/lib/os-release.
    if (isExecutableOrReadableRegularFile(sourceRootfs, "usr/lib/os-release")) {
        val sourceRegularOsRelease = runCatching {
            val attrs = WorkspaceSafeFiles.statRegularFileNoFollow(
                sourceRootfs,
                "etc/os-release",
                "etc/os-release",
            )
            attrs.isRegularFile && attrs.size() > 0L && attrs.size() <= 64L * 1024
        }.getOrDefault(false)
        val existingOsRelease = runCatching {
            entryAttrsNoFollow(layout.etcRootDir, "etc/os-release")
        }.getOrNull()
        val regularCopiedOsRelease = sourceRegularOsRelease &&
            existingOsRelease != null &&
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
    if (sharedUv) {
        // Shared /usr/bin/uv takes precedence; any task-private entry at the same PATH name
        // could be guest-planted (directory/symlink/regular file) and must be removed safely.
        removeUnexpectedScratchUsrLocalShim(
            layout = layout,
            leafName = "uv",
            label = "usr/local/bin/uv",
            reason = "shared /usr/bin/uv is available",
            warnings = warnings,
        )
    } else {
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
            } else {
                removeUnexpectedScratchUsrLocalShim(
                    layout = layout,
                    leafName = "uv",
                    label = "usr/local/bin/uv",
                    reason = "no usable task-private uv source is available",
                    warnings = warnings,
                )
                if (localUv == CopyOutcome.MISSING && homeUv == CopyOutcome.MISSING) {
                    warnings += "uv unavailable in scratch: no regular executable found in bound workspace rootfs " +
                        "(checked /usr/bin/uv, /usr/local/bin/uv, /root/.local/bin/uv; symlinks are not followed)"
                }
            }
        }
    }

    val sharedFd = listOf("usr/bin/fd", "bin/fd").any { isExecutableRegularFile(sourceRootfs, it) }
    if (sharedFd) {
        // Shared /usr/bin/fd takes precedence; never leave a stale/malicious task-private fd shim.
        removeUnexpectedScratchUsrLocalShim(
            layout = layout,
            leafName = "fd",
            label = "usr/local/bin/fd",
            reason = "shared /usr/bin/fd is available",
            warnings = warnings,
        )
    } else {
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
            removeUnexpectedScratchUsrLocalShim(
                layout = layout,
                leafName = "fd",
                label = "usr/local/bin/fd",
                reason = "no usable task-private fd source is available",
                warnings = warnings,
            )
            warnings += "fd unavailable in scratch: no regular executable found in bound workspace rootfs " +
                "(checked /usr/bin/fd and /usr/bin/fdfind)"
        }
    }

    return warnings
}

private fun alpineRepositoriesContent(alpineVersion: String): String =
    "https://dl-cdn.alpinelinux.org/alpine/v$alpineVersion/main\n" +
        "https://dl-cdn.alpinelinux.org/alpine/v$alpineVersion/community\n"

/** Applies device DNS / hosts / locale / group patches to the task-private `/etc` overlay only. */
internal fun applyScratchDnsPatch(layout: ScratchDirLayout, dnsServers: List<String>) {
    RootfsPatcher().patch(
        layout.etcRootDir,
        RootfsPatchOptions(nameservers = dnsServers),
        recoverableGeneratedFiles = true,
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
    // The health check adds pinned NOFOLLOW stats for generated/copied overlay entries and
    // toolchain shims on every command. It is short-circuited when a tree was already repaired
    // or markers are invalid and exists so tampered generated files self-heal without waiting
    // for an unrelated reseed trigger; a future optimization could merge these checks into one
    // pinned traversal/cached root FD if per-command latency becomes noticeable on device.
    val needsSeed = repaired.isNotEmpty() ||
        !scratchOverlayMarkersValid(layout) ||
        !scratchGeneratedOverlayHealthy(sourceRootfs, layout)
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

/**
 * Health check for generated/copied overlay entries that are not covered by the marker/profile
 * check (allowlisted rootfs copies, generated symlinks, apk metadata, uv/fd shims). When an
 * existing generated entry is missing or was tampered (chmod 000, symlink/directory replacement,
 * wrong symlink target, wrong permissions), trigger a full static reseed; the reseed functions
 * safely replace any existing leaf via pinned NOFOLLOW helpers. Missing expected files from a
 * still-present rootfs source are also restored on the next command.
 */
private fun scratchGeneratedOverlayHealthy(sourceRootfs: File, layout: ScratchDirLayout): Boolean {
    var sourceOsReleaseRegular = false
    var sourceCertPemRegular = false
    for (spec in SCRATCH_SAFE_ETC_FILES) {
        val sourceAttrs = runCatching {
            WorkspaceSafeFiles.statRegularFileNoFollow(
                sourceRootfs,
                "etc/${spec.relPath}",
                "etc/${spec.relPath}",
            )
        }.getOrNull()
        val sourceRegular = sourceAttrs != null &&
            sourceAttrs.isRegularFile &&
            sourceAttrs.size() > 0L &&
            sourceAttrs.size() <= spec.maxBytes
        if (spec.relPath == "os-release") sourceOsReleaseRegular = sourceRegular
        if (spec.relPath == "ssl/cert.pem") sourceCertPemRegular = sourceRegular
        if (sourceRegular) {
            if (!existingCopiedFileIsHealthy(
                    root = layout.etcRootDir,
                    relPath = "etc/${spec.relPath}",
                    expectedPermissions = SCRATCH_ETC_FILE_PERMISSIONS,
                    expectedSize = sourceAttrs!!.size(),
                )
            ) {
                return false
            }
        }
    }
    if (!sourceOsReleaseRegular && isExecutableOrReadableRegularFile(sourceRootfs, "usr/lib/os-release")) {
        if (!existingSymlinkMatches(layout.etcRootDir, "etc/os-release", "/usr/lib/os-release")) {
            return false
        }
    }
    val certBundleHealthy = hasOwnerReadAccessNoFollow(
        layout.etcRootDir,
        "etc/ssl/certs/ca-certificates.crt",
    )
    if (!sourceCertPemRegular && certBundleHealthy) {
        if (!existingSymlinkMatches(layout.etcRootDir, "etc/ssl/cert.pem", "certs/ca-certificates.crt")) {
            return false
        }
    }

    val alpineRelease = readScratchSmallFileNoFollow(sourceRootfs, "etc/alpine-release", 64L * 1024)
    val alpineVersion = alpineRelease?.trim()
        ?.split('.')
        ?.takeIf { it.size >= 2 }
        ?.let { "${it[0]}.${it[1]}" }
        ?.takeIf { SCRATCH_ALPINE_VERSION.matches(it) }
    if (alpineVersion != null) {
        if (!existingCopiedFileIsHealthy(
                root = layout.etcRootDir,
                relPath = "etc/apk/repositories",
                expectedPermissions = SCRATCH_ETC_FILE_PERMISSIONS,
                expectedSize = alpineRepositoriesContent(alpineVersion).toByteArray(Charsets.UTF_8).size.toLong(),
            )
        ) {
            return false
        }
        readSafeAlpineArch(sourceRootfs)?.let { arch ->
            if (!existingCopiedFileIsHealthy(
                    root = layout.etcRootDir,
                    relPath = "etc/apk/arch",
                    expectedPermissions = SCRATCH_ETC_FILE_PERMISSIONS,
                    expectedSize = "$arch\n".toByteArray(Charsets.UTF_8).size.toLong(),
                )
            ) {
                return false
            }
        }
    } else if (!existingGeneratedFileIsSafeOrMissing(layout.etcRootDir, "etc/apk/repositories")) {
        return false
    }

    val dpkgAttrs = runCatching {
        WorkspaceSafeFiles.statRegularFileNoFollow(
            sourceRootfs,
            "var/lib/dpkg/status",
            "var/lib/dpkg/status",
        )
    }.getOrNull()
    if (dpkgAttrs != null &&
        dpkgAttrs.isRegularFile &&
        dpkgAttrs.size() > 0L &&
        dpkgAttrs.size() <= SCRATCH_DPKG_STATUS_MAX_BYTES
    ) {
        if (!existingCopiedFileIsHealthy(
                root = layout.varDir,
                relPath = "lib/dpkg/status",
                expectedPermissions = SCRATCH_ETC_FILE_PERMISSIONS,
                expectedSize = dpkgAttrs.size(),
            )
        ) {
            return false
        }
    }
    return scratchToolchainShimsHealthy(sourceRootfs, layout)
}

private fun existingCopiedFileIsHealthy(
    root: File,
    relPath: String,
    expectedPermissions: Set<PosixFilePermission>,
    expectedSize: Long,
): Boolean {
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
            val attrs = try {
                sds.getFileAttributeView(
                    leafName,
                    BasicFileAttributeView::class.java,
                    LinkOption.NOFOLLOW_LINKS,
                ).readAttributes()
            } catch (_: NoSuchFileException) {
                return@withPinnedDir false
            }
            if (attrs.isSymbolicLink || !attrs.isRegularFile || attrs.size() != expectedSize) {
                return@withPinnedDir false
            }
            sds.getFileAttributeView(
                leafName,
                PosixFileAttributeView::class.java,
                LinkOption.NOFOLLOW_LINKS,
            ).readAttributes().permissions() == expectedPermissions
        }
    } catch (_: Throwable) {
        false
    }
}

private fun existingGeneratedFileIsSafeOrMissing(root: File, relPath: String): Boolean {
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
            val attrs = try {
                sds.getFileAttributeView(
                    leafName,
                    BasicFileAttributeView::class.java,
                    LinkOption.NOFOLLOW_LINKS,
                ).readAttributes()
            } catch (_: NoSuchFileException) {
                return@withPinnedDir true
            }
            if (attrs.isSymbolicLink || !attrs.isRegularFile) return@withPinnedDir false
            sds.getFileAttributeView(
                leafName,
                PosixFileAttributeView::class.java,
                LinkOption.NOFOLLOW_LINKS,
            ).readAttributes().permissions() == SCRATCH_ETC_FILE_PERMISSIONS
        }
    } catch (_: NoSuchFileException) {
        true
    } catch (_: Throwable) {
        false
    }
}

private fun existingSymlinkMatches(root: File, relPath: String, target: String): Boolean {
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
            val leafSeg = dirPath.fileSystem.getPath(leaf)
            val attrs = try {
                sds.getFileAttributeView(
                    leafSeg,
                    BasicFileAttributeView::class.java,
                    LinkOption.NOFOLLOW_LINKS,
                ).readAttributes()
            } catch (_: NoSuchFileException) {
                return@withPinnedDir false
            }
            if (!attrs.isSymbolicLink) return@withPinnedDir false
            val existingTarget = readExistingSymlinkTargetNoFollow(
                parentSds = sds,
                parentPath = dirPath,
                leafSeg = leafSeg,
                expectedFileKey = attrs.fileKey(),
            )
            existingTarget == dirPath.fileSystem.getPath(target)
        }
    } catch (_: Throwable) {
        false
    }
}

private fun scratchToolchainShimsHealthy(sourceRootfs: File, layout: ScratchDirLayout): Boolean {
    val sharedUv = listOf("usr/bin/uv", "bin/uv").any { isExecutableRegularFile(sourceRootfs, it) }
    if (sharedUv) {
        // Shared uv must be used; any task-private /usr/local/bin/uv entry is unexpected.
        if (!entryAbsentNoFollow(layout.usrLocalDir, "bin/uv")) return false
    } else {
        val localUvAttrs = usableUvSourceAttrs(sourceRootfs, "usr/local/bin/uv")
        val homeUvAttrs = usableUvSourceAttrs(sourceRootfs, "root/.local/bin/uv")
        if (localUvAttrs != null) {
            if (existingExecutableDestinationState(
                    layout.usrLocalDir,
                    "bin/uv",
                    expectedSize = localUvAttrs.size(),
                ) != ExistingExecutableDestination.VALID
            ) {
                return false
            }
        } else if (homeUvAttrs != null) {
            if (existingExecutableDestinationState(
                    layout.homeDir,
                    ".local/bin/uv",
                    expectedSize = homeUvAttrs.size(),
                ) != ExistingExecutableDestination.VALID
            ) {
                return false
            }
            val symlinkOk = existingSymlinkMatches(layout.usrLocalDir, "bin/uv", "/root/.local/bin/uv")
            val fallbackFileOk = existingExecutableDestinationState(
                layout.usrLocalDir,
                "bin/uv",
                expectedSize = homeUvAttrs.size(),
            ) == ExistingExecutableDestination.VALID
            if (!symlinkOk && !fallbackFileOk) return false
        } else if (!entryAbsentNoFollow(layout.usrLocalDir, "bin/uv")) {
            // No usable uv source: a stale/injected task-private shim must be cleaned, not kept.
            return false
        }
    }
    val sharedFd = listOf("usr/bin/fd", "bin/fd").any { isExecutableRegularFile(sourceRootfs, it) }
    if (sharedFd) {
        if (!entryAbsentNoFollow(layout.usrLocalDir, "bin/fd")) return false
    } else {
        val fdfind = listOf("usr/bin/fdfind", "bin/fdfind")
            .firstOrNull { isExecutableRegularFile(sourceRootfs, it) }
        if (fdfind != null) {
            if (!existingSymlinkMatches(layout.usrLocalDir, "bin/fd", "/$fdfind")) return false
        } else if (!entryAbsentNoFollow(layout.usrLocalDir, "bin/fd")) {
            return false
        }
    }
    return true
}

private fun usableUvSourceAttrs(root: File, rel: String): BasicFileAttributes? {
    val attrs = runCatching {
        WorkspaceSafeFiles.statRegularFileNoFollow(root, rel, rel)
    }.getOrNull() ?: return null
    if (!attrs.isRegularFile || attrs.size() <= 0L || attrs.size() > SCRATCH_UV_MAX_BYTES) return null
    if (!hasExecutablePermission(root, rel)) return null
    return attrs
}

/**
 * Removes any existing leaf at task-private `/usr/local/bin/<leafName>` without following
 * symlinks or modifying external targets. Used when a shared tool takes precedence or when no
 * safe task-private shim source exists, so a guest-planted shim cannot persist across commands.
 */
private fun removeUnexpectedScratchUsrLocalShim(
    layout: ScratchDirLayout,
    leafName: String,
    label: String,
    reason: String,
    warnings: MutableList<String>,
) {
    try {
        WorkspaceSafeFiles.withPinnedDir(
            root = layout.usrLocalDir,
            dirSegments = listOf("bin"),
            createMissing = true,
        ) { sds, dirPath ->
            val leaf = dirPath.fileSystem.getPath(leafName)
            val exists = try {
                sds.getFileAttributeView(
                    leaf,
                    BasicFileAttributeView::class.java,
                    LinkOption.NOFOLLOW_LINKS,
                ).readAttributes()
                true
            } catch (_: NoSuchFileException) {
                false
            }
            if (!exists) return@withPinnedDir
            WorkspaceSafeFiles.deleteEntryInPinnedDirNoFollow(
                sds = sds,
                dirPath = dirPath,
                entryName = leafName,
                displayPath = label,
            )
            warnings += "$label removed unexpected task-private entry ($reason)"
        }
    } catch (error: Throwable) {
        warnings += "$label cleanup failed: ${error.message}"
    }
}

private fun entryAbsentNoFollow(root: File, relPath: String): Boolean = try {
    entryAttrsNoFollow(root, relPath) == null
} catch (_: Throwable) {
    false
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
    val expectedPermissions = PosixFilePermissions.fromString(fileMode)
    val expectedSize = attrs.size()
    return runCatching {
        if (existingCopiedFileIsHealthy(destRoot, destRel, expectedPermissions, expectedSize)) {
            return@runCatching true
        }
        if (entryExistsNoFollow(destRoot, destRel)) {
            warnings += "$label replaced invalid existing entry"
        }
        WorkspaceSafeFiles.openInputStreamNoFollow(sourceRootfs, sourceRel, sourceRel).use { input ->
            WorkspaceSafeFiles.replaceStreamNoFollowWithMeta(
                root = destRoot,
                relPath = destRel,
                inputStream = input,
                maxBytes = maxBytes,
                displayPath = label,
                permissions = expectedPermissions,
            )
        }
        true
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
    val sourceSize = attrs.size()
    return runCatching {
        when (existingExecutableDestinationState(destRoot, destRel, expectedSize = sourceSize)) {
            ExistingExecutableDestination.VALID -> return@runCatching CopyOutcome.ALREADY_PRESENT
            ExistingExecutableDestination.INVALID -> {
                warnings += "$label healed invalid existing destination"
            }
            ExistingExecutableDestination.MISSING -> Unit
        }
        WorkspaceSafeFiles.openInputStreamNoFollow(sourceRootfs, sourceRel, sourceRel).use { input ->
            WorkspaceSafeFiles.replaceStreamNoFollowWithMeta(
                root = destRoot,
                relPath = destRel,
                inputStream = input,
                maxBytes = maxBytes,
                displayPath = label,
                permissions = SCRATCH_EXECUTABLE_PERMISSIONS,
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
    expectedSize: Long? = null,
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
            if (expectedSize != null && attrs.size() != expectedSize) {
                return@withPinnedDir ExistingExecutableDestination.INVALID
            }
            val permissions = sds.getFileAttributeView(
                leafName,
                PosixFileAttributeView::class.java,
                LinkOption.NOFOLLOW_LINKS,
            ).readAttributes().permissions()
            if (permissions == SCRATCH_EXECUTABLE_PERMISSIONS) {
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
            val existingWasSymlink = existing?.isSymbolicLink == true
            if (existing != null && existing.isSymbolicLink) {
                val existingTarget = readExistingSymlinkTargetNoFollow(
                    parentSds = parentSds,
                    parentPath = parentPath,
                    leafSeg = leafSeg,
                    expectedFileKey = existing.fileKey(),
                )
                if (existingTarget == targetSeg) {
                    return@withPinnedDirAndRoot true
                }
            }

            // Stage the replacement link inside the pinned root before removing any existing
            // generated leaf (wrong symlink, regular file, or directory) so failures while
            // creating/validating the link leave the previous entry untouched.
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
                if (existing != null) {
                    val reason = if (existingWasSymlink) "target mismatch" else "not a symbolic link"
                    warnings += "$label symlink replaced existing entry ($reason)"
                    WorkspaceSafeFiles.deleteEntryInPinnedDirNoFollow(
                        sds = parentSds,
                        dirPath = parentPath,
                        entryName = leaf,
                        displayPath = label,
                    )
                } else {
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
                }
                verifyPinnedDirPath(parentSds, parentPath.toAbsolutePath(), "symlink parent")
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
