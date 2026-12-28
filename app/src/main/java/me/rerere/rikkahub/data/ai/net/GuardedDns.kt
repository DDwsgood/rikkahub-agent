package me.rerere.rikkahub.data.ai.net

import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * True when this address must never be a tool-driven HTTP target: loopback, link-local,
 * site-local (RFC1918), any-local, multicast, CGNAT (100.64.0.0/10), or IPv6 unique-local
 * (fc00::/7).
 *
 * 169.254.169.254, the cloud metadata address, falls out of the link-local check.
 */
internal fun InetAddress.isBlockedTarget(allowLoopback: Boolean = false): Boolean {
    if (allowLoopback && isLoopbackAddress) return false
    if (isLoopbackAddress || isAnyLocalAddress || isLinkLocalAddress ||
        isSiteLocalAddress || isMulticastAddress
    ) {
        return true
    }
    // IPv4-mapped IPv6 (::ffff:a.b.c.d) and IPv4-compatible IPv6 (::a.b.c.d) carry an
    // IPv4 target in the low 32 bits; some runtimes keep them as Inet6Address instead of
    // unwrapping to Inet4Address, which would bypass the IPv4 private-range checks below.
    // For example `::7f00:1` is 127.0.0.1 in IPv4-compatible form.
    if (this is Inet6Address) {
        val raw = address
        if (raw.size == 16) {
            val mapped = raw.take(10).all { it == 0.toByte() } &&
                (raw[10].toInt() and 0xFF) == 0xFF &&
                (raw[11].toInt() and 0xFF) == 0xFF
            val compatible = raw.take(12).all { it == 0.toByte() }
            if (mapped) {
                return isBlockedIpv4(raw.copyOfRange(12, 16), allowLoopback)
            }
            if (compatible) {
                val low32 = ((raw[12].toInt() and 0xFF).toLong() shl 24) or
                    ((raw[13].toInt() and 0xFF).toLong() shl 16) or
                    ((raw[14].toInt() and 0xFF).toLong() shl 8) or
                    (raw[15].toInt() and 0xFF).toLong()
                if (low32 == 0L) return true
                if (low32 == 1L) return !allowLoopback
                return isBlockedIpv4(raw.copyOfRange(12, 16), allowLoopback)
            }
            // Well-known NAT64 prefix 64:ff9b::/96 embeds an IPv4 destination in the low 32 bits.
            if (raw[0] == 0.toByte() && raw[1] == 0x64.toByte() &&
                raw[2] == 0xFF.toByte() && raw[3] == 0x9B.toByte() &&
                raw.copyOfRange(4, 12).all { it == 0.toByte() }
            ) {
                return isBlockedIpv4(raw.copyOfRange(12, 16), allowLoopback)
            }
        }
    }
    // 100.64.0.0/10 is not covered by isSiteLocalAddress.
    if (this is Inet4Address) {
        return isBlockedIpv4(address, allowLoopback)
    }
    // fc00::/7 (unique-local) is not covered by isSiteLocalAddress, which only matches
    // the deprecated fec0::/10 for Inet6Address.
    if (this is Inet6Address) {
        val first = address[0].toInt() and 0xFF
        if (first and 0xFE == 0xFC) return true
    }
    return false
}

/**
 * Loopback/any-local detection that also understands IPv4-mapped and IPv4-compatible
 * IPv6 literals (for example `::7f00:1` == 127.0.0.1). Used by URL validation where
 * InetAddress.isLoopbackAddress may not normalize those deprecated forms.
 */
internal fun InetAddress.isLoopbackOrAnyLocalTarget(): Boolean {
    if (isLoopbackAddress || isAnyLocalAddress) return true
    if (this !is Inet6Address) return false
    val raw = address
    if (raw.size != 16) return false
    val mapped = raw.take(10).all { it == 0.toByte() } &&
        (raw[10].toInt() and 0xFF) == 0xFF &&
        (raw[11].toInt() and 0xFF) == 0xFF
    val compatible = raw.take(12).all { it == 0.toByte() }
    val nat64 = raw[0] == 0.toByte() && raw[1] == 0x64.toByte() &&
        raw[2] == 0xFF.toByte() && raw[3] == 0x9B.toByte() &&
        raw.copyOfRange(4, 12).all { it == 0.toByte() }
    if (!mapped && !compatible && !nat64) return false
    val b0 = raw[12].toInt() and 0xFF
    val b1 = raw[13].toInt() and 0xFF
    val b2 = raw[14].toInt() and 0xFF
    val b3 = raw[15].toInt() and 0xFF
    if (b0 == 127) return true
    if (b0 == 0 && b1 == 0 && b2 == 0 && b3 == 0) return true
    if (compatible && b0 == 0 && b1 == 0 && b2 == 0 && b3 == 1) return true
    return false
}

