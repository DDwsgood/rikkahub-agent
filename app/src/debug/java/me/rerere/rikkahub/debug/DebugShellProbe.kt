package me.rerere.rikkahub.debug

import android.content.Context
import android.content.Intent
import java.nio.file.Files
import java.nio.file.LinkOption
import me.rerere.workspace.WorkspaceTempDirs
import kotlin.uuid.Uuid
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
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
    private const val ARTIFACT_PLACEHOLDER = "__RIKKA_ARTIFACT__"
    private val expectedDataPaths = listOf("/workspace", "/sdcard")
    private val expectedReadablePaths = listOf("/lib/apk/db", "/var/lib/dpkg/status")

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
        val linuxDir = workspaceRepository.readyRootfsDir(workspace.id)
            ?: return failure("workspace_rootfs_unavailable")
        val scriptTemplate = runCatching {
            context.assets.open("debug/shell-probe.sh").bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrNull() ?: throw DebugBridgeException("probe_script_missing")
        if (!scriptTemplate.contains(ARTIFACT_PLACEHOLDER)) throw DebugBridgeException("probe_script_invalid")
        val artifactName = ".rikka-probe-${Uuid.random()}"
        val guestTmp = WorkspaceTempDirs.guestTempDir(checkNotNull(linuxDir.parentFile))
        val probeStartedAt = System.currentTimeMillis()
        var result: WorkspaceCommandResult? = null
        var probeError: String? = null
        var artifactBytes = 0
        var artifactMatches = false
        try {
            result = workspaceRepository.executeCommand(
                id = workspace.id,
                command = scriptTemplate.replace(ARTIFACT_PLACEHOLDER, artifactName),
                timeoutMillis = PROBE_TIMEOUT_MS,
                sharedWorker = true,
            )
            if (result.stdout.contains("TMP_ARTIFACT\tok\t")) {
                val bytes = workspaceRepository.readRootfsBytes(workspace.id, "/tmp/$artifactName", 128L)
                artifactBytes = bytes.size
                artifactMatches = bytes.decodeToString() == "rikka-probe-artifact\n"
            }
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            probeError = t::class.java.simpleName
        } finally {
            runCatching { WorkspaceSafeFiles.deleteChildInRootNoFollow(guestTmp, artifactName, recursive = false) }
        }
        val cleanupVerified = Files.notExists(guestTmp.resolve(artifactName).toPath(), LinkOption.NOFOLLOW_LINKS)
        val probeDurationMs = System.currentTimeMillis() - probeStartedAt

        val tools = linkedMapOf<String, Pair<Boolean, String?>>()
        val versions = linkedMapOf<String, String>()
        val dataPaths = linkedMapOf<String, String>()
        val reads = linkedMapOf<String, Pair<String, String?>>()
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

                line.startsWith("DATA_PATH\t") -> {
                    val parts = line.split('\t', limit = 3)
                    if (parts.size == 3) dataPaths[parts[1]] = parts[2]
                }

                line.startsWith("READ\t") -> {
                    val parts = line.split('\t', limit = 4)
                    if (parts.size >= 3) {
                        reads[parts[1]] = parts[2] to
                            parts.getOrNull(3)?.takeIf { it.isNotBlank() }?.take(200)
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
        val dataPathsOk = expectedDataPaths.all { dataPaths[it] in setOf("absent", "empty") }
        val distroValue = distro ?: "unknown"
        val distroOk = distro != null &&
            (distroValue == "alpine" || distroValue == "debian" || distroValue == "unknown")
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
            artifactBytes == guestReportedBytes && artifactMatches
        val cleanupOk = cleanupVerified
        val executionOk = probeError == null && completedResult != null &&
            completedResult.exitCode == 0 && !completedResult.timedOut && !completedResult.truncated
        val ok = executionOk && dataPathsOk && readableOk && artifactOk && cleanupOk
        val probeErrorDetail = probeError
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
                } else if (!dataPathsOk) {
                    put("error", "unexpected_data_paths")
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
            put("shellMode", "shared_worker")
            put("distro", distroValue)
            putJsonObject("dataPaths") {
                expectedDataPaths.forEach { path -> put(path, dataPaths[path] ?: "unknown") }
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
                put("exportedNoFollow", artifactBytes > 0)
                put("exportedBytes", artifactBytes)
                put("contentMatches", artifactMatches)
            }
            put("cleanupVerified", cleanupVerified)
            envLine?.let { put("environment", it) }
            idLine?.let { put("id", it) }
            result?.stderr?.takeIf { it.isNotBlank() }?.let { put("stderrTail", it.takeLast(2000)) }
        }
    }
}
