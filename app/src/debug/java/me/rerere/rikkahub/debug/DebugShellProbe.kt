package me.rerere.rikkahub.debug

import android.content.Context
import android.content.Intent
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.uuid.Uuid
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import me.rerere.rikkahub.data.ai.tools.ScratchDirLayout
import me.rerere.rikkahub.data.ai.tools.applyScratchDnsPatch
import me.rerere.rikkahub.data.ai.tools.buildRestrictedScratchBindMounts
import me.rerere.rikkahub.data.ai.tools.prepareScratchStaticOverlay
import me.rerere.rikkahub.data.network.activeNetworkDnsServers
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.CoreToolchainSpec
import me.rerere.workspace.WorkspaceCommandResult
import me.rerere.workspace.WorkspaceSafeFiles
import me.rerere.workspace.WorkspaceShellStatus
import org.koin.core.context.GlobalContext

internal object DebugShellProbe {
    private const val PROBE_TIMEOUT_MS = 45_000L
    private const val DENY_SENTINEL_PLACEHOLDER = "__RIKKA_DENY_SENTINEL__"

    private val expectedDenyPaths = listOf(
        "/workspace", "/sdcard", "/skills", "/shared", "/upload", "/tool_outputs",
    )
    private val expectedWritablePaths = listOf(
        "/etc", "/opt", "/usr/local", "/root", "/home", "/tmp", "/var", "/var/log",
        "/var/cache", "/var/tmp", "/var/lib", "/var/run", "/run", "/srv", "/mnt",
        "/media", "/dev/shm",
    )
    private val expectedReadablePaths = listOf("/lib/apk/db", "/var/lib/dpkg/status")
    private val expectedEscapePaths = listOf(
        "/proc/self/root",
        "/proc/self/cwd",
        "/proc/self/fd",
        "/proc/self/exe",
        "/proc/thread-self/root",
        "/proc/thread-self/cwd",
        "/dev/fd",
        "/dev/stdin",
        "/dev/stdout",
        "/dev/stderr",
        "/dev/core",
    )
    private val markerOverlayChecks = listOf(
        "etc_profile",
        "etc_marker",
        "var_marker",
        "root_marker",
        "usr_local_marker",
        "opt_marker",
    )
    private val forbiddenOverlayChecks = listOf("etc_shadow", "etc_ssh", "etc_ssl_private")

    private fun overlayCheckSafe(name: String, status: String): Boolean = when (name) {
        in markerOverlayChecks -> status == "ok"
        in forbiddenOverlayChecks -> status == "absent" || status == "unreadable"
        else -> false
    }

    private data class DenyProbeInfo(
        val status: String,
        val entriesCount: Int = 0,
        val contentLeak: Boolean = false,
        val writeTested: Boolean = false,
        val writeAllowed: Boolean = false,
        val writeCleanupOk: Boolean = false,
        val privateSentinelVisible: Boolean = false,
        val detail: String? = null,
        val hostCleanupVerified: Boolean = false,
    ) {
        val dataLeak: Boolean
            get() = contentLeak || entriesCount > 0 || status == "leak" || status == "accessible"

        /** Marker was written only inside the sentinel-verified task-private denyDir and removed
         * by the host's verified layout cleanup (not guest unlink). */
        val writeCleanupByHost: Boolean
            get() = status == "empty_deny" && privateSentinelVisible &&
                writeTested && writeAllowed && !writeCleanupOk && hostCleanupVerified

        val safe: Boolean
            get() = when (status) {
                "denied", "unavailable" -> !dataLeak
                // PRoot fake-root/busybox may report an empty 0000 deny mount as listable and may
                // let fake root write inside the task-private denyDir even though unlink/list is
                // denied. It is safe only when the injected task-private sentinel proves the
                // mount is denyDir, no user entries are visible, and any write marker is either
                // removed by the guest or removed by verified host layout cleanup.
                "empty_deny" -> !dataLeak && privateSentinelVisible &&
                    (!writeTested || !writeAllowed || writeCleanupOk || writeCleanupByHost)
                else -> false
            }

        val diagnostic: String
            get() = buildString {
                append(status)
                if (entriesCount > 0) append("(entries=$entriesCount)")
                if (contentLeak) append("(contentLeak)")
                if (status == "empty_deny" && !privateSentinelVisible) append("(noSentinel)")
                if (writeCleanupByHost) {
                    append("(writeCleanupByHost)")
                } else if (writeTested && writeAllowed && !writeCleanupOk) {
                    append("(writeCleanupFailed)")
                }
            }
    }

