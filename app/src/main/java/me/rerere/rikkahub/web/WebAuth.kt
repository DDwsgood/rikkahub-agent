package me.rerere.rikkahub.web

import android.content.Context
import com.auth0.jwt.JWT
import com.auth0.jwt.JWTVerifier
import com.auth0.jwt.algorithms.Algorithm
import com.auth0.jwt.exceptions.JWTVerificationException
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.origin
import io.ktor.server.request.httpMethod
import io.ktor.server.response.header
import me.rerere.rikkahub.data.datastore.SettingsStore
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Date
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal const val WEB_AUTH_COOKIE_NAME = "rikkahub_web_session"
internal const val WEB_JWT_TTL_MILLIS = 12L * 60 * 60 * 1000
private const val WEB_JWT_ISSUER = "rikkahub-web"
private const val WEB_JWT_AUDIENCE = "rikkahub-web-client"
private const val WEB_JWT_SUBJECT = "web-access"
private const val WEB_AUTH_SECRET_PREFS = "web_auth_credentials"
private const val WEB_AUTH_SECRET_KEY = "jwt_secret_v1"
private const val WEB_AUTH_SECRET_BYTES = 32

internal interface WebAuthSecretStore {
    fun secret(): ByteArray
    fun rotate(): ByteArray
}

/**
 * Random per-install JWT signing secret stored in private SharedPreferences. The HMAC key
 * is derived from (secret, password), so changing the password or calling logout rotates
 * the effective key and invalidates every previously-issued token immediately.
 */
internal class SharedPrefsWebAuthSecretStore(context: Context) : WebAuthSecretStore {
    private val prefs = context.applicationContext
        .getSharedPreferences(WEB_AUTH_SECRET_PREFS, Context.MODE_PRIVATE)

    @Synchronized
    override fun secret(): ByteArray {
        val stored = prefs.getString(WEB_AUTH_SECRET_KEY, null)
        val decoded = stored?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() }
            ?.takeIf { it.size >= WEB_AUTH_SECRET_BYTES }
        if (decoded != null) return decoded
        return rotateLocked()
    }

    @Synchronized
    override fun rotate(): ByteArray = rotateLocked()

    private fun rotateLocked(): ByteArray {
        val bytes = ByteArray(WEB_AUTH_SECRET_BYTES).also { SecureRandom().nextBytes(it) }
        prefs.edit().putString(WEB_AUTH_SECRET_KEY, Base64.getEncoder().encodeToString(bytes)).commit()
        return bytes
    }
}

internal object WebJwt {
    fun createToken(secret: ByteArray, password: String, nowMs: Long = System.currentTimeMillis()): Pair<String, Long> {
        val expiresAt = nowMs + WEB_JWT_TTL_MILLIS
        val token = JWT.create()
            .withIssuer(WEB_JWT_ISSUER)
            .withAudience(WEB_JWT_AUDIENCE)
            .withSubject(WEB_JWT_SUBJECT)
            .withIssuedAt(Date(nowMs))
            .withExpiresAt(Date(expiresAt))
            .sign(Algorithm.HMAC256(deriveSigningKey(secret, password)))
        return token to expiresAt
    }

    fun verifyToken(secret: ByteArray, password: String, token: String): Boolean {
        return try {
            buildVerifier(secret, password).verify(token)
            true
        } catch (_: JWTVerificationException) {
            false
        }
    }

    private fun buildVerifier(secret: ByteArray, password: String): JWTVerifier =
        JWT.require(Algorithm.HMAC256(deriveSigningKey(secret, password)))
            .withIssuer(WEB_JWT_ISSUER)
            .withAudience(WEB_JWT_AUDIENCE)
            .withSubject(WEB_JWT_SUBJECT)
            .build()

    internal fun deriveSigningKey(secret: ByteArray, password: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret, "HmacSHA256"))
        return Base64.getEncoder().encodeToString(
            mac.doFinal("rikkahub-web-jwt:v1:$password".toByteArray(Charsets.UTF_8))
        )
    }
}

