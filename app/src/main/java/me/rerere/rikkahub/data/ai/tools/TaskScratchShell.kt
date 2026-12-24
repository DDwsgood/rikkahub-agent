package me.rerere.rikkahub.data.ai.tools

import android.content.Context
import android.os.Build
import java.io.File
import kotlin.uuid.Uuid
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.data.preferences.TermuxRuntime
import me.rerere.workspace.ProotShellRunner
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceManager

internal const val SCRATCH_SHELL = "workspace_scratch_shell"

/** A fresh guest root per task turn. Never use the user's manager, rootfs or bind mounts. */
internal class TaskScratchShell(private val context: Context) {
    private val root = Uuid.random().toString()
    private val manager = WorkspaceManager(
        baseDir = File(context.cacheDir, "task-shells"),
        shellRunner = ProotShellRunner(
            nativeLibraryDir = File(context.applicationInfo.nativeLibraryDir),
            mountWorkspace = false,
        ),
    )

    private fun install() {
        val x86 = Build.SUPPORTED_ABIS.firstOrNull() == "x86_64"
        val arch = if (x86) "x86_64" else "aarch64"
        RootfsInstaller(manager).installFromAssetOrUrl(
            root = root,
            assetName = "task-shell/$arch.tar.gz",
            // The installer selects gzip from the logical name; APK assets use .bin
            // to prevent Android packaging from transparently unpacking .gz files.
            openBundledAsset = { context.assets.open("task-shell/$arch.bin") },
            url = if (x86) BuildConfig.CORE_ROOTFS_X86_64_URL else BuildConfig.CORE_ROOTFS_AARCH64_URL,
            expectedSha256 = if (x86) BuildConfig.CORE_ROOTFS_X86_64_SHA256 else BuildConfig.CORE_ROOTFS_AARCH64_SHA256,
        )
    }

    fun tool(compatibilityMode: Boolean, authorized: suspend () -> Boolean) = Tool(
        name = SCRATCH_SHELL,
        description = "Run a foreground Alpine shell command in an isolated temporary environment, starting in /tmp. " +
            "Use ONLY /tmp for files; there is no /workspace, shared folder or phone storage. " +
            "Files survive calls in this task turn only and cannot be registered as artifacts. " +
            "Return results as text; request workspace access if files must outlive this turn.",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("command", buildJsonObject { put("type", "string") })
                    put("description", buildJsonObject { put("type", "string") })
                },
                required = listOf("command"),
            )
        },
        needsApproval = { true },
        execute = { input ->
            val command = input.jsonObject["command"]?.jsonPrimitive?.contentOrNull ?: error("command is required")
            WorkspacePathGuard.checkShellCommand(command)?.let { error(it) }
            check(authorized()) { "Temporary shell unavailable" }
            runInterruptible(Dispatchers.IO) {
                if (!manager.hasRootfs(root)) install()
            }
            check(authorized()) { "Temporary shell authorization changed" }
            val result = runInterruptible(Dispatchers.IO) {
                manager.executeCommand(
                    root = root,
                    command = command,
                    timeoutMillis = TermuxRuntime.commandTimeoutMs.coerceAtLeast(1_000L),
                    shellCompatibilityMode = compatibilityMode,
                )
            }
            listOf(UIMessagePart.Text(buildJsonObject {
                put("exitCode", result.exitCode)
                put("stdout", result.stdout)
                put("stderr", result.stderr)
                put("timedOut", result.timedOut)
                put("truncated", result.truncated)
            }.toString()))
        },
    )

    fun close() = manager.deleteWorkspace(root)
}
