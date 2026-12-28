package me.rerere.rikkahub.debug

import android.content.Context
import android.content.Intent
import java.io.ByteArrayOutputStream
import java.io.File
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

    private inline fun <reified T : Any> koinGet(): T? =
        runCatching { GlobalContext.get().get<T>() }.getOrNull()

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
        val script = runCatching {
            context.assets.open("debug/shell-probe.sh").bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrNull() ?: throw DebugBridgeException("probe_script_missing")

        val layout = ScratchDirLayout.under(File(context.cacheDir, "debug-shell-probe/${Uuid.random()}"))
        val probeStartedAt = System.currentTimeMillis()
        var result: WorkspaceCommandResult? = null
        var probeError: String? = null
        var artifactExported = false
        var artifactBytes = 0
        var artifactMatches = false
        var overlayWarnings: List<String> = emptyList()
        try {
            layout.ensurePrepared()
            overlayWarnings = prepareScratchStaticOverlay(linuxDir, layout)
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
        val denies = linkedMapOf<String, Pair<String, String?>>()
        val reads = linkedMapOf<String, Pair<String, String?>>()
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
                    val parts = line.split('\t', limit = 4)
                    if (parts.size >= 3) {
                        denies[parts[1]] = parts[2] to
                            parts.getOrNull(3)?.takeIf { it.isNotBlank() }?.take(200)
                    }
                }

                line.startsWith("READ\t") -> {
                    val parts = line.split('\t', limit = 4)
                    if (parts.size >= 3) {
                        reads[parts[1]] = parts[2] to
                            parts.getOrNull(3)?.takeIf { it.isNotBlank() }?.take(200)
                    }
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
        val ok = probeError == null && completedResult != null &&
            completedResult.exitCode == 0 && !completedResult.timedOut
        val probeErrorDetail = probeError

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
            } else {
                val failedExitCode = completedResult?.exitCode?.takeIf { it != 0 }
                if (failedExitCode != null) {
                    put("error", "probe_exit_nonzero")
                    put("detail", "exitCode=$failedExitCode")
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
            putJsonObject("deniedPaths") {
                denies.forEach { (path, info) ->
                    putJsonObject(path) {
                        put("status", info.first)
                        put("blocked", info.first != "accessible")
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