private fun isBlockedIpv4(b: ByteArray, allowLoopback: Boolean): Boolean {
    val first = b[0].toInt() and 0xFF
    val second = b[1].toInt() and 0xFF
    if (first == 127) return !allowLoopback
    if (first == 0 || first >= 224) return true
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
    private val allowLoopback: Boolean = false,
) : Dns {

    override fun lookup(hostname: String): List<InetAddress> {
        if (!allowPrivate && hostIsBlockedLiteral(hostname, allowLoopback)) {
            throw UnknownHostException("blocked_private_address: $hostname")
        }
        val addresses = delegate.lookup(hostname)
        if (allowPrivate) return addresses

        val blocked = addresses.firstOrNull { it.isBlockedTarget(allowLoopback) }
        if (blocked != null) {
            throw UnknownHostException(
                "blocked_private_address: $hostname resolves to ${blocked.hostAddress}",
            )
        }
        return addresses
    }
}

private val NUMERIC_IPV4_PART_RE = Regex("""^(?:0[xX][0-9a-fA-F]*|[0-9]+)$""")

/**
 * Parse a numeric IPv4 literal using the legacy `inet_aton` forms accepted by Android's
 * resolver and JVM `InetAddress` (1-4 dot-separated parts; decimal, octal with a leading
 * zero, or hex with a `0x` prefix; 1-part 32-bit, 2-part 8.24-bit, 3-part 8.8.16-bit and
 * 4-part 8.8.8.8-bit layouts). A single trailing dot (fully-qualified form) is accepted.
 *
 * Returns the four IPv4 bytes, or null when [host] is not a parseable numeric IPv4 literal
 * (including malformed numeric forms such as `08.0.0.1` or `1.2.3.4.5`; callers distinguish
 * malformed numeric-looking hosts from hostnames via [looksLikeNumericIpv4]).
 */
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

