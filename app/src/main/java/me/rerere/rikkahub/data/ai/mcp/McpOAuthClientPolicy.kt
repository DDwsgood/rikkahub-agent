package me.rerere.rikkahub.data.ai.mcp

import java.net.URI

/**
 * Pure OAuth client-reuse policy for MCP's loopback callback server.
 *
 * Per RFC 8252 §7.3/§8.4, an authorization server MUST accept any port for an
 * `http://127.0.0.1:{port}/{path}` loopback redirect and exact matching is required
 * except for the port component. We therefore reuse an existing client across a loopback
 * port change when the authorization/token/registration endpoints are unchanged, while
 * never reusing a stored client secret after any credential endpoint changes.
 */
internal object McpOAuthClientPolicy {

    /**
     * True when [existing] has a clientId and its persisted endpoints are compatible with
     * the freshly discovered metadata. Null endpoints (manually preconfigured client) are
     * adopted into the discovered endpoints; any non-null endpoint mismatch invalidates
     * the old client so its secret can never be sent to a different endpoint.
     */
    fun canReuseExistingClient(
        existing: McpOAuthState?,
        authorizationEndpoint: String,
        tokenEndpoint: String,
        registrationEndpoint: String?,
        issuer: String? = null,
    ): Boolean {
        if (existing == null || existing.clientId.isNullOrBlank()) return false
        if (existing.issuer != null && existing.issuer != issuer) {
            return false
        }
        if (existing.authorizationEndpoint != null && existing.authorizationEndpoint != authorizationEndpoint) {
            return false
        }
        if (existing.tokenEndpoint != null && existing.tokenEndpoint != tokenEndpoint) {
            return false
        }
        if (existing.registrationEndpoint != null &&
            registrationEndpoint != null &&
            existing.registrationEndpoint != registrationEndpoint
        ) {
            return false
        }
        return true
    }

    /**
     * True when the client can be used without any DCR call: exact redirect match, the
     * RFC 8252 loopback port-only change, or a preconfigured client (endpoints not pinned).
     */
    fun shouldReuseClientWithoutRegistration(
        existing: McpOAuthState?,
        authorizationEndpoint: String,
        tokenEndpoint: String,
        registrationEndpoint: String?,
        redirectUri: String,
        issuer: String? = null,
    ): Boolean {
        if (!canReuseExistingClient(existing, authorizationEndpoint, tokenEndpoint, registrationEndpoint, issuer)) {
            return false
        }
        val state = existing ?: return false
        if (state.authorizationEndpoint == null && state.tokenEndpoint == null) {
            // Preconfigured client_id (no dynamically discovered endpoints yet): always keep it.
            return true
        }
        return state.redirectUri == redirectUri ||
            isLoopbackPortOnlyChange(state.redirectUri, redirectUri)
    }

    /**
     * Prepares persisted OAuth state for a brand-new authorization flow.
     *
     * Tokens are always cleared before the flow starts so an in-flight authorization can never
     * keep sending an old bearer token. Client registration data is kept only when the stored
     * resource matches the current server URL; otherwise the entire old authorization state is
     * discarded so old client secrets cannot be presented to a different server.
     */
    fun sanitizeForNewAuthorization(existing: McpOAuthState?, serverUrl: String): McpOAuthState {
        val resource = McpOAuthDiscoveryClient.canonicalResource(serverUrl)
        if (existing == null) {
            return McpOAuthState(enabled = true, resource = resource)
        }
        val sameResource = existing.resource == null || existing.resource == resource
        if (!sameResource) {
            return McpOAuthState(enabled = true, resource = resource)
        }
        return existing.copy(
            enabled = true,
            accessToken = null,
            refreshToken = null,
            expiresAt = 0L,
            resource = resource,
        )
    }

    fun isLoopbackPortOnlyChange(previous: String?, current: String): Boolean {
        val a = parseLoopbackRedirect(previous) ?: return false
        val b = parseLoopbackRedirect(current) ?: return false
        return a.scheme == b.scheme &&
            a.host == b.host &&
            a.path == b.path &&
            a.query == null && b.query == null &&
            a.fragment == null && b.fragment == null &&
            a.port != b.port
    }

    /** Extract the port of a persisted loopback redirect URI to prefer on the next bind. */
    fun preferredCallbackPort(redirectUri: String?): Int? = parseLoopbackRedirect(redirectUri)?.port

    private data class LoopbackRedirect(
        val scheme: String,
        val host: String,
        val port: Int,
        val path: String,
        val query: String?,
        val fragment: String?,
    )

    private fun parseLoopbackRedirect(raw: String?): LoopbackRedirect? {
        if (raw.isNullOrBlank()) return null
        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http") return null
        if (uri.rawUserInfo != null) return null
        val host = uri.host?.lowercase() ?: return null
        if (host != "127.0.0.1" && host != "::1" && host != "[::1]") return null
        val port = uri.port
        if (port !in 1..65535) return null
        return LoopbackRedirect(
            scheme = scheme,
            host = host,
            port = port,
            path = uri.rawPath ?: "",
            query = uri.rawQuery,
            fragment = uri.rawFragment,
        )
    }
}
