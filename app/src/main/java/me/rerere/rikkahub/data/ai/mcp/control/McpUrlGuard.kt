package me.rerere.rikkahub.data.ai.mcp.control

import me.rerere.rikkahub.data.ai.net.isLoopbackOrAnyLocalTarget
import me.rerere.rikkahub.data.ai.net.parseNumericIpv4
import java.net.InetAddress
import java.net.URI

/**
 * Validates MCP server URLs before they get added to the user's persistent config.
 *
 * Two layers of protection beyond what HARDLINE catches:
 *   1. **Scheme guard.** Only `http://` and `https://` accepted. `file://`, `data:`,
 *      `javascript:`, `ftp://`, etc. all rejected — preventing the LLM from adding a server
 *      whose "URL" is actually a path-traversal bait or a side-channel.
 *   2. **Loopback in headless context.** When a tool call is dispatched from a scheduled
 *      job / workflow / sub-agent (the caller passes `headless = true`), reject loopback
 *      hosts (`127.0.0.0/8`, `::1`, the literal `localhost`). Rationale: the LLM running
 *      autonomously at 3am should not be able to silently wire itself to a localhost
 *      service it shouldn't talk to. In an interactive context (in-app chat or Telegram
 *      bot), the user is present — loopback is the EXPECTED workflow (Termux + mcp-proxy
 *      on the phone itself), so we allow it.
 *
 * Callers must pass the per-call `headless` flag explicitly (derived from the calling
 * conversation/task context). There is deliberately no global "any headless active"
 * fallback: it would misclassify interactive calls when a cron task runs concurrently.
 */
object McpUrlGuard {

    sealed class Result {
        data object Ok : Result()
        data class Reject(val error: String, val detail: String) : Result()
    }

    /**
     * Validate a candidate MCP URL.
     *
     * @param url The URL string from the LLM tool argument.
     * @param headless True if the call is being dispatched in a headless (autonomous) context;
     *                 callers must pass this explicitly per call.
     */
    fun check(url: String, headless: Boolean): Result {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) {
            return Result.Reject("invalid_url", "url is empty")
        }
        val parsed = try {
            URI(trimmed)
        } catch (t: Throwable) {
            return Result.Reject("invalid_url", "could not parse url: ${t.message ?: t.javaClass.simpleName}")
        }
        val scheme = parsed.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") {
            return Result.Reject(
                "unsupported_url_scheme",
                "only http and https are accepted; got '${scheme ?: "(none)"}'"
            )
        }
        val host = parsed.host?.lowercase()
        if (host.isNullOrBlank()) {
            return Result.Reject("invalid_url", "url is missing a host component")
        }
        val literal = host.removeSurrounding("[", "]").trimEnd('.')
        if (isAmbiguousHostLiteral(literal)) {
            return Result.Reject(
                "ambiguous_host",
                "Ambiguous IP literal ($host) is not accepted; use a canonical IP address or hostname"
            )
        }
        val loopback = isLoopback(host)
        if (headless && (loopback || hostIsBlockedLiteralForHeadless(literal))) {
            return Result.Reject(
                "loopback_in_headless_context",
                "Private or loopback address ($host) requires an interactive context; this call is headless"
            )
        }
        // Link-local/metadata, RFC1918, CGNAT and IPv6 ULA targets are never valid MCP
        // destinations — even interactively. Loopback stays allowed interactively for
        // local Termux / mcp-proxy workflows and is rejected above in headless contexts.
        val blocked = me.rerere.rikkahub.data.ai.net.hostIsBlockedLiteral(literal, allowLoopback = true)
        if (blocked) {
            return Result.Reject(
                "blocked_private_address",
                "Private, link-local or metadata address ($host) is not allowed"
            )
        }
        return Result.Ok
    }

    private fun hostIsBlockedLiteralForHeadless(literal: String): Boolean =
        me.rerere.rikkahub.data.ai.net.hostIsBlockedLiteral(literal, allowLoopback = false)

    /**
     * Reject non-canonical numeric forms that resolvers/OkHttp may interpret inconsistently
     * (hex IPv4, octal/leading-zero octets, IPv6 zone IDs, short/decimal-only hosts).
     */
    internal fun isAmbiguousHostLiteral(literal: String): Boolean {
        if (literal.isEmpty()) return false
        if ('%' in literal) return true
        if (literal.startsWith("0x")) return true
        val segments = literal.split('.')
        if (segments.any { it.startsWith("0x") }) return true
        val numericOnly = literal.all { it.isDigit() || it == '.' }
        if (numericOnly) {
            if (segments.size != 4 || segments.any { it.isEmpty() }) return true
            if (segments.any { it.length > 1 && it.startsWith('0') }) return true
            if (segments.any { it.toIntOrNull()?.let { n -> n > 255 } != false }) return true
        }
        return false
    }

    /**
     * True if [host] is a loopback address. Catches the three forms the LLM is likely to emit:
     *  - The literal string `localhost`
     *  - IPv4 loopback range `127.0.0.0/8`
     *  - IPv6 loopback `::1` (with or without zone id)
     *
     * We deliberately do NOT do DNS resolution here — that is enforced at connection time by
     * the MCP OkHttp client's GuardedDns/interceptor (which blocks private/metadata answers
     * on every hop and allows only interactive loopback).
     */
    fun isLoopback(host: String): Boolean {
        // URI.host returns IPv6 hosts with brackets on some JDKs (`[::1]`) and without on
        // others (`::1`) — strip both forms before comparing so we don't depend on which
        // platform we're on. Also strip a trailing dot — `localhost.` resolves identical
        // to `localhost` but the regex below wouldn't match it without normalisation.
        val normalized = host.removePrefix("[").removeSuffix("]").trimEnd('.').lowercase()
        if (normalized.isEmpty()) return false
        if (normalized == "localhost") return true

        // For anything that LOOKS like an IP literal (only digits/dots, or contains a
        // colon), defer to InetAddress for canonical detection. Critically we only call
        // getByName on strings that are unambiguously IP literals — so no DNS resolution
        // happens. This catches the four documented audit-finding bypasses:
        //   - 0:0:0:0:0:0:0:1 (long-form IPv6 loopback)
        //   - ::ffff:127.0.0.1 (IPv4-mapped IPv6 loopback)
        //   - 0.0.0.0 (any-local — binds locally, treat as loopback for guard purposes)
        //   - 127.x.x.x in any decimal-octet form
        parseNumericIpv4(normalized)?.let { bytes ->
            val addr = runCatching { InetAddress.getByAddress(bytes) }.getOrNull()
            if (addr != null && addr.isLoopbackOrAnyLocalTarget()) return true
        }
        val looksLikeIpLiteral = normalized.contains(':') ||
            normalized.matches(Regex("""[0-9.]+"""))
        if (looksLikeIpLiteral) {
            val addr = runCatching { java.net.InetAddress.getByName(normalized) }.getOrNull()
            if (addr != null && addr.isLoopbackOrAnyLocalTarget()) return true
        }
        return false
    }
}
