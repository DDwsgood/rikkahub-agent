package me.rerere.rikkahub.skills.js

/**
 * Per-skill virtual origin host: `<slug>-<8 hex>.appassets.androidplatform.net`.
 * Deterministic per skill-directory name so a skill keeps its DOM storage across runs;
 * the hash keeps hosts distinct when two names sanitize to the same slug; the slug
 * keeps URLs readable in logs. Label stays within DNS limits (24 + 1 + 8 chars).
 */
internal fun skillOriginHost(skillDirName: String): String {
    val slug = skillDirName.lowercase()
        .replace(Regex("[^a-z0-9]+"), "-")
        .trim('-')
        .take(24)
        .trimEnd('-')
        .ifEmpty { "skill" }
    val hash = java.security.MessageDigest.getInstance("SHA-256")
        .digest(skillDirName.toByteArray(Charsets.UTF_8))
        .take(4)
        .joinToString("") { "%02x".format(it) }
    return "$slug-$hash.$SKILL_WEBVIEW_ASSET_DOMAIN"
}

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
    val originHost = skillOriginHost(skillCanonical.name)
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
            if (skillOriginHost(dir.name).equals(host, ignoreCase = true)) {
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