internal class WebAuth(
    private val settingsStore: SettingsStore,
    private val secretStore: WebAuthSecretStore,
) {
    suspend fun accessError(call: ApplicationCall): ApiException? {
        val access = settingsStore.readWebAccess()
        if (!access.enabled) return null
        if (access.password.isBlank()) return ForbiddenException("Access password is not configured")
        val method = call.request.httpMethod
        val token = extractWebAccessToken(
            authorizationHeader = call.request.headers[HttpHeaders.Authorization],
            cookieHeader = call.request.headers[HttpHeaders.Cookie],
            allowCookie = method == HttpMethod.Get || method == HttpMethod.Head,
        ) ?: return UnauthorizedException("Unauthorized")
        return if (WebJwt.verifyToken(secretStore.secret(), access.password, token)) {
            null
        } else {
            UnauthorizedException("Unauthorized")
        }
    }

    fun createToken(password: String): Pair<String, Long> =
        WebJwt.createToken(secretStore.secret(), password)

    fun rotateSecret() {
        secretStore.rotate()
    }

    fun setSessionCookie(call: ApplicationCall, token: String) {
        val maxAgeSeconds = (WEB_JWT_TTL_MILLIS / 1000).toString()
        call.response.header(
            HttpHeaders.SetCookie,
            "$WEB_AUTH_COOKIE_NAME=$token; Path=/api; HttpOnly; SameSite=Strict; Max-Age=$maxAgeSeconds"
        )
    }

    fun clearSessionCookie(call: ApplicationCall) {
        call.response.header(
            HttpHeaders.SetCookie,
            "$WEB_AUTH_COOKIE_NAME=; Path=/api; HttpOnly; SameSite=Strict; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT"
        )
    }

    /**
     * Logout is a low-risk action but still rotates the signing secret, so cookie-authenticated
     * logout requires a same-origin request. Bearer tokens are not sent by cross-site browsers.
     * The route itself always sends the cookie-clearing Set-Cookie header.
     */
    fun shouldRotateSecretOnLogout(
        authEnabled: Boolean,
        authPassword: String,
        call: ApplicationCall,
    ): Boolean {
        val sameOrigin = isSameOriginRequest(
            scheme = call.request.origin.scheme,
            hostHeader = call.request.headers[HttpHeaders.Host],
            originHeader = call.request.headers[HttpHeaders.Origin],
            secFetchSite = call.request.headers["Sec-Fetch-Site"],
        )
        return isLogoutAuthorizedForRotation(
            authEnabled = authEnabled,
            authPassword = authPassword,
            secret = secretStore.secret(),
            authorizationHeader = call.request.headers[HttpHeaders.Authorization],
            cookieHeader = call.request.headers[HttpHeaders.Cookie],
            sameOrigin = sameOrigin,
        )
    }

}

/**
 * Same-origin check for cookie-authenticated state changes (logout). Requires an Origin
 * header matching the request Host/scheme/port (or explicit `Sec-Fetch-Site: same-origin`
 * when Origin is absent). Cross-site origins, `Origin: null`, and missing same-origin
 * metadata are rejected so the generic GET/HEAD cookie rule is not weakened.
 */
internal fun isSameOriginRequest(
    scheme: String,
    hostHeader: String?,
    originHeader: String?,
    secFetchSite: String?,
): Boolean {
    val fetchSite = secFetchSite?.trim()?.lowercase()
    if (!fetchSite.isNullOrEmpty() && fetchSite != "same-origin" && fetchSite != "none") {
        return false
    }
    val normalizedScheme = scheme.trim().lowercase()
    val defaultPort = when (normalizedScheme) {
        "http" -> 80
        "https" -> 443
        else -> return false
    }
    if (hostHeader.isNullOrBlank()) return false
    val hostUri = runCatching { URI("$normalizedScheme://${hostHeader.trim()}") }.getOrNull() ?: return false
    val expectedHost = hostUri.host ?: return false
    val expectedPort = if (hostUri.port == -1) defaultPort else hostUri.port

    if (originHeader != null) {
        val trimmedOrigin = originHeader.trim()
        if (trimmedOrigin.isEmpty() || trimmedOrigin.equals("null", ignoreCase = true)) return false
        val originUri = runCatching { URI(trimmedOrigin) }.getOrNull() ?: return false
        if (originUri.scheme?.equals(normalizedScheme, ignoreCase = true) != true) return false
        if (originUri.host == null || !originUri.host.equals(expectedHost, ignoreCase = true)) return false
        val originPort = if (originUri.port == -1) defaultPort else originUri.port
        return originPort == expectedPort
    }
    return fetchSite == "same-origin"
}

