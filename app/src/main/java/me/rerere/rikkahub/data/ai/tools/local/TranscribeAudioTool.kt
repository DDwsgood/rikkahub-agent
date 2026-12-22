package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.data.bot.CapabilityPack
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import java.io.File

// Whisper model paths that whisper-cli checks by default, in preference order.
// The first path that contains a .bin file wins. The user only needs one model.
// Paths point to the embedded Termux home (not the external Termux app).
internal val WHISPER_MODEL_SEARCH_PATHS: List<String>
    get() = listOf(
        // Standard whisper.cpp package default
        "$TERMUX_HOME_DIR/.cache/whisper-models",
        // Common alternate location used by manual builds
        "$TERMUX_HOME_DIR/whisper.cpp/models",
        // Our own suggested install path (documented in error hint)
        "$TERMUX_HOME_DIR/.local/share/whisper",
    )

// Candidate locations of the whisper-cli binary, in priority order.
// Built-from-source installs (`git clone whisper.cpp && cmake -B build && cmake --build build`)
// typically place the binary in `~/whisper.cpp/build/bin/`. Older builds named the binary
// `main` instead of `whisper-cli`. Some manual installs symlink into `~/.local/bin`.
// We check explicit candidates BEFORE falling back to PATH so manual builds work even
// without symlinking into Termux's $PATH.
private val WHISPER_CLI_CANDIDATES: List<String>
    get() = listOf(
        // 1. pkg install (when/if it lands)
        "$TERMUX_BIN_DIR/whisper-cli",
        // 2. Built-from-source — current upstream binary name (post-rename)
        "$TERMUX_HOME_DIR/whisper.cpp/build/bin/whisper-cli",
        // 3. Built-from-source — legacy binary name, still used by older checkouts
        "$TERMUX_HOME_DIR/whisper.cpp/build/bin/main",
        "$TERMUX_HOME_DIR/whisper.cpp/main",
        // 4. User's local-bin symlink convention
        "$TERMUX_HOME_DIR/.local/bin/whisper-cli",
    )

// The preferred model. tiny is the smallest (75 MB) and works offline.
internal const val PREFERRED_MODEL_NAME = "ggml-tiny.bin"

/**
 * LLM-callable audio transcription tool. Delegates to whisper.cpp's `whisper-cli`
 * binary which must be installed in Termux (`pkg install whisper.cpp`).
 *
 * This tool registers under the *Termux* toggle in LocalTools — it has a hard
 * transitive dependency on Termux being available. It is NOT its own toggle.
 *
 * Future plan: replace the Termux shell-out with bundled whisper.cpp via NDK/JNI so
 * there is no Termux dependency. That work is tracked as a separate spec phase.
 */
