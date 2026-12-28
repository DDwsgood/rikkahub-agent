package me.rerere.rikkahub.data.network

import android.content.Context
import android.net.ConnectivityManager

/**
 * Normalizes host addresses from ConnectivityManager link properties: trims whitespace,
 * strips IPv6 scope suffixes (`%wlan0`), drops blank/null entries, and de-duplicates while
 * preserving order. Pure function so it is JVM-testable without Android.
 */
internal fun normalizeDnsHostAddresses(raw: List<String?>): List<String> = raw
    .mapNotNull { it?.trim()?.substringBefore('%') }
    .filter { it.isNotBlank() }
    .distinct()

/**
 * Runs [provider] and normalizes its result, returning an empty list on any failure. Callers
 * (RootfsPatcher) treat an empty list as "no device DNS": default DNS is only a first guess
 * and never overwrites an existing valid/custom resolv.conf.
 */
internal fun activeNetworkDnsServersOrEmpty(provider: () -> List<String?>): List<String> =
    runCatching { normalizeDnsHostAddresses(provider()) }.getOrDefault(emptyList())

/**
 * Returns active-network DNS servers as host address strings, or an empty list when no active
 * network/link properties exist or any platform call fails.
 */
internal fun activeNetworkDnsServers(context: Context): List<String> = activeNetworkDnsServersOrEmpty {
    val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return@activeNetworkDnsServersOrEmpty emptyList()
    val network = connectivityManager.activeNetwork ?: return@activeNetworkDnsServersOrEmpty emptyList()
    connectivityManager.getLinkProperties(network)?.dnsServers?.map { it.hostAddress }.orEmpty()
}