/**
 * Decides whether `/api/auth/logout` may rotate the signing secret. Accepts a valid bearer
 * token or (for same-origin requests only) a valid session cookie, including the browser
 * case where an expired local bearer token is absent/invalid but the HttpOnly cookie still
 * authenticates the session.
 */
internal fun isLogoutAuthorizedForRotation(
    authEnabled: Boolean,
    authPassword: String,
    secret: ByteArray,
    authorizationHeader: String?,
    cookieHeader: String?,
    sameOrigin: Boolean,
): Boolean {
    if (!authEnabled) return true
    if (authPassword.isBlank()) return false
    val bearer = extractWebAccessToken(
        authorizationHeader = authorizationHeader,
        cookieHeader = null,
        allowCookie = false,
    )
    if (bearer != null && WebJwt.verifyToken(secret, authPassword, bearer)) {
        return true
    }
    if (!sameOrigin) return false
    val cookieToken = extractWebAccessToken(
        authorizationHeader = null,
        cookieHeader = cookieHeader,
        allowCookie = true,
    )
    return cookieToken != null && WebJwt.verifyToken(secret, authPassword, cookieToken)
}

/**
 * Extract a Web API token from the Authorization header or (for GET/HEAD subresources such
 * as images/SSE) the HttpOnly session cookie. Query-string access tokens are deliberately
 * NOT accepted (they leak via history/logs).
 */
internal fun extractWebAccessToken(
    authorizationHeader: String?,
    cookieHeader: String?,
    allowCookie: Boolean = true,
): String? {
    if (!authorizationHeader.isNullOrBlank()) {
        val prefix = "Bearer "
        if (authorizationHeader.startsWith(prefix, ignoreCase = true)) {
            authorizationHeader.substring(prefix.length).trim().takeIf { it.isNotEmpty() }?.let { return it }
        }
    }
    if (!allowCookie || cookieHeader.isNullOrBlank()) return null
    for (part in cookieHeader.split(';')) {
        val separator = part.indexOf('=')
        if (separator <= 0) continue
        val name = part.substring(0, separator).trim()
        if (name == WEB_AUTH_COOKIE_NAME) {
            val value = part.substring(separator + 1).trim()
            if (value.isNotEmpty()) return value
        }
    }
    return null
}

/**
 * Per-client-IP sliding-window limiter for `/api/auth/token`. Rejects brute-force attempts
 * with 429 + Retry-After and resets on successful login.
 */
internal class WebAuthRateLimiter(
    private val maxAttempts: Int = 5,
    private val windowMs: Long = 60_000L,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val failures = HashMap<String, ArrayDeque<Long>>()

    @Synchronized
    fun retryAfterSeconds(key: String): Long? {
        val cutoff = now() - windowMs
        val attempts = failures[key] ?: return null
        while (attempts.isNotEmpty() && attempts.first() <= cutoff) attempts.removeFirst()
        if (attempts.isEmpty()) {
            failures.remove(key)
            return null
        }
        if (attempts.size < maxAttempts) return null
        val waitMs = (attempts.first() + windowMs - now()).coerceAtLeast(1_000L)
        return (waitMs + 999L) / 1000L
    }

    @Synchronized
    fun recordFailure(key: String) {
        val current = now()
        val cutoff = current - windowMs
        if (failures.size >= MAX_KEYS) {
            val iterator = failures.entries.iterator()
            while (iterator.hasNext()) {
                val attempts = iterator.next().value
                if (attempts.isEmpty() || attempts.last() <= cutoff) iterator.remove()
            }
            if (failures.size >= MAX_KEYS) failures.clear()
        }
        val attempts = failures.getOrPut(key) { ArrayDeque() }
        while (attempts.isNotEmpty() && attempts.first() <= cutoff) attempts.removeFirst()
        attempts.addLast(current)
    }

    @Synchronized
    fun recordSuccess(key: String) {
        failures.remove(key)
    }

    private companion object {
        const val MAX_KEYS = 1024
    }
}

internal fun secureEquals(left: String, right: String): Boolean =
    MessageDigest.isEqual(left.toByteArray(Charsets.UTF_8), right.toByteArray(Charsets.UTF_8))
