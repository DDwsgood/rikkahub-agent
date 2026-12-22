package me.rerere.rikkahub.skills

import me.rerere.rikkahub.data.ai.mcp.control.McpUrlGuard
import me.rerere.rikkahub.data.ai.net.withEgressGuard
import me.rerere.rikkahub.data.files.SkillFrontmatterParser
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.data.files.SkillMetadata
import me.rerere.rikkahub.data.files.SkillMetadataError
import me.rerere.rikkahub.data.files.SkillMetadataValidation
import me.rerere.rikkahub.data.files.validateSkillMetadataContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.contentOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * Phase 16 — narrow interface seam over SkillManager so JVM tests can supply a
 * tmp-dir-backed fake without needing an Android Context.
 */
interface SkillSaver {
    fun saveSkill(name: String, content: String): SkillMetadata?
}

/**
 * Phase 16 — install a skill from a URL.
 *
 * Accepts three input shapes:
 *  - **Native** — RikkaHub-format markdown with YAML frontmatter (`name:`, `description:`,
 *    optional `allowed-tools:`). Stored as-is.
 *  - **openclaw** — markdown skill with `## When to use` / `## Steps` / `## Tools used`
 *    sections. We synthesise a frontmatter block (`name:` from the first H1, `description:`
 *    from the paragraph beneath the first heading) and run the body through the
 *    tool-name transcoder.
 *  - **Hermes** — JSON-shaped skill packs from the Hermes ecosystem. Detected by a leading
 *    `{"hermes_skill":` or `{"name": "...", "schema_version":` envelope. Body is
 *    transformed: title → name, prompt + steps → markdown body, tool aliases mapped.
 *
 * URL guard: only http(s); loopback, private/link-local/CGNAT/ULA literals, and ambiguous
 * numeric forms are rejected statically via [McpUrlGuard], and the guarded OkHttp client
 * re-validates DNS/private literals on every redirect hop via [withEgressGuard]. Response
 * reads are bounded to [MAX_BODY_BYTES] and cooperatively cancellable (Call.cancel on
 * coroutine cancellation; 30s callTimeout on the client).
 *
 * Source URL is persisted as `source-url:` in the saved skill's frontmatter so the user
 * can audit where each skill came from in Settings.
 */
