package me.rerere.rikkahub.data.ai.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpCredentialAndHeadlessPolicyTest {

    private val oldUrl = "https://old.example.com/mcp"
    private val newUrl = "https://new.example.com/mcp"

    private fun oauth(
        accessToken: String? = "old-access",
        refreshToken: String? = "old-refresh",
        resource: String? = McpOAuthDiscoveryClient.canonicalResource(oldUrl),
        issuer: String? = "https://auth.example.com",
    ) = McpOAuthState(
        enabled = true,
        clientId = "client-1",
        clientSecret = "secret-1",
        authorizationEndpoint = "https://auth.example.com/authorize",
        tokenEndpoint = "https://auth.example.com/token",
        registrationEndpoint = "https://auth.example.com/register",
        redirectUri = "http://127.0.0.1:40000/oauth/callback",
        issuer = issuer,
        resource = resource,
        accessToken = accessToken,
        refreshToken = refreshToken,
        expiresAt = 123_456L,
    )

    private fun httpConfig(url: String, oauth: McpOAuthState? = null, name: String = "demo") =
        McpServerConfig.StreamableHTTPServer(
            commonOptions = McpCommonOptions(name = name, oauth = oauth),
            url = url,
        )

    @Test
    fun `settings endpoint change clears oauth while same endpoint preserves it`() {
        val state = oauth()
        val old = httpConfig(oldUrl, state)
        val sameEndpoint = httpConfig(oldUrl, state, name = "renamed")
        val changedUrl = httpConfig(newUrl, state)
        val changedTransport = McpServerConfig.SseTransportServer(
            id = old.id,
            commonOptions = old.commonOptions,
            url = oldUrl,
        )

        assertEquals(state, sameEndpoint.withOAuthClearedIfEndpointChanged(old).commonOptions.oauth)
        assertNull(changedUrl.withOAuthClearedIfEndpointChanged(old).commonOptions.oauth)
        assertNull(changedTransport.withOAuthClearedIfEndpointChanged(old).commonOptions.oauth)
    }

    @Test
    fun `oauth state bound to a different server url is never injected as bearer header`() {
        val config = httpConfig(newUrl, oauth(resource = McpOAuthDiscoveryClient.canonicalResource(oldUrl)))
        assertTrue(
            "stale resource-bound token must not become an Authorization header",
            config.connectionKey().headers.none { it.first.equals("Authorization", ignoreCase = true) },
        )

        val matching = httpConfig(newUrl, oauth(resource = McpOAuthDiscoveryClient.canonicalResource(newUrl)))
        assertEquals(
            listOf("Authorization" to "Bearer old-access"),
            matching.connectionKey().headers,
        )
    }

    @Test
    fun `new authorization clears old tokens and drops client state for a different resource`() {
        val state = oauth()
        val same = McpOAuthClientPolicy.sanitizeForNewAuthorization(state, oldUrl)
        assertNull(same.accessToken)
        assertNull(same.refreshToken)
        assertEquals(0L, same.expiresAt)
        assertEquals("client-1", same.clientId)
        assertEquals("secret-1", same.clientSecret)
        assertEquals("https://auth.example.com", same.issuer)
        assertEquals(McpOAuthDiscoveryClient.canonicalResource(oldUrl), same.resource)

        val moved = McpOAuthClientPolicy.sanitizeForNewAuthorization(state, newUrl)
        assertNull(moved.accessToken)
        assertNull(moved.refreshToken)
        assertEquals(0L, moved.expiresAt)
        assertNull("old client registration must not survive a resource change", moved.clientId)
        assertNull(moved.clientSecret)
        assertNull(moved.authorizationEndpoint)
        assertNull(moved.tokenEndpoint)
        assertEquals(McpOAuthDiscoveryClient.canonicalResource(newUrl), moved.resource)
    }

    @Test
    fun `oauth client policy rejects reuse after issuer change`() {
        val state = oauth()
        val auth = state.authorizationEndpoint!!
        val token = state.tokenEndpoint!!
        assertTrue(
            McpOAuthClientPolicy.canReuseExistingClient(
                existing = state,
                authorizationEndpoint = auth,
                tokenEndpoint = token,
                registrationEndpoint = state.registrationEndpoint,
                issuer = "https://auth.example.com",
            )
        )
        assertFalse(
            McpOAuthClientPolicy.canReuseExistingClient(
                existing = state,
                authorizationEndpoint = auth,
                tokenEndpoint = token,
                registrationEndpoint = state.registrationEndpoint,
                issuer = "https://other-auth.example.com",
            )
        )
    }

    @Test
    fun `headless calls only reuse headless connections`() {
        assertTrue(requiresHeadlessReconnect(connectedHeadless = false, callHeadless = true))
        assertFalse(requiresHeadlessReconnect(connectedHeadless = true, callHeadless = true))
        assertFalse(requiresHeadlessReconnect(connectedHeadless = false, callHeadless = false))
        assertFalse(requiresHeadlessReconnect(connectedHeadless = true, callHeadless = false))
    }

    @Test
    fun `headless context tracker pending interactive edit overrides active headless context`() {
        val tracker = McpHeadlessContextTracker()
        val id = kotlin.uuid.Uuid.random()
        tracker.setActive(id, true)
        assertTrue(tracker.headlessFor(id))
        tracker.markPending(id, false)
        assertEquals(false, tracker.consumePending(id))
        assertNull("pending intent is consumed once", tracker.consumePending(id))
        // The active context only changes after the reconnect updates it.
        assertTrue(tracker.headlessFor(id))
        tracker.setActive(id, false)
        assertFalse(tracker.headlessFor(id))
    }
}
