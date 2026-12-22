package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.preferences.TermuxDefaults
import me.rerere.rikkahub.data.preferences.TermuxRuntime
import me.rerere.rikkahub.data.termux.EmbeddedTermuxRunner
import me.rerere.rikkahub.data.termux.TermuxEnvironment
import me.rerere.rikkahub.data.termux.TermuxResult

/**
 * Process-scoped holder for the [EmbeddedTermuxRunner] singleton.
 *
 * The legacy free-function [runCommandCapture] (still called by [TranscribeAudioTool]) needs
 * access to the runner without a DI parameter. [LocalTools] calls
 * [setRunner] during tool construction so all subsequent [runCommandCapture] invocations
 * route through the embedded engine.
 */
internal object EmbeddedRunnerHolder {
    @Volatile
    private var runner: EmbeddedTermuxRunner? = null

    fun setRunner(r: EmbeddedTermuxRunner) {
        runner = r
    }

    fun get(): EmbeddedTermuxRunner? = runner
}

/**
 * Termux installation + integration probe used by both the LLM tool and the toggle row in
 * the assistant tools page.
 *
 * After the embedded Termux migration, [state] checks the embedded bootstrap (not the
 * external Termux APK). The [State] enum retains [NOT_INSTALLED], [NO_PERMISSION], and
 * [READY] for compatibility with existing UI consumers.
 */
internal object TermuxIntegration {
    enum class State { NOT_INSTALLED, NO_PERMISSION, READY }

    /**
     * Process-scoped timestamp of the last successful end-to-end smoke test. The toggle row
     * in the assistant Local-tools page reads this so the green indicator persists across
     * navigations within the session - without it the dot would reset to orange every time
     * the user left and re-entered the page. It also survives app restarts:
     * [me.rerere.rikkahub.data.preferences.TermuxPreferences] restores it from DataStore via
     * [restoreVerifiedAt] at startup and re-persists every change through [persister].
     */
    @Volatile
    var lastVerifiedOkAtMs: Long = 0L
        private set

    /**
     * Write-path for [lastVerifiedOkAtMs] set by
     * [me.rerere.rikkahub.data.preferences.TermuxPreferences] at startup, so every
     * [markVerifiedOk] / [clearVerified] persists to DataStore without this object needing
     * an Android [android.content.Context] of its own.
     */
    @Volatile
    var persister: ((Long) -> Unit)? = null

    fun markVerifiedOk() {
        lastVerifiedOkAtMs = System.currentTimeMillis()
        persister?.invoke(lastVerifiedOkAtMs)
    }

    fun clearVerified() {
        lastVerifiedOkAtMs = 0L
        persister?.invoke(lastVerifiedOkAtMs)
    }

    /**
     * Restore a timestamp persisted in a previous process, called once from
     * [me.rerere.rikkahub.data.preferences.TermuxPreferences]'s init block before any user
     * interaction. Does not invoke [persister] — the value already came from disk.
     */
    fun restoreVerifiedAt(ms: Long) {
        lastVerifiedOkAtMs = ms
    }

    /**
     * Check whether the embedded Termux bootstrap is installed. [NO_PERMISSION] is never
     * returned in the embedded model (the process inherits the app's own permissions), but
     * the state is retained for callers that still branch on it.
     */
    fun state(ctx: Context): State {
        val env = TermuxEnvironment(ctx)
        return if (env.isInstalled()) State.READY else State.NOT_INSTALLED
    }

    /**
     * Run a tiny `echo` smoke test through the embedded runner and check the output.
     * Returns true iff stdout contains our marker, proving the bootstrap bash works.
     */
    suspend fun verify(ctx: Context, timeoutMs: Long = TermuxRuntime.verifyTimeoutMs): VerifyResult {
        val runner = EmbeddedRunnerHolder.get()
            ?: return VerifyResult.OtherError("embedded termux runner not initialized")
        if (!runner.isInstalled()) return VerifyResult.NotInstalled
        val result = runner.runCommand(
            command = "echo RIKKAHUB_OK",
            timeoutMs = timeoutMs,
            wrapApt = false,
        )
        return if (result.exitCode == 0 && result.stdout.contains("RIKKAHUB_OK")) {
            VerifyResult.Ok
        } else {
            VerifyResult.OtherError("exit=${result.exitCode} stderr=${result.stderr}")
        }
    }