fun transcribeAudioFileTool(context: Context): Tool = Tool(
    name = "transcribe_audio_file",
    description = "Transcribe speech in an audio file via whisper.cpp on Termux (OGG/Opus, WAV, MP3, M4A, FLAC). Returns text + detected language + duration. Path absolute or ~.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("path", buildJsonObject {
                    put("type", "string")
                    put("description", "Absolute path to the audio file to transcribe (e.g. /sdcard/Download/telegram_inbox/12345/voice.ogg)")
                })
                put("language", buildJsonObject {
                    put("type", "string")
                    put("description", "BCP-47 language code hint for whisper (e.g. 'en', 'ar', 'zh'). Omit or pass 'auto' to let whisper auto-detect (default).")
                })
            },
            required = listOf("path")
        )
    },
    needsApproval = { true },
    execute = { input ->
        val params = input.jsonObject
        val rawPath = params["path"]?.jsonPrimitive?.contentOrNull
        val language = params["language"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() && it != "auto" }

        // --- 1. Path required ---
        if (rawPath.isNullOrBlank()) {
            return@Tool errEnv("missing_path", "path is required (absolute path to an audio file, or ~/...)")
        }
        val path = AgentWorkspace.expand(rawPath)

        // --- 2. Path safety ---
        PathSafetyGuard.check(path)?.let { v ->
            return@Tool errEnv(v.code, v.detail)
        }

        // --- 3. File existence + type checks ---
        val audioFile = File(path)
        if (!audioFile.exists()) {
            return@Tool errEnv("not_found", "File does not exist: $path")
        }
        if (audioFile.isDirectory) {
            return@Tool errEnv("is_directory", "Path is a directory, not an audio file: $path")
        }
        if (audioFile.length() == 0L) {
            return@Tool errEnv("empty_file", "Audio file is empty (0 bytes): $path")
        }

        // --- 4. Termux state check ---
        when (TermuxIntegration.state(context)) {
            TermuxIntegration.State.NOT_INSTALLED ->
                return@Tool errEnv(
                    "termux_not_installed",
                    "Embedded Termux bootstrap failed. transcribe_audio_file requires the embedded Termux runtime + whisper.cpp."
                )
            TermuxIntegration.State.NO_PERMISSION ->
                return@Tool errEnv(
                    "termux_permission_not_granted",
                    "Termux RUN_COMMAND permission is not granted. Enable the Termux toggle in Local tools first."
                )
            TermuxIntegration.State.READY -> Unit
        }

        // --- 5. Verify whisper-cli is installed ---
        // Check every candidate path explicitly first, then fall back to PATH lookup.
        // We use a single shell command that prints the first executable hit so we save
        // round-trips. Format: "FOUND:<path>" or "MISSING".
        val candidatesShell = WHISPER_CLI_CANDIDATES.joinToString(" ") { "'${it.replace("'", "'\\''")}'" }
        val discoverScript = """
            for c in $candidatesShell ; do
                if [ -x "${'$'}c" ] ; then echo "FOUND:${'$'}c" ; exit 0 ; fi
            done
            p=${'$'}(which whisper-cli 2>/dev/null) ; if [ -n "${'$'}p" ] && [ -x "${'$'}p" ] ; then echo "FOUND:${'$'}p" ; exit 0 ; fi
            p=${'$'}(which main 2>/dev/null) ; if [ -n "${'$'}p" ] && [ -x "${'$'}p" ] ; then echo "FOUND:${'$'}p" ; exit 0 ; fi
            echo MISSING
        """.trimIndent()

        val whichResult = runCommandCapture(
            ctx = context,
            executable = "$TERMUX_BIN_DIR/bash",
            arguments = arrayOf("-c", discoverScript),
            workingDir = TERMUX_HOME_DIR,
            timeoutMs = 10_000L,
        )
        val whisperBin = when (whichResult) {
            is CaptureResult.Success -> {
                val out = whichResult.stdout.trim()
                if (out.startsWith("FOUND:")) {
                    out.removePrefix("FOUND:").trim()
                } else {
                    return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                        put("error", "whisper_not_installed")
                        put("detail", "whisper.cpp's whisper-cli (or 'main') was not found in PATH or in any known build location. Checked: ${WHISPER_CLI_CANDIDATES.joinToString(", ")}")
                        put("recovery", "STOP. Do NOT call termux_run_command, search_web, or any apt/pkg command from this turn. Call `whisper_status()` first — it returns the structured `install_commands` you need plus the user-facing missing_steps list. Then ask the user 'May I install whisper.cpp? It will take ~5 minutes and download ~75 MB' and wait for explicit confirmation BEFORE running anything. Never silently install.")
                    }.toString()))
                }
            }
            is CaptureResult.Timeout ->
                return@Tool errEnv("termux_timeout", "Timed out checking for whisper-cli in the embedded Termux environment.")
            is CaptureResult.Denied ->
                return@Tool errEnv("termux_permission_denied", "The embedded Termux command could not be executed.")
            is CaptureResult.OtherError ->
                return@Tool errEnv("termux_error", whichResult.message)
        }

        // --- 6. Locate a whisper model via Termux shell ---
        // Use a shell probe so glob expansion and model preference stay within the same
        // environment that executes whisper-cli.
        val modelPath = findWhisperModelViaShell(context)
        if (modelPath == null) {
            val searchedPaths = WHISPER_MODEL_SEARCH_PATHS.joinToString(", ")
            return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                put("error", "whisper_model_missing")
                put("detail", "No whisper model (.bin) found in: $searchedPaths")
                put("recovery", "STOP. Call `whisper_status()` first to confirm what's missing — it returns the exact download command in `install_commands.download_tiny_model`. Then ask the user 'May I download the ~75 MB tiny model?' BEFORE running anything. Do not retry transcribe_audio_file with the same path; you'll just get this same error again.")
            }.toString()))
        }

        // --- 7. Pre-convert audio to 16 kHz mono WAV via ffmpeg, then run whisper-cli ---
        // whisper.cpp's whisper-cli officially only decodes 16 kHz mono WAV. Some builds
        // accept other formats via FFmpeg's libavformat at compile time, but Termux's
        // whisper.cpp build does NOT — it silently produces empty output for OGA/Opus
        // (Telegram voice notes), MP3, etc. The robust path is to ALWAYS pre-convert
        // via ffmpeg first. ffmpeg is in Termux's default repos and tiny vs. whisper.
        //
        // Stable filename means ffmpeg's `-y` overwrites the previous WAV, avoiding
        // accumulation across calls.
        val convertedWav = "$TERMUX_HOME_DIR/rikkahub_transcribe_input.wav"

        // Verify ffmpeg is installed before we try to use it.
        val ffmpegCheck = runCommandCapture(
            ctx = context,
            executable = "$TERMUX_BIN_DIR/bash",
            arguments = arrayOf("-c", "command -v ffmpeg >/dev/null && echo OK || echo MISSING"),
            workingDir = TERMUX_HOME_DIR,
            timeoutMs = 5_000L,
        )
        val ffmpegPresent = ffmpegCheck is CaptureResult.Success &&
            ffmpegCheck.stdout.trim() == "OK"
        if (!ffmpegPresent) {
            return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                put("error", "ffmpeg_missing")
                put("detail", "ffmpeg is required to convert audio (OGG/Opus from Telegram, MP3, M4A, etc.) into the 16 kHz mono WAV that whisper-cli expects. Without ffmpeg, transcription returns empty output silently.")
                put("recovery", "STOP. Tell the user 'ffmpeg is needed for audio conversion (~30 MB download). May I install it?' and wait for explicit confirmation. Then run: pkg install -y ffmpeg. Do NOT run apt or any install command before the user says yes.")
            }.toString()))
        }

        // Convert input → 16 kHz mono signed-16 WAV. -y overwrites if a stale file exists.
        val ffmpegCmd = listOf(
            "ffmpeg", "-y",
            "-i", path,
            "-ar", "16000",
            "-ac", "1",
            "-c:a", "pcm_s16le",
            convertedWav,
        ).joinToString(" ") { arg -> "'${arg.replace("'", "'\\''")}'" }

        val ffmpegResult = runCommandCapture(
            ctx = context,
            executable = "$TERMUX_BIN_DIR/bash",
            arguments = arrayOf("-c", ffmpegCmd),
            workingDir = TERMUX_HOME_DIR,
            timeoutMs = 60_000L, // ffmpeg conversion of multi-minute audio
        )
        if (ffmpegResult !is CaptureResult.Success || ffmpegResult.exitCode != 0) {
            val stderr = (ffmpegResult as? CaptureResult.Success)?.stderr?.take(500) ?: "(no stderr)"
            return@Tool errEnv(
                "ffmpeg_conversion_failed",
                "ffmpeg failed to convert $path to 16kHz mono WAV. stderr: $stderr"
            )
        }

        // Run whisper-cli with `-nt` (--no-timestamps) and let it print to stdout.
        // Capture stdout directly instead of creating a temporary transcript file.
        val whisperArgs = buildList {
            add("-m"); add(modelPath)
            add("-f"); add(convertedWav)
            add("--no-timestamps")
            if (language != null) {
                add("-l"); add(language)
            }
        }

        val whisperCmd = (listOf(whisperBin) + whisperArgs).joinToString(" ") { arg ->
            // Shell-quote each argument to handle spaces in paths
            "'${arg.replace("'", "'\\''")}'"
        }

        val startMs = System.currentTimeMillis()
        val transcribeResult = runCommandCapture(
            ctx = context,
            executable = "$TERMUX_BIN_DIR/bash",
            arguments = arrayOf("-c", whisperCmd),
            workingDir = TERMUX_HOME_DIR,
            timeoutMs = 5L * 60 * 1000, // 5 min for long audio
        )
        val transcribeTimeMs = System.currentTimeMillis() - startMs

        return@Tool when (transcribeResult) {
            is CaptureResult.Success -> {
                if (transcribeResult.exitCode != 0) {
                    val stderr = transcribeResult.stderr.take(1000)
                    val stdout = transcribeResult.stdout.take(500)
                    return@Tool errEnv(
                        "whisper_failed",
                        "whisper-cli exited with code ${transcribeResult.exitCode}. stderr: $stderr. stdout: $stdout"
                    )
                }

                // Pull the transcript directly from whisper-cli's stdout. With
                // --no-timestamps and no -otxt, whisper prints the plain transcript
                // text to stdout (the diagnostic "whisper_init_..." lines all go to
                // stderr). One transcript may span multiple lines for long audio;
                // collapse leading/trailing whitespace but preserve internal newlines.
                val transcript = transcribeResult.stdout.trim()
                if (transcript.isEmpty()) {
                    return@Tool errEnv(
                        "empty_transcript",
                        "whisper-cli succeeded (exit 0) but produced no output. " +
                            "Likely the audio is silent, the model couldn't decode it, " +
                            "or the language hint is wrong. stderr: ${transcribeResult.stderr.take(500)}"
                    )
                }

                // Parse detected language from stderr ("auto-detected language: en") if present
                val detectedLang = Regex("""auto-detected language[:\s]+([a-z]{2,8})""", RegexOption.IGNORE_CASE)
                    .find(transcribeResult.stderr + transcribeResult.stdout)
                    ?.groupValues?.getOrNull(1)
                    ?: language ?: "unknown"

                // Parse audio duration from stderr if whisper prints it ("whisper_full_with_state: ...")
                // whisper prints "whisper_full_with_state: processing <N> samples, <D.D> sec / ..."
                val durationSec = Regex("""(\d+(?:\.\d+)?)\s*sec\s*/""")
                    .find(transcribeResult.stderr + transcribeResult.stdout)
                    ?.groupValues?.getOrNull(1)?.toDoubleOrNull()

                listOf(UIMessagePart.Text(buildJsonObject {
                    put("success", true)
                    put("text", transcript)
                    put("language", detectedLang)
                    if (durationSec != null) put("audio_duration_sec", durationSec)
                    put("transcription_time_sec", transcribeTimeMs / 1000.0)
                    put("model", modelPath.substringAfterLast('/'))
                }.toString()))
            }

            is CaptureResult.Timeout ->
                errEnv("timeout", "whisper-cli did not complete within 5 minutes. The audio may be very long, or the model is loading for the first time.")

            is CaptureResult.Denied ->
                errEnv("termux_permission_denied", "The embedded Termux command could not execute the whisper-cli command.")

            is CaptureResult.OtherError ->
                errEnv("termux_error", transcribeResult.message)
        }
    }
)

