package me.rerere.rikkahub.data.ai.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpOAuthClientPolicyTest {

    private val auth = "https://auth.example.com/authorize"
    private val token = "https://auth.example.com/token"
    private val register = "https://auth.example.com/register"
    private val redirect = "http://127.0.0.1:52134/oauth/callback"

    private fun state(
        redirectUri: String? = redirect,
        authorizationEndpoint: String? = auth,
        tokenEndpoint: String? = token,
        registrationEndpoint: String? = register,
    ) = McpOAuthState(
        enabled = true,
        clientId = "client-1",
        clientSecret = "secret-1",
        authorizationEndpoint = authorizationEndpoint,
        tokenEndpoint = tokenEndpoint,
        registrationEndpoint = registrationEndpoint,
        redirectUri = redirectUri,
    )

    @Test
    fun `exact redirect uri reuses client even when DCR is available`() {
        assertTrue(
            McpOAuthClientPolicy.shouldReuseClientWithoutRegistration(
                existing = state(),
                authorizationEndpoint = auth,
                tokenEndpoint = token,
                registrationEndpoint = register,
                redirectUri = redirect,
            )
        )
    }

    @Test
    fun `RFC 8252 loopback port-only redirect change reuses the registered client`() {
        assertTrue(
            McpOAuthClientPolicy.isLoopbackPortOnlyChange(
                "http://127.0.0.1:52134/oauth/callback",
                "http://127.0.0.1:49811/oauth/callback",
            )
        )
        assertTrue(
            McpOAuthClientPolicy.shouldReuseClientWithoutRegistration(
                existing = state(),
                authorizationEndpoint = auth,
                tokenEndpoint = token,
                registrationEndpoint = register,
                redirectUri = "http://127.0.0.1:49811/oauth/callback",
            )
        )
        assertFalse(
            "changed callback path must not be treated as a port-only change",
            McpOAuthClientPolicy.isLoopbackPortOnlyChange(
                "http://127.0.0.1:52134/oauth/callback",
                "http://127.0.0.1:52134/other",
            )
        )
        assertFalse(
            "non-loopback host must not be treated as a port-only change",
            McpOAuthClientPolicy.isLoopbackPortOnlyChange(
                "https://example.com/oauth/callback",
                "https://example.com:8443/oauth/callback",
            )
        )
    }

    @Test
    fun `endpoint changes never reuse the old client or its secret`() {
        assertFalse(
            McpOAuthClientPolicy.canReuseExistingClient(
                existing = state(),
                authorizationEndpoint = "https://evil.example.com/authorize",
                tokenEndpoint = token,
                registrationEndpoint = register,
            )
        )
        assertFalse(
            McpOAuthClientPolicy.canReuseExistingClient(
                existing = state(),
                authorizationEndpoint = auth,
                tokenEndpoint = "https://evil.example.com/token",
                registrationEndpoint = register,
            )
        )
        assertFalse(
            McpOAuthClientPolicy.canReuseExistingClient(
                existing = state(),
                authorizationEndpoint = auth,
                tokenEndpoint = token,
                registrationEndpoint = "https://evil.example.com/register",
            )
        )
        assertFalse(
            McpOAuthClientPolicy.shouldReuseClientWithoutRegistration(
                existing = state(),
                authorizationEndpoint = auth,
                tokenEndpoint = "https://evil.example.com/token",
                registrationEndpoint = register,
                redirectUri = redirect,
            )
        )
    }

    @Test
    fun `existing client is reused when metadata no longer advertises DCR`() {
        val existing = state()
        assertTrue(
            McpOAuthClientPolicy.canReuseExistingClient(
                existing = existing,
                authorizationEndpoint = auth,
                tokenEndpoint = token,
                registrationEndpoint = null,
            )
        )
        assertTrue(
            McpOAuthClientPolicy.shouldReuseClientWithoutRegistration(
                existing = existing,
                authorizationEndpoint = auth,
                tokenEndpoint = token,
                registrationEndpoint = null,
                redirectUri = "http://127.0.0.1:49811/oauth/callback",
            )
        )
    }

    @Test
    fun `preconfigured client id without discovered endpoints is preserved`() {
        val preconfigured = McpOAuthState(
            enabled = true,
            clientId = "manual-client",
            clientSecret = "manual-secret",
        )
        assertTrue(
            McpOAuthClientPolicy.canReuseExistingClient(
                existing = preconfigured,
                authorizationEndpoint = auth,
                tokenEndpoint = token,
                registrationEndpoint = null,
            )
        )
        assertTrue(
            "preconfigured client must not require DCR when no registration endpoint exists",
            McpOAuthClientPolicy.shouldReuseClientWithoutRegistration(
                existing = preconfigured,
                authorizationEndpoint = auth,
                tokenEndpoint = token,
                registrationEndpoint = null,
                redirectUri = "http://127.0.0.1:40000/oauth/callback",
            )
        )
        assertFalse(
            "a state without client id cannot be reused",
            McpOAuthClientPolicy.canReuseExistingClient(
                existing = preconfigured.copy(clientId = null),
                authorizationEndpoint = auth,
                tokenEndpoint = token,
                registrationEndpoint = null,
            )
        )
    }

    @Test
    fun `preferred callback port is extracted only from loopback http redirect URIs`() {
        assertEquals(52134, McpOAuthClientPolicy.preferredCallbackPort(redirect))
        assertEquals(
            49811,
            McpOAuthClientPolicy.preferredCallbackPort("http://127.0.0.1:49811/oauth/callback"),
        )
        assertNull(McpOAuthClientPolicy.preferredCallbackPort(null))
        assertNull(McpOAuthClientPolicy.preferredCallbackPort("https://example.com:8443/callback"))
        assertNull(McpOAuthClientPolicy.preferredCallbackPort("http://127.0.0.1/oauth/callback"))
        assertNull(McpOAuthClientPolicy.preferredCallbackPort("http://user@127.0.0.1:52134/oauth/callback"))
    }
}