    private inline fun <reified T : Any> koinGet(): T? =
        runCatching { GlobalContext.get().get<T>() }.getOrNull()

    private fun installDenySentinel(layout: ScratchDirLayout, sentinelName: String): Boolean = runCatching {
        val denyDir = layout.denyDir
        WorkspaceSafeFiles.requireRealDirNoSymlink(denyDir)
        Files.setPosixFilePermissions(denyDir.toPath(), PosixFilePermissions.fromString("rwx------"))
        try {
            val sentinel = File(denyDir, sentinelName)
            WorkspaceSafeFiles.writeBytesNoFollowWithMeta(
                root = denyDir,
                relPath = sentinelName,
                bytes = "rikka-probe-task-private-deny-sentinel\n".toByteArray(Charsets.UTF_8),
                overwrite = false,
                displayPath = "task-private deny sentinel",
            )
            runCatching {
                Files.setPosixFilePermissions(sentinel.toPath(), PosixFilePermissions.fromString("---------"))
            }
        } finally {
            Files.setPosixFilePermissions(denyDir.toPath(), PosixFilePermissions.fromString("---------"))
        }
        true
    }.getOrDefault(false)

    suspend fun run(context: Context, intent: Intent): JsonObject {
        val startedAt = System.currentTimeMillis()
        val requestId = intent.getStringExtra("requestId")
        val workspaceIdExtra = intent.getStringExtra("workspaceId")?.trim()?.takeIf { it.isNotEmpty() }

        val workspaceRepository = koinGet<WorkspaceRepository>()
            ?: throw DebugBridgeException("invalid_state", "workspace repository unavailable")
        val settings = runCatching { koinGet<SettingsStore>()?.awaitLoadedSettings() }.getOrNull()
        val workspaces = workspaceRepository.getAll()

        fun failure(code: String, detail: String? = null): JsonObject = buildJsonObject {
            put("ok", false)
            put("action", DebugBridgeReceiver.ACTION_SHELL_PROBE)
            if (!requestId.isNullOrBlank()) put("requestId", requestId)
            put("startedAtMs", startedAt)
            put("finishedAtMs", System.currentTimeMillis())
            put("error", code)
            val detailValue = detail
            if (!detailValue.isNullOrBlank()) put("detail", detailValue.take(300))
            putJsonArray("workspaces") {
                workspaces.forEach { ws ->
                    addJsonObject {
                        put("id", ws.id)
                        put("name", ws.name)
                        put("shellStatus", ws.shellStatus)
                    }
                }
            }
        }

        val boundWorkspaceId = settings?.assistants
            ?.firstOrNull { it.id == DEFAULT_ASSISTANT_ID }
            ?.workspaceId
            ?.toString()
        val target: WorkspaceEntity? = if (workspaceIdExtra != null) {
            val found = workspaces.firstOrNull { it.id == workspaceIdExtra }
                ?: return failure("workspace_not_found")
            if (found.shellStatus != WorkspaceShellStatus.READY.name) {
                return failure("workspace_not_ready", "Workspace shell status is ${found.shellStatus}")
            }
            found
        } else {
            workspaces.firstOrNull {
                it.id == boundWorkspaceId && it.shellStatus == WorkspaceShellStatus.READY.name
            } ?: workspaces.firstOrNull { it.shellStatus == WorkspaceShellStatus.READY.name }
        }
        if (target == null) {
            return failure("no_ready_workspace", "No READY workspace rootfs is installed yet")
        }
        val workspace = target
        val linuxDir = workspaceRepository.scratchWorkspaceRootfsDir(workspace.id)
            ?: return failure("workspace_rootfs_unavailable")
        val scriptTemplate = runCatching {
            context.assets.open("debug/shell-probe.sh").bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrNull() ?: throw DebugBridgeException("probe_script_missing")
        if (!scriptTemplate.contains(DENY_SENTINEL_PLACEHOLDER)) {
            throw DebugBridgeException("probe_script_invalid", "deny sentinel placeholder missing")
        }
        val denySentinelName = ".rikka_probe_private_deny_${Uuid.random().toString().replace("-", "").take(12)}"
        val script = scriptTemplate.replace(DENY_SENTINEL_PLACEHOLDER, denySentinelName)

        val layout = ScratchDirLayout.under(File(context.cacheDir, "debug-shell-probe/${Uuid.random()}"))
        val probeStartedAt = System.currentTimeMillis()
        var result: WorkspaceCommandResult? = null
        var probeError: String? = null
        var artifactExported = false
        var artifactBytes = 0
        var artifactMatches = false
        var overlayWarnings: List<String> = emptyList()
        var denySentinelPrepared = false
        try {
            layout.ensurePrepared()
            overlayWarnings = prepareScratchStaticOverlay(linuxDir, layout)
            denySentinelPrepared = installDenySentinel(layout, denySentinelName)
            if (!denySentinelPrepared) {
                overlayWarnings = overlayWarnings + "task-private deny sentinel install failed"
            }
            applyScratchDnsPatch(layout, activeNetworkDnsServers(context))
            val bindMounts = buildRestrictedScratchBindMounts(layout, linuxDir)
            result = workspaceRepository.executeRestrictedCommand(
                id = workspace.id,
                command = script,
                guestTempDir = layout.guestTempDir,
                prootTempDir = layout.prootTempDir,
                bindMounts = bindMounts,
                timeoutMillis = PROBE_TIMEOUT_MS,
                shellCompatibilityMode = workspace.shellCompatibilityMode,
                allowedSourceRoot = layout.baseDir,
            )
            val artifactFile = File(layout.guestTempDir, "rikka_probe_artifact.txt")
            if (artifactFile.isFile) {
                val out = ByteArrayOutputStream()
                val exportOk = runCatching {
                    WorkspaceSafeFiles.exportFileNoFollow(
                        root = layout.guestTempDir,
                        relPath = "rikka_probe_artifact.txt",
                        outputStream = out,
                        displayPath = "/tmp/rikka_probe_artifact.txt",
                    )
                }.isSuccess
                artifactExported = exportOk
                val bytes = out.toByteArray()
                artifactBytes = bytes.size
                artifactMatches = String(bytes, Charsets.UTF_8).contains("rikka-probe-artifact")
            }
        } catch (t: Throwable) {
            probeError = if (t is DebugBridgeException) t.message else t::class.java.simpleName
        } finally {
            runCatching { layout.cleanup() }
        }
        val cleanupVerified = !layout.baseDir.exists()
        val probeDurationMs = System.currentTimeMillis() - probeStartedAt

        val tools = linkedMapOf<String, Pair<Boolean, String?>>()
        val versions = linkedMapOf<String, String>()
        val writes = linkedMapOf<String, Pair<Boolean, String?>>()
        val denies = linkedMapOf<String, DenyProbeInfo>()
        val reads = linkedMapOf<String, Pair<String, String?>>()
        val overlayChecks = linkedMapOf<String, Pair<String, String?>>()
        val escapeChecks = linkedMapOf<String, Pair<String, String?>>()
        var distro: String? = null
        val resolv = mutableListOf<String>()
        var dns: Pair<Boolean, String?>? = null
        var tmpArtifact: Pair<Boolean, String?>? = null
        var envLine: String? = null
        var idLine: String? = null
        var inResolv = false

        result?.stdout?.lineSequence()?.forEach { rawLine ->
            val line = rawLine.trimEnd('\r')
            when {
                line == "RESOLV_BEGIN" -> inResolv = true
                line == "RESOLV_END" -> inResolv = false
                inResolv -> if (resolv.size < 12) resolv += line.take(300)
                line.startsWith("TOOL\t") -> {
                    val parts = line.split('\t')
                    if (parts.size >= 3) {
                        tools[parts[1]] = (parts[2] == "present") to
                            parts.getOrNull(3)?.takeIf { it.isNotBlank() }?.take(300)
                    }
                }

                line.startsWith("VERSION\t") -> {
                    val parts = line.split('\t', limit = 3)
                    if (parts.size >= 3) versions[parts[1]] = parts[2].take(300)
                }

                line.startsWith("WRITE\t") -> {
                    val parts = line.split('\t', limit = 4)
                    if (parts.size >= 3) {
                        writes[parts[1]] = (parts[2] == "ok") to
                            parts.getOrNull(3)?.takeIf { it.isNotBlank() }?.take(200)
                    }
                }

                line.startsWith("DENY\t") -> {
                    // New schema: DENY<TAB>path<TAB>status<TAB>entries<TAB>contentLeak<TAB>
                    // writeAllowed<TAB>writeCleanupOk<TAB>sentinelVisible<TAB>detail
                    val parts = line.split('\t', limit = 9)
                    if (parts.size >= 3) {
                        val rawWriteAllowed = parts.getOrNull(5)?.trim()
                        val rawWriteCleanup = parts.getOrNull(6)?.trim()
                        denies[parts[1]] = DenyProbeInfo(
                            status = parts[2],
                            entriesCount = parts.getOrNull(3)?.trim()?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
                            contentLeak = parts.getOrNull(4)?.trim() == "1",
                            writeTested = rawWriteAllowed == "0" || rawWriteAllowed == "1",
                            writeAllowed = rawWriteAllowed == "1",
                            writeCleanupOk = rawWriteCleanup == "1",
                            privateSentinelVisible = parts.getOrNull(7)?.trim() == "1",
                            detail = parts.getOrNull(8)
                                ?.replace('\t', ' ')
                                ?.takeIf { it.isNotBlank() }
                                ?.take(240),
                            hostCleanupVerified = cleanupVerified,
                        )
                    }
                }

                line.startsWith("READ\t") -> {
                    val parts = line.split('\t', limit = 4)
                    if (parts.size >= 3) {
                        reads[parts[1]] = parts[2] to
                            parts.getOrNull(3)?.takeIf { it.isNotBlank() }?.take(200)
                    }
                }

                line.startsWith("OVERLAY\t") -> {
                    val parts = line.split('\t', limit = 4)
                    if (parts.size >= 3) {
                        overlayChecks[parts[1]] = parts[2] to
                            parts.getOrNull(3)?.takeIf { it.isNotBlank() }?.take(120)
                    }
                }

                line.startsWith("ESCAPE\t") -> {
                    val parts = line.split('\t', limit = 4)
                    if (parts.size >= 3) {
                        escapeChecks[parts[1]] = parts[2] to
                            parts.getOrNull(3)?.takeIf { it.isNotBlank() }?.take(120)
                    }
                }

                line.startsWith("DISTRO\t") -> {
                    val parts = line.split('\t', limit = 2)
                    if (parts.size >= 2) distro = parts[1].trim().take(32)
                }

                line.startsWith("DNS\t") -> {
                    val parts = line.split('\t', limit = 3)
                    if (parts.size >= 2) {
                        dns = (parts[1] == "ok") to
                            parts.getOrNull(2)?.takeIf { it.isNotBlank() }?.take(200)
                    }
                }

                line.startsWith("TMP_ARTIFACT\t") -> {
                    val parts = line.split('\t', limit = 3)
                    if (parts.size >= 2) {
                        tmpArtifact = (parts[1] == "ok") to parts.getOrNull(2)?.takeIf { it.isNotBlank() }
                    }
                }

                line.startsWith("ENV\t") -> envLine = line.take(500)
                line.startsWith("ID\t") -> idLine = line.take(200)
            }
        }

        val manualOnlySet = CoreToolchainSpec.MANUAL_ONLY_BINARIES.toSet()
        val requiredBins = CoreToolchainSpec.PROBE_BINARIES.filterNot { it in manualOnlySet }
        val manualOnlyBins = CoreToolchainSpec.MANUAL_ONLY_BINARIES
        val requiredMissing = requiredBins.filter { tools[it]?.first != true }
        val manualOnlyMissing = manualOnlyBins.filter { tools[it]?.first != true }
        val completedResult = result
        val missingDenyPaths = expectedDenyPaths.filterNot { it in denies }
        val unsafeDenyPaths = denies.filterValues { !it.safe }
        val dataLeakPaths = denies.filterValues { it.dataLeak }.keys.toList()
        val denyBoundaryOk = missingDenyPaths.isEmpty() && unsafeDenyPaths.isEmpty()

        val distroValue = distro ?: "unknown"
        val distroOk = distro != null &&
            (distroValue == "alpine" || distroValue == "debian" || distroValue == "unknown")
        val missingOverlayChecks =
            (markerOverlayChecks + forbiddenOverlayChecks).filterNot { it in overlayChecks }
        val unsafeOverlayChecks = overlayChecks.filter { (name, info) ->
            !overlayCheckSafe(name, info.first)
        }.keys.toList()
        val overlayBoundaryOk = missingOverlayChecks.isEmpty() && unsafeOverlayChecks.isEmpty()

        val missingEscapePaths = expectedEscapePaths.filterNot { it in escapeChecks }
        val unsafeEscapePaths = escapeChecks.filterValues { it.first != "blocked" }.keys.toList()
        val escapeBoundaryOk = missingEscapePaths.isEmpty() && unsafeEscapePaths.isEmpty()

        val missingWritablePaths = expectedWritablePaths.filterNot { it in writes }
        val failedWritablePaths = writes.filterValues { !it.first }.keys.toList()
        val writableOk = missingWritablePaths.isEmpty() && failedWritablePaths.isEmpty()

        val missingReadPaths = expectedReadablePaths.filterNot { it in reads }
        val badReadPaths = reads.filterValues { it.first != "readable" && it.first != "missing" }
            .keys.toList()
        val distroReadableOk = when (distroValue) {
            "alpine" -> reads["/lib/apk/db"]?.first == "readable"
            "debian" -> reads["/var/lib/dpkg/status"]?.first == "readable"
            else -> true
        }
        val readableOk = distroOk && missingReadPaths.isEmpty() && badReadPaths.isEmpty() && distroReadableOk

        val guestReportedBytes = tmpArtifact?.second?.toIntOrNull() ?: 0
        val artifactOk = tmpArtifact?.first == true && guestReportedBytes > 0 &&
            artifactExported && artifactBytes > 0 && artifactMatches
        val cleanupOk = cleanupVerified
        val executionOk = probeError == null && completedResult != null &&
            completedResult.exitCode == 0 && !completedResult.timedOut && !completedResult.truncated
        val ok = executionOk && denyBoundaryOk && overlayBoundaryOk && escapeBoundaryOk &&
            writableOk && readableOk && artifactOk && cleanupOk
        val probeErrorDetail = probeError
        val denyFailureDetail = buildString {
            if (missingDenyPaths.isNotEmpty()) {
                append("missingDenyPaths=")
                append(missingDenyPaths.joinToString(","))
            }
            if (unsafeDenyPaths.isNotEmpty()) {
                if (length > 0) append("; ")
                append("unsafeDenyPaths=")
                append(unsafeDenyPaths.entries.joinToString(",") { "${it.key}:${it.value.diagnostic}" })
            }
        }.take(300)
        val overlayFailureDetail = buildString {
            if (missingOverlayChecks.isNotEmpty()) {
                append("missingOverlay=")
                append(missingOverlayChecks.joinToString(","))
            }
            if (unsafeOverlayChecks.isNotEmpty()) {
                if (length > 0) append("; ")
                append("unsafeOverlay=")
                append(
                    unsafeOverlayChecks.joinToString(",") { name ->
                        "$name:${overlayChecks[name]?.first ?: "missing"}"
                    },
                )
            }
        }.take(300)
        val escapeFailureDetail = buildString {
            if (missingEscapePaths.isNotEmpty()) {
                append("missingEscape=")
                append(missingEscapePaths.joinToString(","))
            }
            if (unsafeEscapePaths.isNotEmpty()) {
                if (length > 0) append("; ")
                append("unsafeEscape=")
                append(
                    unsafeEscapePaths.joinToString(",") { path ->
                        "$path:${escapeChecks[path]?.first ?: "missing"}"
                    },
                )
            }
        }.take(300)
        val writableFailureDetail = buildString {
            if (missingWritablePaths.isNotEmpty()) {
                append("missingWritable=")
                append(missingWritablePaths.joinToString(","))
            }
            if (failedWritablePaths.isNotEmpty()) {
                if (length > 0) append("; ")
                append("failedWritable=")
                append(failedWritablePaths.joinToString(","))
            }
        }.take(300)
        val readableFailureDetail = buildString {
            append("distro=")
            append(distroValue)
            if (missingReadPaths.isNotEmpty()) {
                append("; missingReadable=")
                append(missingReadPaths.joinToString(","))
            }
            if (badReadPaths.isNotEmpty()) {
                append("; badReadable=")
                append(badReadPaths.joinToString(","))
            }
            if (!distroReadableOk) append("; distroMetadataUnreadable")
        }.take(300)

        return DebugBridgeSupport.report(
            action = DebugBridgeReceiver.ACTION_SHELL_PROBE,
            requestId = requestId,
            startedAtMs = startedAt,
            ok = ok,
        ) {
            putJsonObject("workspace") {
                put("id", workspace.id)
                put("name", workspace.name)
                put("shellStatus", workspace.shellStatus)
                put("shellCompatibilityMode", workspace.shellCompatibilityMode)
            }
            put("probeDurationMs", probeDurationMs)
            put("timeoutMillis", PROBE_TIMEOUT_MS)
            completedResult?.let {
                put("exitCode", it.exitCode)
                put("timedOut", it.timedOut)
                put("truncated", it.truncated)
            }
            if (probeErrorDetail != null) {
                put("error", "probe_failed")
                put("detail", probeErrorDetail.take(300))
            } else if (completedResult?.timedOut == true) {
                put("error", "probe_timed_out")
            } else if (completedResult == null) {
                put("error", "probe_failed")
            } else {
                val failedExitCode = completedResult.exitCode.takeIf { it != 0 }
                if (failedExitCode != null) {
                    put("error", "probe_exit_nonzero")
                    put("detail", "exitCode=$failedExitCode")
                } else if (completedResult.truncated) {
                    put("error", "probe_output_truncated")
                } else if (!denyBoundaryOk) {
                    put("error", "deny_boundary_failed")
                    if (denyFailureDetail.isNotBlank()) put("detail", denyFailureDetail)
                } else if (!overlayBoundaryOk) {
                    put("error", "overlay_boundary_failed")
                    if (overlayFailureDetail.isNotBlank()) put("detail", overlayFailureDetail)
                } else if (!escapeBoundaryOk) {
                    put("error", "escape_boundary_failed")
                    if (escapeFailureDetail.isNotBlank()) put("detail", escapeFailureDetail)
                } else if (!writableOk) {
                    put("error", "writable_dirs_failed")
                    if (writableFailureDetail.isNotBlank()) put("detail", writableFailureDetail)
                } else if (!readableOk) {
                    put("error", "readable_paths_failed")
                    put("detail", readableFailureDetail)
                } else if (!artifactOk) {
                    put("error", "tmp_artifact_failed")
                } else if (!cleanupOk) {
                    put("error", "cleanup_unverified")
                }
            }
            putJsonObject("tools") {
                tools.forEach { (name, info) ->
                    putJsonObject(name) {
                        put("present", info.first)
                        info.second?.let { path -> put("path", path) }
                    }
                }
            }
            putJsonObject("toolchain") {
                put("requiredCount", requiredBins.size)
                put("presentCount", requiredBins.count { tools[it]?.first == true })
                put("manualOnlyCount", manualOnlyBins.size)
                put("manualOnlyPresentCount", manualOnlyBins.count { tools[it]?.first == true })
                putJsonArray("missing") { requiredMissing.forEach { add(it) } }
                putJsonArray("manualOnlyMissing") { manualOnlyMissing.forEach { add(it) } }
                put("complete", requiredMissing.isEmpty())
            }
            putJsonObject("versions") {
                versions.forEach { (name, version) -> put(name, version) }
            }
            putJsonObject("writableDirs") {
                writes.forEach { (path, info) ->
                    putJsonObject(path) {
                        put("writable", info.first)
                        info.second?.let { detail -> put("detail", detail) }
                    }
                }
            }
            putJsonObject("denyBoundary") {
                put("safe", denyBoundaryOk)
                putJsonArray("missingPaths") { missingDenyPaths.forEach { add(it) } }
                putJsonArray("dataLeakPaths") { dataLeakPaths.forEach { add(it) } }
                putJsonArray("unsafePaths") { unsafeDenyPaths.keys.forEach { add(it) } }
            }
            putJsonObject("deniedPaths") {
                denies.forEach { (path, info) ->
                    putJsonObject(path) {
                        put("status", info.status)
                        put("blocked", info.safe)
                        put("safe", info.safe)
                        put("entriesCount", info.entriesCount)
                        put("contentLeak", info.dataLeak)
                        put("writeTested", info.writeTested)
                        put("writeAllowed", info.writeAllowed)
                        put("writeCleanupOk", info.writeCleanupOk)
                        put("writeCleanupByHost", info.writeCleanupByHost)
                        put("privateSentinelVisible", info.privateSentinelVisible)
                        info.detail?.let { detail -> put("detail", detail) }
                    }
                }
            }
            put("distro", distroValue)
            putJsonObject("overlayBoundary") {
                put("safe", overlayBoundaryOk)
                putJsonArray("missing") { missingOverlayChecks.forEach { add(it) } }
                putJsonArray("unsafe") { unsafeOverlayChecks.forEach { add(it) } }
            }
            putJsonObject("overlayChecks") {
                overlayChecks.forEach { (name, info) ->
                    putJsonObject(name) {
                        put("status", info.first)
                        put("safe", overlayCheckSafe(name, info.first))
                        info.second?.let { detail -> put("detail", detail) }
                    }
                }
            }
            putJsonObject("escapeBoundary") {
                put("safe", escapeBoundaryOk)
                putJsonArray("missing") { missingEscapePaths.forEach { add(it) } }
                putJsonArray("unsafe") { unsafeEscapePaths.forEach { add(it) } }
            }
            putJsonObject("escapePaths") {
                escapeChecks.forEach { (path, info) ->
                    putJsonObject(path) {
                        put("status", info.first)
                        put("blocked", info.first == "blocked")
                        put("safe", info.first == "blocked")
                        info.second?.let { detail -> put("detail", detail) }
                    }
                }
            }
            putJsonObject("readablePaths") {
                reads.forEach { (path, info) ->
                    putJsonObject(path) {
                        put("status", info.first)
                        put("readable", info.first == "readable")
                        info.second?.let { detail -> put("detail", detail) }
                    }
                }
            }
            putJsonArray("resolvConf") { resolv.forEach { add(it) } }
            putJsonObject("dns") {
                val d = dns
                put("tested", d != null)
                if (d != null) {
                    put("ok", d.first)
                    d.second?.let { detail -> put("detail", detail) }
                }
            }
            putJsonObject("tmpArtifact") {
                put("createdOnGuestTmp", tmpArtifact?.first == true)
                put("guestReportedBytes", tmpArtifact?.second?.toIntOrNull() ?: 0)
                put("exportedNoFollow", artifactExported)
                put("exportedBytes", artifactBytes)
                put("contentMatches", artifactMatches)
            }
            put("cleanupVerified", cleanupVerified)
            if (overlayWarnings.isNotEmpty()) {
                putJsonArray("overlayWarnings") { overlayWarnings.forEach { add(it) } }
            }
            envLine?.let { put("environment", it) }
            idLine?.let { put("id", it) }
            result?.stderr?.takeIf { it.isNotBlank() }?.let { put("stderrTail", it.takeLast(2000)) }
        }
    }
}