    sealed class VerifyResult {
        data object NotInstalled : VerifyResult()
        data object NoPermission : VerifyResult()
        data object AllowExternalAppsMissing : VerifyResult()
        data object Ok : VerifyResult()
        data class UnexpectedOutput(val stdout: String) : VerifyResult()
        data class OtherError(val message: String) : VerifyResult()
    }
}

/** Hard ceiling for the LLM-exposed `timeout_seconds` argument. */
private const val MAX_TIMEOUT_SECONDS = TermuxDefaults.MAX_COMMAND_TIMEOUT_SECONDS

internal sealed class CaptureResult {
    data class Success(
        val stdout: String,
        val stderr: String,
        val exitCode: Int,
    ) : CaptureResult()
    data object Timeout : CaptureResult()
    data object Denied : CaptureResult()
    data class OtherError(val message: String) : CaptureResult()
}

/**
 * Convert a [TermuxResult] from the embedded runner into the legacy [CaptureResult] sealed
 * type that [TranscribeAudioTool] pattern-matches on.
 *
 * - exitCode -1 with a timeout marker in stderr → [CaptureResult.Timeout]
 * - exitCode 127 ONLY when stderr proves the shell/process failed to start → [CaptureResult.OtherError]
 * - otherwise → [CaptureResult.Success] (preserving a command's own exit 127, e.g. `command not found`)
 */
internal fun TermuxResult.toCaptureResult(): CaptureResult {
    if (exitCode == -1 && stderr.contains("[command timed out")) {
        return CaptureResult.Timeout
    }
    if (isShellStartFailure(exitCode, stderr)) {
        return CaptureResult.OtherError(stderr.ifBlank { "exit code $exitCode" })
    }
    if (exitCode == -1) {
        return CaptureResult.OtherError(stderr.ifBlank { "exit code $exitCode" })
    }
    return CaptureResult.Success(stdout, stderr, exitCode)
}

private fun isShellStartFailure(exitCode: Int, stderr: String): Boolean {
    if (exitCode != 127) return false
    return stderr.contains("Failed to start", ignoreCase = true) ||
        stderr.contains("Failed to prepare embedded Termux", ignoreCase = true)
}

internal fun shellQuoteArg(arg: String): String = "'" + arg.replace("'", "'\\''") + "'"

/**
 * Extract the command string passed to `bash -c`/`-lc` from a launcher argument array.
 * Handles option clusters (`-lc`, `-xc`), flags that consume a value (`-o pipefail`,
 * `--rcfile file`), and arguments where the script itself starts with `-`
 * (`bash -c -x script` → command string is `-x`, matching bash semantics).
 */
internal fun extractBashCommandArgument(arguments: Array<String>): String? {
    var index = 0
    while (index < arguments.size) {
        val arg = arguments[index]
        if (arg == "--") return null
        if (arg.startsWith("--")) {
            index += if (arg == "--rcfile" || arg == "--init-file") 2 else 1
            continue
        }
        if (arg.startsWith("-") && arg.length > 1) {
            val flags = arg.substring(1)
            if (flags.contains('c')) {
                return arguments.getOrNull(index + 1)
            }
            index += if (flags.contains('o') || flags.contains('O')) 2 else 1
            continue
        }
        // A non-option argument before -c is a script filename, not a -c command string.
        return null
    }
    return null
}

/**
 * Dispatch a command through the embedded Termux runner and suspend until it completes (or
 * times out), returning the captured output as a [CaptureResult].
 *
 * This is the compatibility bridge for callers that still use the (executable, arguments,
 * workingDir) tuple shape - currently [TranscribeAudioTool]. The executable is expected to be
 * bash; the arguments array is joined into a single command string.
 */
internal suspend fun runCommandCapture(
    ctx: Context,
    executable: String,
    arguments: Array<String>,
    workingDir: String,
    timeoutMs: Long = TermuxRuntime.commandTimeoutMs,
): CaptureResult {
    val runner = EmbeddedRunnerHolder.get()
        ?: return CaptureResult.OtherError("embedded termux runner not initialized")

    // Build a single command string from the executable + arguments. Callers always use
    // bash -c "<script>", so we reconstruct: <executable> <arg1> <arg2> ...
    // The executable itself is bash, and the first arg is typically "-c" followed by the
    // script. We pass the script directly to runCommand which already uses bash -lc.
    val isBashLauncher = executable.endsWith("/bash") || executable.endsWith("/sh") ||
        executable == "bash" || executable == "sh"
    val command = if (isBashLauncher) {
        extractBashCommandArgument(arguments)
            ?: (listOf(executable) + arguments).joinToString(" ") { shellQuoteArg(it) }
    } else {
        (listOf(executable) + arguments).joinToString(" ") { shellQuoteArg(it) }
    }

    val result = runner.runCommand(
        command = command,
        workdir = workingDir.takeIf { java.io.File(it).isDirectory },
        timeoutMs = timeoutMs,
        wrapApt = false,
    )
    return result.toCaptureResult()
}