/**
 * Locate the first whisper model (.bin) across [WHISPER_MODEL_SEARCH_PATHS] by running
 * a shell script inside Termux.
 *
 * A shell probe keeps glob expansion and path selection consistent with whisper-cli.
 *
 * Returns the absolute path string of the first suitable model, or null if none found
 * (or if Termux is unreachable).
 */
private suspend fun findWhisperModelViaShell(context: Context): String? {
    val pathsShell = WHISPER_MODEL_SEARCH_PATHS.joinToString(" ") { "'${it.replace("'", "'\\''")}'" }
    val script = """
        for d in $pathsShell ; do
            if [ -d "${'$'}d" ]; then
                preferred="${'$'}d/$PREFERRED_MODEL_NAME"
                if [ -f "${'$'}preferred" ]; then echo "${'$'}preferred"; exit 0; fi
                first=${'$'}(ls "${'$'}d"/*.bin 2>/dev/null | head -1)
                if [ -n "${'$'}first" ]; then echo "${'$'}first"; exit 0; fi
            fi
        done
        echo MISSING
    """.trimIndent()
    val r = runCommandCapture(
        ctx = context,
        executable = "$TERMUX_BIN_DIR/bash",
        arguments = arrayOf("-c", script),
        workingDir = TERMUX_HOME_DIR,
        timeoutMs = 5_000L,
    )
    return when (r) {
        is CaptureResult.Success -> {
            val out = r.stdout.trim()
            if (out == "MISSING" || out.isEmpty()) null else out
        }
        else -> null
    }
}

