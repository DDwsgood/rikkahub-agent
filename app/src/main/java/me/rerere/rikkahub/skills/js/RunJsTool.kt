package me.rerere.rikkahub.skills.js

import android.content.Context
import androidx.core.net.toUri
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.files.SkillManager

/**
 * Phase 18 — `run_js` tool. The LLM uses this to invoke a JS skill that lives in the
 * user's installed-skills directory. Matches the contract Google AI Edge Gallery's skills
 * use, so any skill written for Gallery (with `window['ai_edge_gallery_get_result']`)
 * works here verbatim.
 *
 * Tool args:
 *   - skill_name: required, the skill's frontmatter name
 *   - script: optional, defaults to `index.html` (the convention)
 *   - data: optional, JSON string passed as the first arg to the JS function
 *   - secret_key: optional, name of a stored secret to pass as the second JS arg (skill API keys)
 *
 * Approval: ALWAYS_ASK — JS skill code can issue arbitrary network requests on behalf of
 * the user. The user reviews each invocation. Eligible for "Always allow" once trusted.
 *
 * Returns either a single text part with the JS skill's `result` field, an image part if
 * the skill returned base64 image data, or both. Webview returns are rendered as a Text
 * part with [WEBVIEW_METADATA_KEY] metadata so the chat renderer can show an embed.
 */