/** True when [host] is entirely made of numeric-IPv4 syntax (including malformed forms). */
internal fun looksLikeNumericIpv4(host: String): Boolean {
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
 * True when [host] is an IP literal that [isBlockedTarget] refuses. OkHttp routes a
 * literal-IP host straight to the socket without consulting the custom [Dns] (its route
 * selector short-circuits `canParseAsIpAddress`), so [GuardedDns] never sees it; a caller
 * uses this to reject such a host before dialing.
 *
 * A host counts as a literal when it is an IPv4 literal in any legacy `inet_aton` form
 * (`127.1`, `2130706433`, `0177.0.0.1`, `0x7f000001`, trailing dot, ...) or contains ':'
 * (an OkHttp `HttpUrl.host` for IPv6 is bracket-free, and a real hostname never contains
 * ':'). Only literals are inspected, so no DNS query happens here; a hostname returns
 * false. Malformed numeric forms and literal forms that fail to parse are refused (fail
 * closed) rather than throwing.
 */
internal fun hostIsBlockedLiteral(host: String, allowLoopback: Boolean = false): Boolean {
    val unbracketed = host.removePrefix("[").removeSuffix("]")
    if (unbracketed.isEmpty()) return false
    if (':' in unbracketed) {
        if ('%' in unbracketed) return true
        return try {
            // No DNS lookup happens for an IP literal; getByName just parses it.
            InetAddress.getByName(unbracketed.trimEnd('.')).isBlockedTarget(allowLoopback)
        } catch (e: UnknownHostException) {
            true
        }
    }
    parseNumericIpv4(unbracketed)?.let { bytes ->
        return isBlockedIpv4(bytes, allowLoopback)
    }
    return looksLikeNumericIpv4(unbracketed)
}

/**
 * Dedicated connection pool for egress-guarded clients. Never shared with the user's main
 * OkHttpClient: pooled connections are keyed by Address (including the Dns instance), and
 * isolating the pool makes that boundary explicit even if a caller wraps a private-LAN
 * endpoint client or a custom proxy configuration. This also prevents reusing a connection
 * established without DNS validation (e.g. a user LAN endpoint) for an untrusted image URL.
 */
private val guardedConnectionPool = ConnectionPool()

private class EgressSchemeTag(val originHttps: Boolean)

private object NoProxySelector : ProxySelector() {
    override fun select(uri: URI?): List<Proxy> = listOf(Proxy.NO_PROXY)
    override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
}

/**
 * Wrap [this] client so untrusted requests cannot reach a private target by either name or
 * literal. The [GuardedDns] wrapper covers hostname resolution on every hop; the network
 * interceptor covers literal-IP hosts, which OkHttp routes without consulting [Dns], and
 * blocks HTTPS->HTTP redirect downgrade. A caller-side [hostIsBlockedLiteral] pre-check on the
 * initial URL makes that case deterministic, while this interceptor still guards redirect hops.
 *
 * Also sets a 30 s [OkHttpClient.Builder.callTimeout] bounding the entire call, including
 * trickling reads: a coroutine `withTimeoutOrNull` around a blocking `execute()` has no
 * suspension point to interrupt, so it cannot enforce a caller-side timeout on its own.
 * [useProxy] can be disabled for untrusted media so the target host cannot be resolved by a
 * user HTTP proxy outside [GuardedDns].
 */
internal fun OkHttpClient.withEgressGuard(
    allowPrivate: Boolean = false,
    allowLoopback: Boolean = false,
    dns: Dns = Dns.SYSTEM,
    useProxy: Boolean = true,
): OkHttpClient {
    val builder = newBuilder()
        .dns(GuardedDns(dns, allowPrivate, allowLoopback))
        .connectionPool(guardedConnectionPool)
        .callTimeout(30, TimeUnit.SECONDS)
    if (!useProxy) {
        builder.proxy(Proxy.NO_PROXY)
        builder.proxySelector(NoProxySelector)
    }
    return builder
        // Application interceptor rejects a literal-IP first hop before any socket is dialed,
        // tags the original scheme, and the network interceptor repeats validation on every
        // redirect hop.
        .addInterceptor { chain ->
            val request = chain.request()
            val host = request.url.host
            if (!allowPrivate && hostIsBlockedLiteral(host, allowLoopback)) {
                throw UnknownHostException("blocked_private_address: $host")
            }
            val tagged = request.newBuilder()
                .tag(EgressSchemeTag::class.java, EgressSchemeTag(request.url.isHttps))
                .build()
            chain.proceed(tagged)
        }
        .addNetworkInterceptor { chain ->
            val request = chain.request()
            val host = request.url.host
            if (!allowPrivate && hostIsBlockedLiteral(host, allowLoopback)) {
                throw UnknownHostException("blocked_private_address: $host")
            }
            if (request.tag(EgressSchemeTag::class.java)?.originHttps == true && !request.url.isHttps) {
                throw IOException("blocked_protocol_downgrade: ${request.url}")
            }
            chain.proceed(request)
        }
        .build()
}

/**
 * Guard an MCP HTTP client without imposing the 30 s egress call timeout (SSE/streamable
 * transports are intentionally long-lived). Only loopback is permitted as a "private"
 * destination so interactive Termux/mcp-proxy workflows keep working; link-local/metadata,
 * RFC1918, CGNAT and IPv6 ULA targets are rejected on every DNS lookup and literal-IP hop.
 */
internal fun OkHttpClient.withMcpEgressGuard(
    allowLoopback: Boolean = true,
    dns: Dns = Dns.SYSTEM,
): OkHttpClient =
    newBuilder()
        .dns(GuardedDns(dns, allowPrivate = false, allowLoopback = allowLoopback))
        .addInterceptor { chain ->
            val host = chain.request().url.host
            if (hostIsBlockedLiteral(host, allowLoopback)) {
                throw UnknownHostException("blocked_private_address: $host")
            }
            chain.proceed(chain.request())
        }
        .addNetworkInterceptor { chain ->
            val host = chain.request().url.host
            if (hostIsBlockedLiteral(host, allowLoopback)) {
                throw UnknownHostException("blocked_private_address: $host")
            }
            chain.proceed(chain.request())
        }
        .build()
