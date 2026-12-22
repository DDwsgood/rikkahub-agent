package me.rerere.rikkahub.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebAuthTest {
    private val secret = ByteArray(32) { it.toByte() }

    @Test
    fun `jwt signing key is derived from secret and password rather than using password directly`() {
        val key = WebJwt.deriveSigningKey(secret, "correct horse battery staple")
        assertNotEquals("correct horse battery staple", key)
        assertNotEquals(WebJwt.deriveSigningKey(secret, "other password"), key)
        assertNotEquals(WebJwt.deriveSigningKey(ByteArray(32) { 7 }, "correct horse battery staple"), key)

        val now = System.currentTimeMillis()
        val (token, expiresAt) = WebJwt.createToken(secret, "pw", nowMs = now)
        assertEquals(now + WEB_JWT_TTL_MILLIS, expiresAt)
        assertTrue(WebJwt.verifyToken(secret, "pw", token))
    }

    @Test
    fun `token is invalidated by password change secret rotation or expiry`() {
        val now = System.currentTimeMillis()
        val (token, _) = WebJwt.createToken(secret, "pw", nowMs = now)
        assertFalse(WebJwt.verifyToken(secret, "new-pw", token))
        assertFalse(WebJwt.verifyToken(ByteArray(32) { 9 }, "pw", token))
        val (expiredToken, _) = WebJwt.createToken(secret, "pw", nowMs = now - WEB_JWT_TTL_MILLIS - 1_000L)
        assertFalse(WebJwt.verifyToken(secret, "pw", expiredToken))
    }

    @Test
    fun `access token extraction accepts bearer and session cookie but no query token`() {
        assertEquals(
            "bearer-token",
            extractWebAccessToken("Bearer bearer-token", "rikkahub_web_session=cookie-token"),
        )
        assertEquals(
            "cookie-token",
            extractWebAccessToken(null, "theme=dark; rikkahub_web_session=cookie-token; other=1"),
        )
        assertNull(extractWebAccessToken(null, null))
        assertNull(extractWebAccessToken("Basic abc", "other=1"))
        // Cookie-only auth is restricted to safe read methods to avoid CSRF on mutations.
        assertNull(extractWebAccessToken(null, "rikkahub_web_session=cookie-token", allowCookie = false))
    }

    @Test
    fun `token endpoint rate limiter blocks after max failures and resets on success or window expiry`() {
        var now = 10_000L
        val limiter = WebAuthRateLimiter(maxAttempts = 5, windowMs = 60_000L, now = { now })
        val ip = "192.0.2.10"
        repeat(4) { limiter.recordFailure(ip) }
        assertNull(limiter.retryAfterSeconds(ip))
        limiter.recordFailure(ip)
        val retry = limiter.retryAfterSeconds(ip)
        assertTrue(retry != null && retry > 0)

        limiter.recordSuccess(ip)
        assertNull(limiter.retryAfterSeconds(ip))

        repeat(5) { limiter.recordFailure(ip) }
        assertTrue(limiter.retryAfterSeconds(ip) != null)
        now += 61_000L
        assertNull(limiter.retryAfterSeconds(ip))

        // Other clients are unaffected by the first client's failures.
        repeat(5) { limiter.recordFailure(ip) }
        assertNull(limiter.retryAfterSeconds("192.0.2.11"))
    }

    @Test
    fun `same origin logout check validates scheme host port and fetch metadata`() {
        assertTrue(
            isSameOriginRequest(
                scheme = "http",
                hostHeader = "192.168.1.2:8080",
                originHeader = "http://192.168.1.2:8080",
                secFetchSite = "same-origin",
            )
        )
        assertTrue(
            isSameOriginRequest(
                scheme = "https",
                hostHeader = "example.com",
                originHeader = "https://example.com",
                secFetchSite = null,
            )
        )
        assertTrue(
            isSameOriginRequest(
                scheme = "http",
                hostHeader = "localhost:8080",
                originHeader = null,
                secFetchSite = "same-origin",
            )
        )
        assertFalse(
            isSameOriginRequest(
                scheme = "http",
                hostHeader = "192.168.1.2:8080",
                originHeader = "https://192.168.1.2:8080",
                secFetchSite = null,
            )
        )
        assertFalse(
            isSameOriginRequest(
                scheme = "http",
                hostHeader = "192.168.1.2:8080",
                originHeader = "http://192.168.1.2:9090",
                secFetchSite = null,
            )
        )
        assertFalse(
            isSameOriginRequest(
                scheme = "http",
                hostHeader = "192.168.1.2:8080",
                originHeader = "null",
                secFetchSite = null,
            )
        )
        assertFalse(
            isSameOriginRequest(
                scheme = "http",
                hostHeader = "192.168.1.2:8080",
                originHeader = "http://evil.example",
                secFetchSite = "cross-site",
            )
        )
        assertFalse(
            isSameOriginRequest(
                scheme = "http",
                hostHeader = "192.168.1.2:8080",
                originHeader = "http://192.168.1.2:8080",
                secFetchSite = "cross-site",
            )
        )
        assertFalse(
            isSameOriginRequest(
                scheme = "http",
                hostHeader = "192.168.1.2:8080",
                originHeader = null,
                secFetchSite = null,
            )
        )
    }

    @Test
    fun `logout secret rotation accepts valid bearer or same-origin cookie including expired bearer fallback`() {
        val now = System.currentTimeMillis()
        val (validToken, _) = WebJwt.createToken(secret, "pw", nowMs = now)
        val (expiredToken, _) = WebJwt.createToken(secret, "pw", nowMs = now - WEB_JWT_TTL_MILLIS - 1_000L)
        val cookie = "$WEB_AUTH_COOKIE_NAME=$validToken"
        val expiredCookie = "$WEB_AUTH_COOKIE_NAME=$expiredToken"

        assertTrue(
            isLogoutAuthorizedForRotation(
                authEnabled = true,
                authPassword = "pw",
                secret = secret,
                authorizationHeader = "Bearer $validToken",
                cookieHeader = null,
                sameOrigin = false,
            )
        )
        assertTrue(
            isLogoutAuthorizedForRotation(
                authEnabled = true,
                authPassword = "pw",
                secret = secret,
                authorizationHeader = null,
                cookieHeader = cookie,
                sameOrigin = true,
            )
        )
        // Cross-site cookie-only logout cannot rotate the signing secret.
        assertFalse(
            isLogoutAuthorizedForRotation(
                authEnabled = true,
                authPassword = "pw",
                secret = secret,
                authorizationHeader = null,
                cookieHeader = cookie,
                sameOrigin = false,
            )
        )
        // Expired/missing local bearer falls back to a valid same-origin cookie.
        assertTrue(
            isLogoutAuthorizedForRotation(
                authEnabled = true,
                authPassword = "pw",
                secret = secret,
                authorizationHeader = "Bearer $expiredToken",
                cookieHeader = cookie,
                sameOrigin = true,
            )
        )
        assertFalse(
            isLogoutAuthorizedForRotation(
                authEnabled = true,
                authPassword = "pw",
                secret = secret,
                authorizationHeader = "Bearer $expiredToken",
                cookieHeader = cookie,
                sameOrigin = false,
            )
        )
        assertFalse(
            isLogoutAuthorizedForRotation(
                authEnabled = true,
                authPassword = "pw",
                secret = secret,
                authorizationHeader = null,
                cookieHeader = expiredCookie,
                sameOrigin = true,
            )
        )
        assertFalse(
            isLogoutAuthorizedForRotation(
                authEnabled = true,
                authPassword = "pw",
                secret = secret,
                authorizationHeader = null,
                cookieHeader = null,
                sameOrigin = true,
            )
        )
        // Open access retains historical logout behavior; blank password fails closed.
        assertTrue(
            isLogoutAuthorizedForRotation(
                authEnabled = false,
                authPassword = "",
                secret = secret,
                authorizationHeader = null,
                cookieHeader = null,
                sameOrigin = false,
            )
        )
        assertFalse(
            isLogoutAuthorizedForRotation(
                authEnabled = true,
                authPassword = " ",
                secret = secret,
                authorizationHeader = "Bearer $validToken",
                cookieHeader = cookie,
                sameOrigin = true,
            )
        )

        // Rotating the secret on logout invalidates the previous cookie token, so a later
        // GET/SSE request with that cookie no longer authenticates.
        val extractedCookieToken = extractWebAccessToken(
            authorizationHeader = null,
            cookieHeader = cookie,
            allowCookie = true,
        )
        assertTrue(WebJwt.verifyToken(secret, "pw", extractedCookieToken!!))
        val rotatedSecret = ByteArray(32) { (it + 3).toByte() }
        assertFalse(WebJwt.verifyToken(rotatedSecret, "pw", validToken))
        assertFalse(WebJwt.verifyToken(rotatedSecret, "pw", extractedCookieToken))
        assertFalse(
            isLogoutAuthorizedForRotation(
                authEnabled = true,
                authPassword = "pw",
                secret = rotatedSecret,
                authorizationHeader = null,
                cookieHeader = cookie,
                sameOrigin = true,
            )
        )
    }
}