class SkillUrlImporter(
    private val skillManager: SkillSaver,
    httpClient: OkHttpClient = defaultClient(),
) {

    /** Guarded client: every hop re-checks DNS/literal-IP targets and enforces callTimeout. */
    private val client: OkHttpClient =
        httpClient.withEgressGuard(allowPrivate = false, allowLoopback = false)

    /** Convenience constructor for production wiring — bridges the SkillManager. */
    constructor(skillManager: SkillManager) : this(skillManager.asSaver())

    sealed class Result {
        data class Ok(val metadata: SkillMetadata, val format: SkillFormat) : Result()
        data class Err(val code: String, val detail: String) : Result()
    }

    enum class SkillFormat { NATIVE, OPENCLAW, HERMES }

    suspend fun importFromUrl(url: String, overrideName: String? = null): Result {
        val targetUrl = url.trim()
        val urlCheck = checkUrl(targetUrl)
        if (urlCheck != null) return Result.Err(urlCheck.first, urlCheck.second)

        return try {
            when (val fetched = fetch(targetUrl)) {
                is FetchResult.Body ->
                    importFromText(fetched.text, sourceLabel = targetUrl, overrideName = overrideName)
                is FetchResult.HttpError ->
                    Result.Err("fetch_failed", "HTTP ${fetched.code}")
                FetchResult.TooLarge -> Result.Err(
                    "body_too_large",
                    "skill body exceeds ${MAX_BODY_BYTES / 1024}KB cap",
                )
                is FetchResult.Error -> {
                    val failure = fetched.failure
                    val detail = failure.message ?: "network error"
                    val code = when {
                        detail.contains("blocked_private_address") -> "blocked_private_address"
                        failure is InterruptedIOException -> "timeout"
                        else -> "fetch_failed"
                    }
                    Result.Err(code, detail)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Result.Err("fetch_failed", t.message ?: "network error")
        }
    }

    /**
     * Install a skill from raw text the LLM already has in hand. Same format-detect +
     * transcode + persist pipeline as [importFromUrl] but skips the HTTP fetch entirely.
     *
     * **This is what makes private / authenticated skill sources work.** When the user has
     * a server hosting their skills behind auth (HTTP basic, bearer tokens, session cookies,
     * SSH-only access, or any custom scheme), they can compose existing tools to fetch the
     * content first and pass the body to this method:
     *
     *  - `ssh_exec_saved("myserver", "cat ~/skills/morning.md")` → pipe stdout into here
     *  - `termux_run_command("curl -H 'Authorization: Bearer ...' https://api/me/skill")`
     *  - any MCP tool returning a markdown body
     *  - the user pastes the content directly via clipboard / chat
     *
     * [sourceLabel] is whatever identifying string the LLM has — a URL it pretty-printed,
     * an SSH host label, "clipboard", etc. It's persisted as `source-url:` in the saved
     * skill's frontmatter for audit. Pass null and the importer uses "imported".
     */
    fun importFromText(rawBody: String, sourceLabel: String? = null, overrideName: String? = null): Result {
        val raw = rawBody
        if (raw.isBlank()) return Result.Err("empty_body", "skill body is empty")
        // Reject HTML pages early. clawhub.ai and similar landing pages return a full
        // HTML document instead of the raw SKILL.md, and our openclaw fallback parser
        // happily extracted the first non-blank line of <!doctype html>… as the skill
        // name — silently registering a broken skill the LLM then couldn't use_skill on.
        // A real skill body never starts with HTML, so sniff the first non-blank line.
        val sniff = raw.trimStart().take(256).lowercase()
        if (sniff.startsWith("<!doctype") || sniff.startsWith("<html") ||
            sniff.startsWith("<head") || sniff.startsWith("<body") ||
            sniff.startsWith("<?xml")) {
            return Result.Err(
                "html_response",
                "URL returned HTML, not a skill file. Use the raw SKILL.md URL (e.g. raw.githubusercontent.com path), not the web page URL."
            )
        }
        val rawBytes = raw.toByteArray(Charsets.UTF_8)
        if (rawBytes.size > MAX_BODY_BYTES) return Result.Err("body_too_large",
            "skill body exceeds ${MAX_BODY_BYTES / 1024}KB cap (got ${rawBytes.size / 1024}KB)")

        val sourceForFrontmatter = sourceLabel?.takeIf { it.isNotBlank() } ?: "imported"
        val format = detectFormat(raw)
        val nativeMd: String = when (format) {
            SkillFormat.NATIVE -> raw
            SkillFormat.OPENCLAW -> transcodeFromOpenclaw(raw, sourceUrl = sourceForFrontmatter, override = overrideName)
                ?: return Result.Err("transcode_failed", "could not parse openclaw skill body")
            SkillFormat.HERMES -> transcodeFromHermes(raw, sourceUrl = sourceForFrontmatter, override = overrideName)
                ?: return Result.Err("transcode_failed", "could not parse Hermes skill JSON")
        }

        // Pull name / description out of the (now-canonical) frontmatter for the saved-skill record.
        val frontmatter = SkillFrontmatterParser.parse(nativeMd)
        val name = (overrideName?.takeIf { it.isNotBlank() } ?: frontmatter["name"])?.trim()
            ?: return Result.Err("missing_name", "imported skill has no 'name'")
        if (!isValidSkillName(name)) {
            return Result.Err("invalid_name",
                "skill name must be 1..40 chars, [a-z0-9-_] (got '$name')")
        }
        val withSourceUrl = ensureSourceUrl(nativeMd, sourceForFrontmatter)
        // If the user overrode the name, rewrite the frontmatter's `name:` line too — otherwise
        // the saved skill's parsed metadata (which is what the LLM and Settings page see) keeps
        // the source-declared name and the override only changes the directory.
        val finalBody = if (overrideName != null && overrideName.isNotBlank())
            rewriteFrontmatterName(withSourceUrl, name) else withSourceUrl
        val validation = validateSkillMetadataContent(finalBody, File(name))
        if (validation is SkillMetadataValidation.Invalid) {
            return when (validation.error) {
                SkillMetadataError.MISSING_NAME ->
                    Result.Err("missing_name", "imported skill has no 'name'")
                SkillMetadataError.INVALID_NAME ->
                    Result.Err("invalid_name", "skill name must be 1..40 chars, [a-z0-9-_] (got '$name')")
                SkillMetadataError.MISSING_DESCRIPTION ->
                    Result.Err("missing_description", "imported skill has no 'description'")
            }
        }

        val metadata = skillManager.saveSkill(name, finalBody)
            ?: return Result.Err("save_failed", "could not write skill files")
        return Result.Ok(metadata, format)
    }

    /** Replace the `name: <whatever>` line inside the YAML frontmatter, preserving the rest. */
    private fun rewriteFrontmatterName(body: String, newName: String): String {
        if (!body.startsWith("---")) return body
        // Accept both CRLF (\r\n---) and LF (\n---) end-fence so Windows-exported
        // skill files are handled correctly.
        val end = body.indexOf("\r\n---", startIndex = 3).takeIf { it >= 0 }
            ?: body.indexOf("\n---", startIndex = 3).takeIf { it >= 0 }
            ?: return body
        val frontmatter = body.substring(0, end)
        val rest = body.substring(end)
        val rewritten = frontmatter.lines().joinToString("\n") { line ->
            if (line.trimEnd('\r').startsWith("name:")) "name: ${yamlQuote(newName)}" else line
        }
        return rewritten + rest
    }

    private sealed interface FetchResult {
        data class Body(val text: String) : FetchResult
        data class HttpError(val code: Int) : FetchResult
        data object TooLarge : FetchResult
        data class Error(val failure: Throwable) : FetchResult
    }

    private suspend fun fetch(url: String): FetchResult {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "rikkahub-agent/skill-importer")
            .header("Accept", "text/markdown, text/plain, application/json, */*")
            .build()
        val call = client.newCall(req)
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { runCatching { call.cancel() } }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resume(FetchResult.Error(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = try {
                        response.use { resp ->
                            if (!resp.isSuccessful) {
                                FetchResult.HttpError(resp.code)
                            } else {
                                val source = resp.body.source()
                                if (source.request(MAX_BODY_BYTES + 1L)) {
                                    FetchResult.TooLarge
                                } else {
                                    FetchResult.Body(source.readByteArray().toString(Charsets.UTF_8))
                                }
                            }
                        }
                    } catch (t: Throwable) {
                        FetchResult.Error(t)
                    }
                    if (cont.isActive) cont.resume(result)
                }
            })
        }
    }

    private fun detectFormat(raw: String): SkillFormat {
        val trimmed = raw.trimStart()
        // Hermes — JSON envelope.
        if (trimmed.startsWith("{")) {
            return SkillFormat.HERMES
        }
        // Native — markdown with YAML frontmatter that declares `name:`.
        if (trimmed.startsWith("---")) {
            val frontmatter = SkillFrontmatterParser.parse(trimmed)
            if (frontmatter["name"]?.isNotBlank() == true) return SkillFormat.NATIVE
        }
        // openclaw — only when the body actually carries an openclaw section marker. We used
        // to default *all* unrecognized markdown to OPENCLAW, which ran the tool-name
        // transcoder over it and silently mutated native skills that simply lacked
        // frontmatter. Require a positive signal before transcoding.
        if (OpenclawMarker.containsMatchIn(trimmed)) return SkillFormat.OPENCLAW
        // Unclassifiable markdown — store verbatim as NATIVE. If it has no parseable
        // `name:` the import surfaces an honest `missing_name` error instead of inventing
        // one from prose and rewriting the body.
        return SkillFormat.NATIVE
    }

    // openclaw section markers: the `## When to use` / `## Steps` / `## Tools used` headings
    // that distinguish an openclaw skill from arbitrary markdown.
    private val OpenclawMarker =
        Regex("""(?im)^#{1,6}\s+(when to use|steps|tools used)\b""")

    private fun transcodeFromOpenclaw(raw: String, sourceUrl: String, override: String?): String? {
        // Pull the first H1 as name (if missing, fall back to first non-blank line).
        val h1Match = Regex("""^#\s+(.+)$""", RegexOption.MULTILINE).find(raw)
        val derivedName = override?.takeIf { it.isNotBlank() }
            ?: h1Match?.groupValues?.get(1)?.trim()
            ?: raw.lineSequence().firstOrNull { it.isNotBlank() }?.trim()
            ?: return null

        // Description = first paragraph after H1, capped at 240 chars.
        val descCandidate = h1Match?.range?.let { range ->
            val tail = raw.substring(range.last + 1).trimStart('\r', '\n')
            tail.lineSequence()
                .takeWhile { it.isNotBlank() }
                .joinToString(" ")
                .trim()
                .take(240)
        } ?: "Imported from openclaw."

        val sanitisedName = slugify(derivedName)
        val transcodedBody = ToolNameTranscoder.transcode(raw)
        val frontmatterBlock = buildString {
            appendLine("---")
            appendLine("name: ${yamlQuote(sanitisedName)}")
            appendLine("description: ${yamlQuote(descCandidate.replace("\n", " "))}")
            appendLine("source-format: openclaw")
            appendLine("source-url: ${yamlQuote(sourceUrl)}")
            appendLine("---")
        }
        return frontmatterBlock + "\n" + transcodedBody
    }

    private fun transcodeFromHermes(raw: String, sourceUrl: String, override: String?): String? {
        val obj = runCatching {
            kotlinx.serialization.json.Json.parseToJsonElement(raw)
                as? kotlinx.serialization.json.JsonObject
        }.getOrNull() ?: return null
        // Hermes envelope can be top-level or wrapped in {"hermes_skill": {...}}.
        val skill = (obj["hermes_skill"] as? kotlinx.serialization.json.JsonObject) ?: obj
        fun str(key: String) =
            skill[key]?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull }
        val name = override?.takeIf { it.isNotBlank() } ?: str("name") ?: str("title") ?: return null
        val description = str("description") ?: str("summary") ?: "Imported from Hermes."
        val prompt = str("prompt") ?: str("system_prompt") ?: ""
        val steps = (skill["steps"] as? kotlinx.serialization.json.JsonArray)
            ?.mapNotNull { it as? kotlinx.serialization.json.JsonPrimitive }
            ?.mapNotNull { it.contentOrNull }
            .orEmpty()

        val sanitisedName = slugify(name)
        val body = buildString {
            appendLine("---")
            appendLine("name: ${yamlQuote(sanitisedName)}")
            appendLine("description: ${yamlQuote(description.replace("\n", " "))}")
            appendLine("source-format: hermes")
            appendLine("source-url: ${yamlQuote(sourceUrl)}")
            appendLine("---")
            appendLine()
            appendLine("# $name")
            appendLine()
            if (prompt.isNotBlank()) {
                appendLine("## Operating prompt")
                appendLine()
                appendLine(prompt)
                appendLine()
            }
            if (steps.isNotEmpty()) {
                appendLine("## Steps")
                appendLine()
                for ((i, s) in steps.withIndex()) {
                    appendLine("${i + 1}. $s")
                }
                appendLine()
            }
            appendLine("## Source")
            appendLine()
            appendLine("Imported from Hermes skill at $sourceUrl. Tool names were not transcoded — Hermes references its own tool surface, which doesn't always map 1:1 to RikkaHub's. Edit any tool references manually if the skill misbehaves.")
        }
        return ToolNameTranscoder.transcode(body)
    }

    private fun ensureSourceUrl(nativeMd: String, sourceUrl: String): String {
        val frontmatter = SkillFrontmatterParser.parse(nativeMd)
        if (frontmatter["source-url"]?.isNotBlank() == true) return nativeMd
        // Splice into the existing frontmatter block. The parser ensures it starts with `---`.
        if (!nativeMd.startsWith("---")) return nativeMd  // shouldn't happen — early-return
        // Accept both CRLF (\r\n---) and LF (\n---) end-fence so Windows-exported
        // skill files are handled correctly.
        val end = nativeMd.indexOf("\r\n---", startIndex = 3).takeIf { it >= 0 }
            ?: nativeMd.indexOf("\n---", startIndex = 3).takeIf { it >= 0 }
            ?: return nativeMd
        return nativeMd.substring(0, end) + "\nsource-url: ${yamlQuote(sourceUrl)}" + nativeMd.substring(end)
    }

    /**
     * Render [value] as a YAML-safe double-quoted scalar for splicing into a synthesised or
     * rewritten frontmatter line. Synthesised values are web- or user-sourced text that can
     * contain colons, quotes, backslashes, or embedded newlines — any of which breaks a
     * strict YAML parse if written as an unquoted plain scalar (a colon-space inside an
     * unquoted value is a YAML syntax error). Always quote rather than trying to detect when
     * quoting is needed.
     */
    private fun yamlQuote(value: String): String =
        "\"" + value
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\r", "") + "\""

    /** Public for testability. */
    fun checkUrl(url: String): Pair<String, String>? {
        if (url.isBlank()) return "invalid_url" to "URL is empty"
        val uri = runCatching { URI(url) }.getOrNull() ?: return "invalid_url" to "URL did not parse"
        val scheme = uri.scheme?.lowercase() ?: return "invalid_url" to "missing scheme"
        if (scheme != "http" && scheme != "https") {
            return "unsupported_url_scheme" to "only http(s) URLs are accepted, got '$scheme'"
        }
        val host = uri.host?.takeIf { it.isNotBlank() } ?: extractRawHost(url)
        if (host.isNullOrBlank()) return "invalid_url" to "missing host"
        // Canonical/ambiguous numeric literals are checked before anything resolves the host:
        // Java's URI parser returns a null host for short forms like `127.1`, so use the raw
        // authority host extracted above.
        if (McpUrlGuard.isAmbiguousHostLiteral(host.removeSurrounding("[", "]").trimEnd('.'))) {
            return "ambiguous_host" to "Ambiguous IP literal ($host) is not accepted"
        }
        if (isLoopback(host)) {
            return "loopback_host_rejected" to "loopback / non-routable hosts are not allowed for skill imports"
        }
        // Run the shared guard in interactive mode so private/metadata addresses keep their
        // `blocked_private_address` code.
        return when (val guard = McpUrlGuard.check(url, headless = false)) {
            McpUrlGuard.Result.Ok -> null
            is McpUrlGuard.Result.Reject -> guard.error to guard.detail
        }
    }

    /** Extract the raw authority host, preserving non-canonical numeric forms URI.host drops. */
    private fun extractRawHost(url: String): String? {
        val schemeEnd = url.indexOf("://").takeIf { it >= 0 } ?: return null
        val authority = url.substring(schemeEnd + 3)
            .substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
            .substringAfterLast('@')
        if (authority.isBlank()) return null
        if (authority.startsWith('[')) {
            val end = authority.indexOf(']')
            return if (end > 1) authority.substring(0, end + 1) else null
        }
        return authority.substringBefore(':').takeIf { it.isNotBlank() }
    }

    /** Public for testability. */
    fun isLoopback(host: String): Boolean {
        val h = host.lowercase().trimEnd('.')
        if (h == "localhost" || h.endsWith(".localhost")) return true
        if (h.startsWith("[") && h.endsWith("]")) {
            return isLoopback(h.removePrefix("[").removeSuffix("]"))
        }
        // IPv4 / IPv6 literal — use InetAddress for the authoritative check.
        return runCatching {
            val a = InetAddress.getByName(h)
            a.isLoopbackAddress || a.isAnyLocalAddress
        }.getOrDefault(false)
    }

    private fun isValidSkillName(name: String): Boolean =
        name.length in 1..40 && name.matches(Regex("""^[a-z0-9_-]+$"""))

    /** Lowercase, alphanumerics + hyphens only, hyphenated where source had spaces. */
    private fun slugify(input: String): String {
        val cleaned = input.trim().lowercase()
            .replace(Regex("""[^a-z0-9]+"""), "-")
            .trim('-')
        return if (cleaned.isBlank()) "imported-skill" else cleaned.take(40)
    }

    companion object {
        const val MAX_BODY_BYTES = 256 * 1024  // 256 KB

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
            .withEgressGuard(allowPrivate = false, allowLoopback = false)
            .also { me.rerere.rikkahub.utils.NetworkChangeMonitor.register(it) }
    }
}

