package me.rerere.search.net

import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

// This intentionally parallels me.rerere.rikkahub.data.ai.net.GuardedDns in the app module:
// :search cannot depend on :app, so the scrape() egress guard for SearXNG/Bing is duplicated
// here rather than shared.

/**
 * True when this address must never be a tool-driven HTTP target: loopback, link-local,
 * site-local (RFC1918), any-local, multicast, CGNAT (100.64.0.0/10), or IPv6 unique-local
 * (fc00::/7).
 *
 * 169.254.169.254, the cloud metadata address, falls out of the link-local check.
 */
internal fun InetAddress.isBlockedTarget(): Boolean {
    if (isLoopbackAddress || isAnyLocalAddress || isLinkLocalAddress ||
        isSiteLocalAddress || isMulticastAddress
    ) {
        return true
    }
    if (this is Inet6Address) {
        val raw = address
        if (raw.size == 16) {
            val mapped = raw.take(10).all { it == 0.toByte() } &&
                (raw[10].toInt() and 0xFF) == 0xFF &&
                (raw[11].toInt() and 0xFF) == 0xFF
            val compatible = raw.take(12).all { it == 0.toByte() }
            val nat64 = raw[0] == 0.toByte() && raw[1] == 0x64.toByte() &&
                raw[2] == 0xFF.toByte() && raw[3] == 0x9B.toByte() &&
                raw.copyOfRange(4, 12).all { it == 0.toByte() }
            if (mapped || compatible || nat64) {
                if (isBlockedIpv4(raw.copyOfRange(12, 16))) return true
            }
        }
    }
    if (this is Inet4Address) return isBlockedIpv4(address)
    if (this is Inet6Address) {
        val first = address[0].toInt() and 0xFF
        if (first and 0xFE == 0xFC) return true
    }
    return false
}

private fun isBlockedIpv4(b: ByteArray): Boolean {
    val first = b[0].toInt() and 0xFF
    val second = b[1].toInt() and 0xFF
    if (first == 0 || first == 127 || first >= 224) return true
    if (first == 10) return true
    if (first == 172 && second in 16..31) return true
    if (first == 192 && second == 168) return true
    if (first == 169 && second == 254) return true
    if (first == 100 && second in 64..127) return true
    if (first == 198 && second in 18..19) return true
    return false
}

/**
 * An OkHttp [Dns] that refuses to resolve a hostname to any private or otherwise
 * non-routable address.
 *
 * Guarding here rather than by inspecting the URL string is deliberate: OkHttp resolves
 * every redirect hop through this same [Dns], so a public URL that 302s to
 * `http://127.0.0.1:8080` is blocked without any extra redirect-tracking logic.
 *
 * The entire answer set is rejected if any address in it is unsafe: accepting the safe
 * subset would let a hostile resolver smuggle a private address alongside a public one.
 */
class GuardedDns(
    private val delegate: Dns = Dns.SYSTEM,
    private val allowPrivate: Boolean = false,
) : Dns {

    override fun lookup(hostname: String): List<InetAddress> {
        val addresses = delegate.lookup(hostname)
        if (allowPrivate) return addresses

        val blocked = addresses.firstOrNull { it.isBlockedTarget() }
        if (blocked != null) {
            throw UnknownHostException(
                "blocked_private_address: $hostname resolves to ${blocked.hostAddress}",
            )
        }
        return addresses
    }
}

private val NUMERIC_IPV4_PART_RE = Regex("""^(?:0[xX][0-9a-fA-F]*|[0-9]+)$""")

private fun parseIpv4Part(part: String): Long? {
    if (part.isEmpty()) return null
    return try {
        when {
            part.startsWith("0x", ignoreCase = true) -> {
                val digits = part.substring(2)
                if (digits.isEmpty() || digits.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }) {
                    return null
                }
                digits.toLong(16)
            }
            part.length > 1 && part[0] == '0' -> {
                if (part.any { it !in '0'..'7' }) return null
                part.toLong(8)
            }
            else -> {
                if (part.any { it !in '0'..'9' }) return null
                part.toLong(10)
            }
        }
    } catch (_: NumberFormatException) {
        null
    }
}