internal const val MISSING_STEP_ENABLE_TERMUX_TOGGLE = "enable_termux_toggle"
internal const val MISSING_STEP_ENABLE_PHONE_DAILY_PACK = "enable_phone_daily_pack"

internal data class WhisperTermuxAvailability(
    val termuxEnabled: Boolean,
    val missingStep: String?,
)

/**
 * Resolves whether Termux-backed transcription is enabled for the current invocation.
 *
 * Bot mode replaced per-assistant local toggles with capability packs; `whisper_status`
 * is mounted under [CapabilityPack.PHONE_DAILY], and a task may temporarily hold that pack
 * via a one-time authorization even when it is not globally enabled. Use the live tool
 * authorization predicate when available and otherwise fall back to the global pack set.
 * Legacy pre-migration sessions still read the assistant's local tools toggle.
 */
internal fun resolveWhisperTermuxAvailability(
    botModeMigrated: Boolean,
    localTools: Collection<LocalToolOption>,
    enabledCapabilityPacks: Set<CapabilityPack>,
    isToolAuthorized: ((String) -> Boolean)? = null,
): WhisperTermuxAvailability {
    if (botModeMigrated) {
        val enabled = isToolAuthorized?.invoke("whisper_status")
            ?: (CapabilityPack.PHONE_DAILY in enabledCapabilityPacks)
        return if (enabled) {
            WhisperTermuxAvailability(termuxEnabled = true, missingStep = null)
        } else {
            WhisperTermuxAvailability(
                termuxEnabled = false,
                missingStep = MISSING_STEP_ENABLE_PHONE_DAILY_PACK,
            )
        }
    }
    val enabled = LocalToolOption.Termux in localTools
    return if (enabled) {
        WhisperTermuxAvailability(termuxEnabled = true, missingStep = null)
    } else {
        WhisperTermuxAvailability(
            termuxEnabled = false,
            missingStep = MISSING_STEP_ENABLE_TERMUX_TOGGLE,
        )
    }
}