/** Adapter from the existing SkillManager to the narrow [SkillSaver] interface. */
fun SkillManager.asSaver(): SkillSaver = object : SkillSaver {
    override fun saveSkill(name: String, content: String): SkillMetadata? =
        this@asSaver.saveSkill(name, content)
}

/**
 * Phase 16 — best-effort tool-name remapper.
 *
 * openclaw uses some tool names that have RikkaHub equivalents but different spellings;
 * Hermes uses an entirely different set. We map those source names to the RikkaHub
 * equivalent — but ONLY where the name appears as a code token, never in free prose.
 *
 * Why: the source names are ordinary English words (Read, Write, Edit, Task, Bash, Grep,
 * screenshot, …). A global word-bounded replace over the whole body corrupted natural
 * language — "Then Read the config" became "Then read_file the config". Skill bodies that
 * genuinely reference a tool do so as a code token: inside a fenced block (```…```), an
 * inline code span (`…`), or an explicit tool-list / allowed-tools line. We rewrite only
 * those regions and leave prose untouched.
 *
 * The mapping keys are case-sensitive and the match inside a code region is still
 * word-bounded, so `bash`-the-word in a sentence is never rewritten even if it slipped into
 * a code span by mistake — only the exact documented tool names map.
 *
 * This is "best effort" — the user is expected to edit the skill markdown post-import if
 * the transcoder missed something.
 */