fun runJsTool(
    context: Context,
    skillManager: SkillManager,
    runner: JsSkillRunner,
    secretsStore: SkillSecretsStore,
): Tool = Tool(
    name = "run_js",
    description = """
        Run a JavaScript skill installed in the user's skills directory. The skill's
        index.html (or the named script) defines a global async function
        `ai_edge_gallery_get_result(data, secret)` that returns a JSON object. Use this
        for skills that need to compute something with rich logic (calculate-hash,
        query-wikipedia), render rich UI (interactive-map, qr-code), or use a third-party
        API (with secret_key).
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("skill_name", buildJsonObject {
                    put("type", "string")
                    put("description", "The name of the installed JS skill (matches the skill's frontmatter `name`).")
                })
                put("script", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional script file path within the skill directory. Defaults to `index.html` if omitted. Only paths the SKILL.md explicitly references should be passed.")
                })
                put("data", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional JSON string passed as the first argument to the JS skill's `ai_edge_gallery_get_result` function. Cap 64KB.")
                })
                put("secret_key", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional name of a stored secret to pass as the JS function's second argument. Use for skills that need an API key. The user manages secrets via Settings.")
                })
            },
            required = listOf("skill_name"),
        )
    },
    needsApproval = { true },
    execute = { args ->
        val params = args.jsonObject
        val skillName = params["skill_name"]?.jsonPrimitive?.contentOrNull
            ?: return@Tool err("missing_skill_name", "skill_name is required")
        val scriptName = params["script"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: "index.html"
        val data = params["data"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (data.length > JsSkillRunner.MAX_DATA_LENGTH) {
            return@Tool err("data_too_large", "data exceeds 64KB cap")
        }
        val secretKey = params["secret_key"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val secret = secretKey?.let { secretsStore.get(skillName, it) }.orEmpty()

        val skillDir = skillManager.getSkillDir(skillName)
            ?: return@Tool err("skill_not_found", "no installed skill named '$skillName'")
        val scriptFile = skillManager.resolveSkillFile(skillName, scriptName)
            ?: return@Tool err("invalid_script_path", "script path '$scriptName' is outside the skill directory")
        if (!scriptFile.exists()) {
            return@Tool err("script_not_found", "no file at '${scriptName}' inside skill '$skillName'")
        }

        val outcome = runner.runScript(scriptFile = scriptFile, skillRootDir = skillDir, data = data, secret = secret)
        when (outcome) {
            is JsSkillRunner.Result.Err -> err(outcome.code, outcome.detail)
            is JsSkillRunner.Result.Ok -> {
                val parsed = outcome.parsed
                if (parsed.error != null) {
                    return@Tool err("js_error", parsed.error)
                }
                val parts = mutableListOf<UIMessagePart>()
                // Image first — chat surface renders these prominently.
                parsed.imageBase64?.let { b64 ->
                    decodeBase64ImageToCacheFile(context, b64)?.let { f ->
                        parts.add(UIMessagePart.Image(url = f.toUri().toString()))
                    }
                }
                // Webview as a Text part with metadata; chat renderer (Phase 18B) detects
                // and shows an embed. Relative URLs and in-skill file:// URLs from the JS
                // skill are confined to the skill directory and rewritten to its virtual
                // https asset origin so the viewer can load them without file:// access.
                // Absolute http(s)/data URIs pass through unchanged.
                parsed.webviewUrl?.let { url ->
                    val resolvedUrl = resolveSkillWebviewUrl(url, scriptFile, skillDir)
                    if (resolvedUrl != null) {
                        parts.add(UIMessagePart.Text(
                            text = parsed.text ?: "Open in a viewer",
                            metadata = buildJsonObject {
                                put("rikkahub.webview", buildJsonObject {
                                    put("url", resolvedUrl)
                                    put("iframe", parsed.webviewIframe)
                                    put("aspect_ratio", parsed.webviewAspectRatio.toDouble())
                                    put("source", "js_skill:$skillName")
                                })
                            }
                        ))
                    } else {
                        val fallback = parsed.text
                        if (!fallback.isNullOrBlank()) {
                            parts.add(UIMessagePart.Text(fallback))
                        }
                    }
                } ?: parsed.text?.takeIf { it.isNotBlank() }?.let { t ->
                    parts.add(UIMessagePart.Text(t))
                }
                if (parts.isEmpty()) {
                    parts.add(UIMessagePart.Text("(skill returned no result)"))
                }
                parts
            }
        }
    },
)

private fun err(code: String, detail: String): List<UIMessagePart> =
    listOf(UIMessagePart.Text(buildJsonObject {
        put("ok", false)
        put("error", code)
        put("detail", detail)
    }.toString()))

internal const val SKILL_WEBVIEW_ASSET_PATH = "/skill/"
private const val SKILL_WEBVIEW_ASSET_DOMAIN = "appassets.androidplatform.net"

data class SkillWebviewAssetTarget(
    val originHost: String,
    val skillRoot: java.io.File,
)

/**
 * Resolve a webview URL emitted by a JS skill.
 *
 * Remote `http(s)` and self-contained `data:` URLs pass through. Local files are NEVER
 * emitted as `file://` URLs: relative paths (resolved against the script file's parent)
 * and absolute `file://` URLs are canonicalized, required to stay inside [skillDir], and
 * rewritten to the skill's per-skill virtual https origin (`<host>/skill/<path>`) that
 * BrowserActivity serves through WebViewAssetLoader. Any path escaping [skillDir] or any
 * other absolute URI scheme returns null.
 */
internal fun resolveSkillWebviewUrl(
    url: String,
    scriptFile: java.io.File,
    skillDir: java.io.File,
): String? {
    val raw = url.trim()
    if (raw.isEmpty()) return null
    if (raw.startsWith("http://", ignoreCase = true)
        || raw.startsWith("https://", ignoreCase = true)
        || raw.startsWith("data:", ignoreCase = true)
    ) return raw
    if (raw.regionMatches(0, "file:", 0, 5, ignoreCase = true)) {
        return resolveAbsoluteSkillFileUrl(raw, skillDir)
    }

    val (pathPart, suffix) = splitUrlSuffix(raw)
    val colonIdx = pathPart.indexOf(':')
    val slashIdx = pathPart.indexOf('/')
    if (colonIdx > 0 && (slashIdx < 0 || colonIdx < slashIdx)) {
        // Reject unknown absolute schemes (javascript:, content:, intent:, ...).
        return null
    }
    if (pathPart.isEmpty() || pathPart.startsWith("/") || pathPart.contains('\u0000')) return null
    val parent = scriptFile.parentFile ?: skillDir
    val target = java.io.File(parent, pathPart)
    return skillWebviewAssetUrl(skillDir, target, suffix)
}

private fun splitUrlSuffix(raw: String): Pair<String, String> {
    val question = raw.indexOf('?').takeIf { it >= 0 }
    val hash = raw.indexOf('#').takeIf { it >= 0 }
    val cut = listOfNotNull(question, hash).minOrNull() ?: return raw to ""
    return raw.substring(0, cut) to raw.substring(cut)
}

private fun resolveAbsoluteSkillFileUrl(raw: String, skillDir: java.io.File): String? {
    val (basePart, suffix) = splitUrlSuffix(raw)
    val uri = runCatching { java.net.URI(basePart) }.getOrNull() ?: return null
    if (!uri.isAbsolute || uri.scheme?.equals("file", ignoreCase = true) != true) return null
    if (!uri.authority.isNullOrEmpty()) return null
    val file = runCatching { java.io.File(uri) }.getOrNull() ?: return null
    return skillWebviewAssetUrl(skillDir, file, suffix)
}

internal fun skillWebviewAssetUrl(
    skillDir: java.io.File,
    targetFile: java.io.File,
    suffix: String = "",
): String? {
    val skillCanonical = runCatching { skillDir.canonicalFile }.getOrNull() ?: return null
    val targetCanonical = runCatching { targetFile.canonicalFile }.getOrNull() ?: return null
    if (targetCanonical.isDirectory) return null
    if (!targetCanonical.isSameOrInside(skillCanonical)) return null
    val relative = targetCanonical.relativeTo(skillCanonical).invariantSeparatorsPath
    if (relative.isEmpty() || relative == "." || relative.startsWith("..")) return null
    val originHost = JsSkillRunner.skillOriginHost(skillCanonical.name)
    val encodedPath = runCatching {
        java.net.URI(null, null, "$SKILL_WEBVIEW_ASSET_PATH$relative", null).rawPath
    }.getOrNull() ?: return null
    return "https://$originHost$encodedPath$suffix"
}

private fun java.io.File.isSameOrInside(root: java.io.File): Boolean {
    val rootPath = root.canonicalFile.path
    val currentPath = canonicalFile.path
    return currentPath == rootPath || currentPath.startsWith(rootPath + java.io.File.separator)
}

/**
 * Map a per-skill virtual webview URL back to the installed skill directory that owns its
 * host. Returns null for non-https URLs, unknown hosts, wrong path prefixes or traversal.
 */
internal fun resolveSkillWebviewAssetTarget(
    skillsRoot: java.io.File,
    rawUrl: String,
): SkillWebviewAssetTarget? {
    val url = rawUrl.trim()
    if (url.isEmpty()) return null
    val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return null
    if (uri.scheme?.equals("https", ignoreCase = true) != true) return null
    val host = uri.host?.lowercase() ?: return null
    if (!host.endsWith(".$SKILL_WEBVIEW_ASSET_DOMAIN")) return null
    val path = uri.path ?: return null
    if (!path.startsWith(SKILL_WEBVIEW_ASSET_PATH)) return null
    if (path.split('/').any { it == ".." || it == "." }) return null
    val canonicalRoot = runCatching { skillsRoot.canonicalFile }.getOrNull() ?: return null
    val entries = runCatching {
        java.nio.file.Files.newDirectoryStream(canonicalRoot.toPath())
    }.getOrNull() ?: return null
    entries.use { stream ->
        for (entry in stream) {
            if (!java.nio.file.Files.isDirectory(entry, java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue
            val dir = entry.toFile()
            if (JsSkillRunner.skillOriginHost(dir.name).equals(host, ignoreCase = true)) {
                return SkillWebviewAssetTarget(originHost = host, skillRoot = dir.canonicalFile)
            }
        }
    }
    return null
}

internal fun isSkillWebviewAssetUrl(rawUrl: String): Boolean {
    val uri = runCatching { java.net.URI(rawUrl.trim()) }.getOrNull() ?: return false
    if (uri.scheme?.equals("https", ignoreCase = true) != true) return false
    val host = uri.host?.lowercase() ?: return false
    if (!host.endsWith(".$SKILL_WEBVIEW_ASSET_DOMAIN")) return false
    val path = uri.path ?: return false
    if (!path.startsWith(SKILL_WEBVIEW_ASSET_PATH)) return false
    val remainder = path.removePrefix(SKILL_WEBVIEW_ASSET_PATH)
    if (remainder.isEmpty()) return false
    return path.split('/').none { it == ".." || it == "." }
}

/**
 * Scheme/ownership gate applied before a skill webview card launches a URL. Allows normal
 * http(s) pages, self-contained data URLs, and well-formed per-skill virtual asset URLs
 * under the reserved WebViewAssetLoader domain. Rejects file://, content://, javascript:,
 * intent: and malformed appassets URLs.
 */
internal fun isAllowedSkillWebviewUrl(rawUrl: String): Boolean {
    val trimmed = rawUrl.trim()
    if (trimmed.isEmpty()) return false
    val lower = trimmed.lowercase()
    if (lower.startsWith("data:")) return true
    if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false
    val uri = runCatching { java.net.URI(trimmed) }.getOrNull() ?: return false
    val host = uri.host?.lowercase()
    if (host != null && host.endsWith(".$SKILL_WEBVIEW_ASSET_DOMAIN")) {
        return isSkillWebviewAssetUrl(trimmed)
    }
    return true
}
