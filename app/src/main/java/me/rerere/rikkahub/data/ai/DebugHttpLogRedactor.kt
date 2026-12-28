package me.rerere.rikkahub.data.ai

/**
 * Redaction for debug-build OkHttp HttpLoggingInterceptor lines.
 *
 * HEADERS-level logging is useful for debugging protocol issues, but must never place raw
 * provider keys, session cookies, proxy credentials or URL query tokens into logcat. This
 * helper keeps the method/path/status/header-name structure while replacing sensitive header
 * values, URL userinfo and URL query values with `***`.
 */
internal object DebugHttpLogRedactor {

    const val REDACTED = "***"

    private val HEADER_LINE_REGEX = Regex("""^(\s*)([A-Za-z0-9!#%&'*+.^_`|~-]+)(\s*:\s*)(.*)$""")
    private val URL_REGEX = Regex("""(?i)\bhttps?://[^\s"'<>]+""")
    private val AUTH_SCHEME_REGEX = Regex(
        """(?i)\b(Bearer|Basic)\s+[A-Za-z0-9._~+/=-]+""",
    )

    private val SENSITIVE_HEADER_NAMES = setOf(
        "authorization",
        "proxy-authorization",
        "cookie",
        "set-cookie",
        "x-api-key",
        "api-key",
        "x-goog-api-key",
        "x-auth-token",
        "x-access-token",
        "x-session-token",
        "x-gitlab-token",
        "private-token",
        "proxy-authenticate",
    )

    fun isSensitiveHeader(name: String): Boolean {
        val lower = name.lowercase()
        return lower in SENSITIVE_HEADER_NAMES ||
            lower.endsWith("-api-key") ||
            lower.endsWith("-token") ||
            lower.contains("secret") ||
            lower.contains("password") ||
            lower.contains("credential")
    }

    /** Sanitizes one line emitted by OkHttp's HttpLoggingInterceptor (or any similar logger). */
    fun sanitizeLine(line: String): String {
        val headerMatch = HEADER_LINE_REGEX.matchEntire(line)
        if (headerMatch != null) {
            val indent = headerMatch.groupValues[1]
            val name = headerMatch.groupValues[2]
            val separator = headerMatch.groupValues[3]
            if (isSensitiveHeader(name)) {
                return "$indent$name$separator$REDACTED"
            }
        }
        var sanitized = URL_REGEX.replace(line) { match -> redactUrl(match.value) }
        sanitized = AUTH_SCHEME_REGEX.replace(sanitized) { match ->
            "${match.groupValues[1]} $REDACTED"
        }
        return sanitized
    }

    /**
     * Redacts URL userinfo and every query parameter value (query parameter names and path
     * stay readable). Redacting all query values protects unknown secret parameter names.
     */
    fun redactUrl(raw: String): String {
        val schemeEnd = raw.indexOf("://")
        if (schemeEnd < 0) return raw
        val authorityStart = schemeEnd + 3
        val authorityEnd = raw.indexOfAny(charArrayOf('/', '?', '#'), authorityStart)
            .let { if (it < 0) raw.length else it }
        val authority = raw.substring(authorityStart, authorityEnd)
        val at = authority.lastIndexOf('@')
        val safeAuthority = if (at >= 0) {
            "$REDACTED@${authority.substring(at + 1)}"
        } else {
            authority
        }
        val prefix = raw.substring(0, authorityStart) + safeAuthority
        if (authorityEnd >= raw.length) return prefix
        val rest = raw.substring(authorityEnd)
        val queryStart = rest.indexOf('?')
        if (queryStart < 0) return prefix + rest
        val hashStart = rest.indexOf('#', queryStart)
        val queryEnd = if (hashStart < 0) rest.length else hashStart
        val query = rest.substring(queryStart + 1, queryEnd)
        val redactedQuery = if (query.isEmpty()) {
            query
        } else {
            query.split('&').joinToString("&") { pair ->
                if (pair.isEmpty()) {
                    pair
                } else {
                    val equals = pair.indexOf('=')
                    if (equals < 0) {
                        "$pair=$REDACTED"
                    } else {
                        "${pair.substring(0, equals)}=$REDACTED"
                    }
                }
            }
        }
        val fragment = if (hashStart >= 0) rest.substring(hashStart) else ""
        return prefix + rest.substring(0, queryStart + 1) + redactedQuery + fragment
    }
}