internal fun parseNumericIpv4(host: String): ByteArray? {
    var normalized = host.removePrefix("[").removeSuffix("]")
    if (normalized.isEmpty()) return null
    if (normalized.endsWith('.')) {
        normalized = normalized.dropLast(1)
        if (normalized.isEmpty() || normalized.endsWith('.')) return null
    }
    if (normalized.isEmpty() || ':' in normalized) return null
    val parts = normalized.split('.')
    if (parts.size !in 1..4 || parts.any { it.isEmpty() }) return null
    val values = LongArray(parts.size)
    for ((index, part) in parts.withIndex()) {
        val value = parseIpv4Part(part) ?: return null
        val bits = if (index < parts.size - 1) 8 else 8 * (5 - parts.size)
        val max = if (bits == 32) 0xFFFFFFFFL else (1L shl bits) - 1L
        if (value < 0L || value > max) return null
        values[index] = value
    }
    val combined = when (parts.size) {
        1 -> values[0]
        2 -> (values[0] shl 24) or values[1]
        3 -> (values[0] shl 24) or (values[1] shl 16) or values[2]
        else -> (values[0] shl 24) or (values[1] shl 16) or (values[2] shl 8) or values[3]
    }
    return byteArrayOf(
        ((combined ushr 24) and 0xFF).toByte(),
        ((combined ushr 16) and 0xFF).toByte(),
        ((combined ushr 8) and 0xFF).toByte(),
        (combined and 0xFF).toByte(),
    )
}

private fun looksLikeNumericIpv4(host: String): Boolean {
    var normalized = host.removePrefix("[").removeSuffix("]")
    if (normalized.isEmpty()) return false
    if (normalized.endsWith('.')) {
        normalized = normalized.dropLast(1)
        if (normalized.isEmpty()) return false
    }
    if (':' in normalized || '%' in normalized) return false
    if (normalized.all { it in '0'..'9' || it == '.' }) return true
    val parts = normalized.split('.')
    if (parts.any { it.isEmpty() }) return false
    return parts.all { NUMERIC_IPV4_PART_RE.matches(it) } &&
        parts.any { it.startsWith("0x", ignoreCase = true) || it.any { c -> c in '0'..'9' } }
}

/**
 * True when [host] is an IP literal that [isBlockedTarget] refuses (including legacy inet_aton
 * IPv4 forms). Malformed numeric forms fail closed.
 */
internal fun hostIsBlockedLiteral(host: String?): Boolean {
    if (host.isNullOrBlank()) return false
    val unbracketed = host.removePrefix("[").removeSuffix("]")
    if (unbracketed.isEmpty()) return false
    if (':' in unbracketed) {
        if ('%' in unbracketed) return true
        return try {
            InetAddress.getByName(unbracketed.trimEnd('.')).isBlockedTarget()
        } catch (_: UnknownHostException) {
            true
        }
    }
    parseNumericIpv4(unbracketed)?.let { bytes ->
        return isBlockedIpv4(bytes)
    }
    return looksLikeNumericIpv4(unbracketed)
}

/**
 * Wrap [this] client so tool-driven requests cannot reach a private target by either name or
 * literal. The [GuardedDns] wrapper covers hostname resolution on every hop; the network
 * interceptor covers literal-IP hosts, which OkHttp routes without consulting [Dns]. A
 * caller-side [hostIsBlockedLiteral] pre-check on the initial URL makes that case
 * deterministic, while this interceptor still guards literal-IP redirect hops.
 *
 * Also sets a 30 s [OkHttpClient.Builder.callTimeout] bounding the entire call, including
 * trickling reads: a coroutine `withTimeoutOrNull` around a blocking `execute()` has no
 * suspension point to interrupt, so it cannot enforce a caller-side timeout on its own.
 */
private val searchGuardedConnectionPool = ConnectionPool()

private class SearchEgressSchemeTag(val originHttps: Boolean)

internal fun OkHttpClient.withEgressGuard(allowPrivate: Boolean = false): OkHttpClient =
    newBuilder()
        .dns(GuardedDns(Dns.SYSTEM, allowPrivate))
        .connectionPool(searchGuardedConnectionPool)
        .callTimeout(30, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            val request = chain.request()
            val host = request.url.host
            if (!allowPrivate && hostIsBlockedLiteral(host)) {
                throw UnknownHostException("blocked_private_address: $host")
            }
            chain.proceed(
                request.newBuilder()
                    .tag(SearchEgressSchemeTag::class.java, SearchEgressSchemeTag(request.url.isHttps))
                    .build()
            )
        }
        .addNetworkInterceptor { chain ->
            val request = chain.request()
            val host = request.url.host
            if (!allowPrivate && hostIsBlockedLiteral(host)) {
                throw UnknownHostException("blocked_private_address: $host")
            }
            if (request.tag(SearchEgressSchemeTag::class.java)?.originHttps == true && !request.url.isHttps) {
                throw IOException("blocked_protocol_downgrade: ${request.url}")
            }
            chain.proceed(request)
        }
        .build()
