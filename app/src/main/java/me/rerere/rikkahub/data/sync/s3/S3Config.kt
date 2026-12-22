package me.rerere.rikkahub.data.sync.s3

import java.net.InetAddress
import java.util.Locale
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal enum class S3EndpointError {
    EMPTY,
    INVALID_URL,
    HTTPS_REQUIRED,
}

/**
 * Validates an S3 endpoint before any signed request is built. HTTPS is required except for
 * loopback HTTP endpoints (local MinIO/testing) or when the user explicitly opted into
 * insecure HTTP for a non-local endpoint.
 */
internal fun validateS3Endpoint(raw: String, allowInsecureHttp: Boolean): S3EndpointError? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return S3EndpointError.EMPTY
    if (trimmed.any { it.isWhitespace() || it.isISOControl() }) return S3EndpointError.INVALID_URL
    val normalizedScheme = when {
        trimmed.regionMatches(0, "https://", 0, 8, ignoreCase = true) -> "https://" + trimmed.substring(8)
        trimmed.regionMatches(0, "http://", 0, 7, ignoreCase = true) -> "http://" + trimmed.substring(7)
        else -> trimmed
    }
    val parsed = normalizedScheme.toHttpUrlOrNull() ?: return S3EndpointError.INVALID_URL
    if (parsed.host.isBlank()) return S3EndpointError.INVALID_URL
    if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return S3EndpointError.INVALID_URL
    if (parsed.encodedQuery != null || parsed.fragment != null) return S3EndpointError.INVALID_URL
    return when (parsed.scheme.lowercase(Locale.ROOT)) {
        "https" -> null
        "http" -> if (isLoopbackS3Host(parsed.host) || allowInsecureHttp) null else S3EndpointError.HTTPS_REQUIRED
        else -> S3EndpointError.INVALID_URL
    }
}

private fun isLoopbackS3Host(host: String): Boolean {
    val normalized = host.removePrefix("[").removeSuffix("]").trimEnd('.').lowercase(Locale.ROOT)
    if (normalized.isEmpty()) return false
    if (normalized == "localhost") return true
    val looksLikeIp = normalized.contains(':') || normalized.matches(Regex("""[0-9.]+"""))
    if (!looksLikeIp) return false
    val address = runCatching { InetAddress.getByName(normalized) }.getOrNull() ?: return false
    return address.isLoopbackAddress
}

internal fun S3Config.validateEndpoint(): S3EndpointError? =
    validateS3Endpoint(endpoint, allowInsecureHttp)

internal fun S3Config.requireValidEndpoint() {
    when (validateEndpoint()) {
        null -> Unit
        S3EndpointError.EMPTY -> throw IllegalArgumentException("S3 endpoint is required")
        S3EndpointError.INVALID_URL -> throw IllegalArgumentException("S3 endpoint must be a valid http(s) URL")
        S3EndpointError.HTTPS_REQUIRED -> throw IllegalArgumentException(
            "S3 endpoint must use https:// (plain http:// is only allowed for loopback hosts or when insecure HTTP is explicitly enabled)"
        )
    }
}

@Serializable
data class S3Config(
    val endpoint: String = "",
    val accessKeyId: String = "",
    val secretAccessKey: String = "",
    val bucket: String = "",
    val region: String = "auto",
    val pathStyle: Boolean = true,
    val items: List<BackupItem> = listOf(
        BackupItem.DATABASE,
        BackupItem.FILES
    ),
    /** Explicit opt-in for plain http:// non-loopback endpoints (credentials/data unencrypted). */
    val allowInsecureHttp: Boolean = false,
) {
    private val trimmedEndpoint: String
        get() = endpoint.trim()

    private val endpointWithoutScheme: String
        get() {
            val raw = trimmedEndpoint
            val schemeIdx = raw.indexOf("://")
            return if (schemeIdx >= 0) raw.substring(schemeIdx + 3) else raw
        }

    /** Host header value (authority only, without scheme or endpoint path prefix). */
    val host: String
        get() = endpointWithoutScheme.substringBefore('/').substringBefore('?').substringBefore('#')

    /** Optional endpoint path prefix (e.g. `/minio`) that must be part of signed paths. */
    val basePath: String
        get() {
            val afterHost = endpointWithoutScheme.substringAfter('/', "")
            if (afterHost.isEmpty()) return ""
            return ("/" + afterHost.substringBefore('?').substringBefore('#')).trimEnd('/')
        }

    val isHttps: Boolean
        get() = trimmedEndpoint.startsWith("https://", ignoreCase = true)

    val scheme: String
        get() = if (isHttps) "https" else "http"

    fun bucketUrl(): String {
        return if (pathStyle) {
            "$scheme://$host$basePath/$bucket"
        } else {
            "$scheme://$bucket.$host$basePath"
        }
    }

    @Serializable
    enum class BackupItem {
        DATABASE,
        FILES,
        SETTINGS,
    }
}