/**
 * LLM-callable termux command tool. Defaults to capture mode (background command, output
 * returned in the JSON envelope so the model can reason about it). Pass `interactive=true`
 * for the legacy "open visible session" mode - in the embedded model this runs the command
 * in a foreground process; output is still captured (unlike the old external Termux path
 * where the foreground session couldn't be read back).
 */
fun termuxRunCommandTool(
    @Suppress("UNUSED_PARAMETER") context: Context,
    embeddedTermuxRunner: EmbeddedTermuxRunner,
): Tool = Tool(
    name = "termux_run_command",
    description = """
        Run a shell command in the embedded Termux environment (Android host shell, not the proot workspace). Returns stdout, stderr, exit_code. Pass interactive=true for a foreground process. apt/apt-get are wrapped with noninteractive defaults automatically.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("command", buildJsonObject {
                    put("type", "string")
                    put("description", "Shell command line. Mutually exclusive with executable+arguments.")
                })
                put("executable", buildJsonObject {
                    put("type", "string")
                    put("description", "Absolute path to executable (pairs with arguments[]).")
                })
                put("arguments", buildJsonObject {
                    put("type", "array")
                    put("description", "Argument list when using executable mode")
                    put("items", buildJsonObject { put("type", "string") })
                })
                put("working_dir", buildJsonObject {
                    put("type", "string")
                    put("description", "Working directory. Defaults to the embedded Termux home.")
                })
                put("interactive", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Run in a foreground process (output still captured). Default false.")
                })
                put("background", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Launch fully detached (nohup) and return immediately with the PID. For servers/long-running processes. Default false.")
                })
                put("timeout_seconds", buildJsonObject {
                    put("type", "integer")
                    put("description", "Timeout in seconds (0/omit = default, max $MAX_TIMEOUT_SECONDS).")
                })
            }
        )
    },
    execute = { input ->
        val inputObj = input.jsonObject
        val rawCommand = inputObj["command"]?.jsonPrimitive?.contentOrNull
        val executable = inputObj["executable"]?.jsonPrimitive?.contentOrNull
        val argumentsElement = inputObj["arguments"]
        val workingDir = inputObj["working_dir"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() && java.io.File(it).isDirectory() }
            ?: TermuxRuntime.defaultWorkingDir
        val interactive = inputObj["interactive"]?.jsonPrimitive?.contentOrNull
            ?.toBooleanStrictOrNull() ?: false
        val background = inputObj["background"]?.jsonPrimitive?.contentOrNull
            ?.toBooleanStrictOrNull() ?: false
        // Read the user-configured default command timeout at call time. The LLM can override
        // per-call with timeout_seconds (0 = use runtime default, otherwise capped at
        // MAX_TIMEOUT_SECONDS = 600 s).
        val configuredTimeoutMs = TermuxRuntime.commandTimeoutMs
        val rawTimeout = input.jsonObject["timeout_seconds"]?.jsonPrimitive?.intOrNull
        val timeoutMs = when {
            rawTimeout == null || rawTimeout == 0 -> configuredTimeoutMs
            else -> rawTimeout.coerceIn(1, MAX_TIMEOUT_SECONDS).toLong() * 1000
        }

        if (rawCommand.isNullOrBlank() && executable.isNullOrBlank()) {
            return@Tool listOf(
                UIMessagePart.Text(
                    buildJsonObject { put("error", "either 'command' or 'executable' is required") }.toString()
                )
            )
        }
        if (!rawCommand.isNullOrBlank() && !executable.isNullOrBlank()) {
            return@Tool listOf(
                UIMessagePart.Text(
                    buildJsonObject { put("error", "command and executable are mutually exclusive") }.toString()
                )
            )
        }

        // The runner serializes first-use installation/repair with app startup. This avoids
        // rejecting a command while the bundled bootstrap is still being extracted.

        if (!rawCommand.isNullOrBlank()) {
            // APT non-interactive wrapping is handled inside EmbeddedTermuxRunner when
            // wrapApt=true (gated on TermuxRuntime.aptWrapEnabled). Background mode is also
            // handled by the runner's runCommandBackground. Here we just pick the right path.
            val (result, effectiveTimeoutMs) = if (background) {
                embeddedTermuxRunner.runCommandBackground(
                    command = rawCommand,
                    workdir = workingDir,
                ) to 10_000L
            } else {
                embeddedTermuxRunner.runCommand(
                    command = rawCommand,
                    workdir = workingDir,
                    timeoutMs = timeoutMs,
                    wrapApt = TermuxRuntime.aptWrapEnabled,
                ) to timeoutMs
            }
            return@Tool listOf(UIMessagePart.Text(formatResult(result, "capture", effectiveTimeoutMs)))
        }

        // executable + arguments mode: no wrapping, direct execution.
        val args: Array<String> = when (argumentsElement) {
            null -> emptyArray()
            is JsonArray -> {
                val mapped = ArrayList<String>(argumentsElement.size)
                for (elem in argumentsElement) {
                    val prim = elem as? JsonPrimitive
                    if (prim == null || !prim.isString) {
                        return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                            put("error", "invalid_arguments")
                            put("detail", "arguments must be an array of strings")
                        }.toString()))
                    }
                    mapped.add(prim.content)
                }
                mapped.toTypedArray()
            }
            else -> return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                put("error", "invalid_arguments")
                put("detail", "arguments must be an array of strings")
            }.toString()))
        }
        // Reconstruct a command string for the runner.
        val commandStr = (listOf(executable!!) + args.toList())
            .joinToString(" ") { shellQuoteArg(it) }
        val (result, effectiveTimeoutMs) = if (background) {
            embeddedTermuxRunner.runCommandBackground(
                command = commandStr,
                workdir = workingDir,
            ) to 10_000L
        } else {
            embeddedTermuxRunner.runCommand(
                command = commandStr,
                workdir = workingDir,
                timeoutMs = timeoutMs,
                wrapApt = false,
            ) to timeoutMs
        }
        // In interactive mode we still return the captured output (the embedded model can
        // always read it back, unlike the old external Termux foreground session).
        val mode = if (interactive) "interactive" else "capture"
        listOf(UIMessagePart.Text(formatResult(result, mode, effectiveTimeoutMs)))
    }
)

/**
 * Format an [TermuxResult] into the JSON envelope the LLM expects.
 */
private fun formatResult(
    result: TermuxResult,
    mode: String,
    timeoutMs: Long,
): String {
    val isTimeout = result.exitCode == -1 && result.stderr.contains("[command timed out")
    val payload = if (isTimeout) {
        buildJsonObject {
            put("error", "timeout")
            put("recovery", "Command did not return within ${timeoutMs / 1000}s. Increase timeout_seconds or check if the command is waiting for input.")
        }
    } else if (isShellStartFailure(result.exitCode, result.stderr)) {
        buildJsonObject {
            put("error", "termux_run_failed")
            put("reason", result.stderr)
        }
    } else {
        buildJsonObject {
            put("success", result.exitCode == 0)
            put("mode", mode)
            put("exit_code", result.exitCode)
            val maxOut = TermuxRuntime.maxStdoutBytes
            val maxErr = TermuxRuntime.maxStderrBytes
            put(
                "stdout",
                result.stdout.let {
                    val outBytes = it.toByteArray(Charsets.UTF_8).size
                    if (outBytes > maxOut) takeFirstUtf8Bytes(it, maxOut) + "\n…[truncated; ${outBytes - maxOut} bytes more]" else it
                }
            )
            if (result.stderr.isNotBlank()) {
                put(
                    "stderr",
                    result.stderr.let {
                        if (it.toByteArray(Charsets.UTF_8).size > maxErr) takeFirstUtf8Bytes(it, maxErr) + "\n…[truncated]" else it
                    }
                )
            }
            if (result.exitCode != 0) {
                put("note", "Non-zero exit code; check stderr.")
            }
        }
    }
    return payload.toString()
}

private fun takeFirstUtf8Bytes(value: String, maxBytes: Int): String {
    if (maxBytes <= 0) return ""
    if (value.toByteArray(Charsets.UTF_8).size <= maxBytes) return value
    var bytes = 0
    var index = 0
    while (index < value.length) {
        val codePoint = value.codePointAt(index)
        val width = when {
            codePoint < 0x80 -> 1
            codePoint < 0x800 -> 2
            codePoint < 0x10000 -> 3
            else -> 4
        }
        if (bytes + width > maxBytes) break
        bytes += width
        index += Character.charCount(codePoint)
    }
    return value.substring(0, index)
}