object ToolNameTranscoder {
    private val Mappings: List<Pair<String, String>> = listOf(
        // openclaw → RikkaHub. Keys are case-sensitive; the lowercase common-English
        // duplicates (bash/shell/ssh/notify/send_message-in-prose) were dropped because
        // they collide with ordinary words.
        "Bash" to "termux_run_command",
        "Read" to "sdcard_read_file",
        "Write" to "write_text_file",
        "Edit" to "write_text_file",
        "Glob" to "sdcard_find_files",
        "Grep" to "sdcard_find_files",
        "ListDir" to "sdcard_list_files",
        "list_dir" to "sdcard_list_files",
        "Task" to "subagent_dispatch",
        "TodoWrite" to "telegram_send_message",
        "WebFetch" to "ssh_exec",          // closest analogue if user has an SSH proxy
        "Notify" to "post_notification",
        // Hermes-style → RikkaHub. These are snake_case identifiers that don't occur as
        // English words, so they're safe within code regions.
        "send_message" to "telegram_send_message",
        "open_app" to "launch_app",
        "vibrate_phone" to "vibrate",
    )

    // Fenced code block (```…```) or inline code span (`…`). Fenced is matched first (and
    // greedily across newlines) so a multi-line block isn't shredded into stray backticks.
    private val CodeRegion = Regex("""```[\s\S]*?```|`[^`\n]+`""")

    /**
     * Rewrite tool names ONLY inside code regions of [body]; prose between regions is
     * returned verbatim. Each matched region has its inner tokens mapped, word-bounded.
     */
    fun transcode(body: String): String =
        CodeRegion.replace(body) { match -> mapTokens(match.value) }

    private fun mapTokens(region: String): String {
        var out = region
        for ((from, to) in Mappings) {
            out = out.replace(Regex("""\b${Regex.escape(from)}\b"""), to)
        }
        return out
    }
}