/**
 * Diagnostic pre-flight tool that tells the LLM exactly what's set up for whisper
 * transcription BEFORE it tries to transcribe anything. No approval needed — pure
 * read-only probe.
 *
 * The LLM should call this FIRST when the user sends an audio file or asks for
 * transcription.
 */
fun whisperStatusTool(
    context: Context,
    settingsStore: SettingsStore,
    invocationContext: ToolInvocationContext = ToolInvocationContext.EMPTY,
): Tool = Tool(
    name = "whisper_status",
    description = """
        Check whether whisper.cpp transcription is ready to use. Returns a structured
        report: whether Termux/Whisper is enabled for this session (assistant Termux
        toggle or PHONE_DAILY capability pack), whether the embedded Termux runtime is
        installed and reachable, whether whisper-cli is on disk, and whether a model
        (.bin) file is present. Also returns install commands for anything missing.
        Call this BEFORE calling transcribe_audio_file, especially when the user sends
        an audio or voice note. Takes no parameters.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(properties = buildJsonObject { })
    },
    needsApproval = { false },
    execute = { _ ->
        val missingSteps = mutableListOf<String>()

        // 1. Is Termux / Whisper enabled for this session's tool surface?
        val settings = settingsStore.settingsFlow.value
        val assistant = settings.getCurrentAssistant()
        val availability = resolveWhisperTermuxAvailability(
            botModeMigrated = settings.botModeMigrated,
            localTools = assistant.localTools,
            enabledCapabilityPacks = settings.enabledCapabilityPacks,
            isToolAuthorized = invocationContext.isToolAuthorized,
        )
        val termuxEnabledInAssistant = availability.termuxEnabled
        availability.missingStep?.let { missingSteps.add(it) }

        // 2. Is Termux app installed and permission granted?
        val termuxState = TermuxIntegration.state(context)
        val termuxAppInstalled = termuxState != TermuxIntegration.State.NOT_INSTALLED
        if (!termuxAppInstalled) missingSteps.add("install_termux")

        // 3. Probe whisper-cli via shell (only if Termux is reachable)
        var whisperCliInstalled = false
        var whisperCliPath: String? = null
        var modelPresent = false
        var modelPath: String? = null

        if (termuxState == TermuxIntegration.State.READY) {
            // Probe whisper-cli
            val candidatesShell = WHISPER_CLI_CANDIDATES.joinToString(" ") { "'${it.replace("'", "'\\''")}'" }
            val cliScript = """
                for c in $candidatesShell ; do
                    if [ -x "${'$'}c" ] ; then echo "FOUND:${'$'}c" ; exit 0 ; fi
                done
                p=${'$'}(which whisper-cli 2>/dev/null) ; if [ -n "${'$'}p" ] && [ -x "${'$'}p" ] ; then echo "FOUND:${'$'}p" ; exit 0 ; fi
                p=${'$'}(which main 2>/dev/null) ; if [ -n "${'$'}p" ] && [ -x "${'$'}p" ] ; then echo "FOUND:${'$'}p" ; exit 0 ; fi
                echo MISSING
            """.trimIndent()
            val cliResult = runCommandCapture(
                ctx = context,
                executable = "$TERMUX_BIN_DIR/bash",
                arguments = arrayOf("-c", cliScript),
                workingDir = TERMUX_HOME_DIR,
                timeoutMs = 8_000L,
            )
            if (cliResult is CaptureResult.Success) {
                val out = cliResult.stdout.trim()
                if (out.startsWith("FOUND:")) {
                    whisperCliInstalled = true
                    whisperCliPath = out.removePrefix("FOUND:").trim()
                }
            }
            if (!whisperCliInstalled) missingSteps.add("install_whisper")

            // Probe model
            val foundModel = findWhisperModelViaShell(context)
            if (foundModel != null) {
                modelPresent = true
                modelPath = foundModel
            } else {
                missingSteps.add("download_model")
            }
        } else {
            // Termux not reachable — add whisper + model steps too so the list is complete
            missingSteps.add("install_whisper")
            missingSteps.add("download_model")
        }

        listOf(UIMessagePart.Text(buildWhisperStatusEnvelope(
            termuxEnabledInAssistant = termuxEnabledInAssistant,
            termuxAppInstalled = termuxAppInstalled,
            whisperCliInstalled = whisperCliInstalled,
            whisperCliPath = whisperCliPath,
            modelPresent = modelPresent,
            modelPath = modelPath,
            missingSteps = missingSteps,
        )))
    }
)

internal fun buildWhisperStatusEnvelope(
    termuxEnabledInAssistant: Boolean,
    termuxAppInstalled: Boolean,
    whisperCliInstalled: Boolean,
    whisperCliPath: String?,
    modelPresent: Boolean,
    modelPath: String?,
    missingSteps: List<String>,
): String {
    val readyToTranscribe = termuxEnabledInAssistant && termuxAppInstalled &&
        whisperCliInstalled && modelPresent
    return buildJsonObject {
        put("termux_enabled_in_assistant", termuxEnabledInAssistant)
        put("termux_app_installed", termuxAppInstalled)
        put("whisper_cli_installed", whisperCliInstalled)
        if (whisperCliPath != null) put("whisper_cli_path", whisperCliPath) else put("whisper_cli_path", kotlinx.serialization.json.JsonNull)
        put("model_present", modelPresent)
        if (modelPath != null) put("model_path", modelPath) else put("model_path", kotlinx.serialization.json.JsonNull)
        put("ready_to_transcribe", readyToTranscribe)
        put("missing_steps", buildJsonArray { missingSteps.forEach { add(it) } })
        put("install_commands", buildJsonObject {
            put("build_whisper_from_source", "cd ~ && pkg install -y git cmake clang make && git clone https://github.com/ggerganov/whisper.cpp && cd whisper.cpp && cmake -B build && cmake --build build -j --config Release")
            put("download_tiny_model", "mkdir -p ~/.cache/whisper-models && cd ~/.cache/whisper-models && wget https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-tiny.bin")
        })
    }.toString()
}

private fun errEnv(code: String, detail: String): List<UIMessagePart> =
    listOf(UIMessagePart.Text(buildJsonObject {
        put("error", code)
        put("detail", detail)
    }.toString()))

// Embedded Termux paths — resolved lazily via EmbeddedRunnerHolder so they reflect
// the actual app filesDir. These replace the old external-Termux hardcoded paths.
private val TERMUX_BIN_DIR: String
    get() = EmbeddedRunnerHolder.get()?.env?.prefix?.resolve("bin")?.absolutePath
        ?: "/data/data/${BuildConfig.APPLICATION_ID}/files/termux/usr/bin"

private val TERMUX_HOME_DIR: String
    get() = EmbeddedRunnerHolder.get()?.env?.homeDir?.absolutePath
        ?: "/data/data/${BuildConfig.APPLICATION_ID}/files/termux/home"
