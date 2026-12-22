package me.rerere.rikkahub.data.ai.mcp

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import me.rerere.rikkahub.data.ai.net.GuardedDns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Behavioural regression tests for [McpOAuthDiscoveryClient]:
 * - public-HTTPS/SSRF endpoint validation;
 * - same-origin/WWW-Authenticate/resource/issuer/PKCE validation;
 * - bounded response bodies and disabled redirects.
 *
 * Synthetic OkHttp interceptors short-circuit before any DNS lookup or socket I/O.
 */
class McpOAuthDiscoveryClientTest {

    // -- requirePublicEndpoint -------------------------------------------------------------

    @Test
    fun `requirePublicEndpoint rejects malformed non-https credential-bearing and fragment urls`() {
        val rejected = listOf(
            "",
            "not a url",
            "://bad",
            "https://",
            "ftp://example.com/mcp",
            "http://example.com/mcp",
            "http://127.0.0.1/mcp",
            "https://user@example.com/mcp",
            "https://user:pass@example.com/mcp",
            "https://example.com/mcp#fragment",
        )
        for (raw in rejected) {
            val failure = runCatching { McpOAuthDiscoveryClient.requirePublicEndpoint(raw) }.exceptionOrNull()
            assertNotNull("expected reject for '$raw'", failure)
            assertTrue("expected IllegalArgumentException for '$raw', got $failure", failure is IllegalArgumentException)
            assertTrue(
                "message should mention OAuth endpoint for '$raw': ${failure?.message}",
                failure?.message.orEmpty().contains("OAuth endpoint"),
            )
        }
    }

    @Test
    fun `requirePublicEndpoint rejects loopback private metadata cgnat ula and ambiguous literals`() {
        val rejected = listOf(
            "https://localhost/mcp",
            "https://localhost./mcp",
            "https://LOCALHOST/mcp",
            "https://127.0.0.1/mcp",
            "https://127.1/mcp",
            "https://2130706433/mcp",
            "https://0x7f000001/mcp",
            "https://0177.0.0.1/mcp",
            "https://10.0.0.1/mcp",
            "https://172.16.0.1/mcp",
            "https://192.168.1.1/mcp",
            "https://169.254.169.254/latest/meta-data",
            "https://100.64.0.1/mcp",
            "https://198.18.0.1/mcp",
            "https://[::1]/mcp",
            "https://[::ffff:127.0.0.1]/mcp",
            "https://[fc00::1]/mcp",
            "https://[fe80::1]/mcp",
        )
        for (raw in rejected) {
            val failure = runCatching { McpOAuthDiscoveryClient.requirePublicEndpoint(raw) }.exceptionOrNull()
            assertNotNull("expected reject for '$raw'", failure)
            assertTrue("expected IllegalArgumentException for '$raw', got $failure", failure is IllegalArgumentException)
            assertTrue(
                "message should mention OAuth endpoint for '$raw': ${failure?.message}",
                failure?.message.orEmpty().contains("OAuth endpoint"),
            )
        }
    }

    @Test
    fun `requirePublicEndpoint accepts public https endpoints`() {
        val simple = McpOAuthDiscoveryClient.requirePublicEndpoint("https://example.com/mcp")
        assertTrue(simple.isHttps)
        assertEquals("example.com", simple.host)

        val withPortAndQuery = McpOAuthDiscoveryClient.requirePublicEndpoint("https://mcp.example.com:8443/path?x=1")
        assertTrue(withPortAndQuery.isHttps)
        assertEquals("mcp.example.com", withPortAndQuery.host)
        assertEquals(8443, withPortAndQuery.port)

        val publicIp = McpOAuthDiscoveryClient.requirePublicEndpoint("https://8.8.8.8/mcp")
        assertEquals("8.8.8.8", publicIp.host)

        val publicIpv6 = McpOAuthDiscoveryClient.requirePublicEndpoint("https://[2606:4700:4700::1111]/mcp")
        assertTrue(publicIpv6.isHttps)
        assertTrue(publicIpv6.host.contains("2606:4700:4700"))
    }

    // -- discoverProtectedResource ---------------------------------------------------------

    @Test
    fun `discoverProtectedResource rejects cross-origin resource_metadata`() = runBlocking {
        val serverUrl = "https://mcp.example.com/mcp"
        val crossOriginCandidates = listOf(
            "https://evil.example.com/.well-known/oauth-protected-resource",
            "https://mcp.example.com:8443/.well-known/oauth-protected-resource",
        )
        for (candidate in crossOriginCandidates) {
            val requested = CopyOnWriteArrayList<String>()
            val discovery = McpOAuthDiscoveryClient(
                fakeClient { request ->
                    requested += request.url.toString()
                    if (request.url.toString() == serverUrl) {
                        response(
                            request = request,
                            code = 401,
                            headers = mapOf("WWW-Authenticate" to "Bearer resource_metadata=\"$candidate\""),
                        )
                    } else {
                        response(
                            request = request,
                            code = 200,
                            body = protectedMetadataJson(serverUrl, listOf("https://auth.example.com")),
                        )
                    }
                },
            )

            requireFailure("Cross-origin resource metadata") {
                discovery.discoverProtectedResource(serverUrl)
            }
            assertEquals(
                "cross-origin resource_metadata must be rejected before fetching it ($candidate)",
                listOf(serverUrl),
                requested.toList(),
            )
        }
    }

    @Test
    fun `discoverProtectedResource rejects non-public resource_metadata candidate`() = runBlocking {
        val serverUrl = "https://mcp.example.com/mcp"
        for (candidate in listOf(
            "http://127.0.0.1:8080/.well-known/oauth-protected-resource",
            "https://169.254.169.254/latest/meta-data",
        )) {
            val requested = CopyOnWriteArrayList<String>()
            val discovery = McpOAuthDiscoveryClient(
                fakeClient { request ->
                    requested += request.url.toString()
                    if (request.url.toString() == serverUrl) {
                        response(
                            request = request,
                            code = 401,
                            headers = mapOf("WWW-Authenticate" to "Bearer resource_metadata=\"$candidate\""),
                        )
                    } else {
                        response(request, 200, protectedMetadataJson(serverUrl, listOf("https://auth.example.com")))
                    }
                },
            )
            requireFailure("Expected public HTTPS OAuth endpoint") {
                discovery.discoverProtectedResource(serverUrl)
            }
            assertEquals(listOf(serverUrl), requested.toList())
        }
    }

    @Test
    fun `discoverProtectedResource rejects mismatched or missing resource`() = runBlocking {
        val serverUrl = "https://mcp.example.com/mcp"
        val metadataUrl = "https://mcp.example.com/.well-known/oauth-protected-resource/mcp"
        for (resourceValue in listOf("https://other.example.com/mcp", null)) {
            val requested = CopyOnWriteArrayList<String>()
            val discovery = McpOAuthDiscoveryClient(
                fakeClient { request ->
                    requested += request.url.toString()
                    when (request.url.toString()) {
                        serverUrl -> response(
                            request = request,
                            code = 401,
                            headers = mapOf("WWW-Authenticate" to "Bearer resource_metadata=\"$metadataUrl\""),
                        )
                        metadataUrl -> response(
                            request = request,
                            code = 200,
                            body = protectedMetadataJson(resourceValue, listOf("https://auth.example.com")),
                        )
                        else -> response(request, 500, "")
                    }
                },
            )
            requireFailure("OAuth resource mismatch") {
                discovery.discoverProtectedResource(serverUrl)
            }
            assertEquals(listOf(serverUrl, metadataUrl), requested.toList())
        }
    }

    @Test
    fun `discoverProtectedResource rejects non-public authorization_servers`() = runBlocking {
        val serverUrl = "https://mcp.example.com/mcp"
        val metadataUrl = "https://mcp.example.com/.well-known/oauth-protected-resource/mcp"
        val badServerLists = listOf(
            listOf("http://auth.example.com"),
            listOf("https://127.0.0.1"),
            listOf("https://auth.example.com", "https://10.0.0.5"),
        )
        for (servers in badServerLists) {
            val requested = CopyOnWriteArrayList<String>()
            val discovery = McpOAuthDiscoveryClient(
                fakeClient { request ->
                    requested += request.url.toString()
                    when (request.url.toString()) {
                        serverUrl -> response(
                            request = request,
                            code = 401,
                            headers = mapOf("WWW-Authenticate" to "Bearer resource_metadata=\"$metadataUrl\""),
                        )
                        metadataUrl -> response(
                            request = request,
                            code = 200,
                            body = protectedMetadataJson(serverUrl, servers),
                        )
                        else -> response(request, 500, "")
                    }
                },
            )
            requireFailure("Expected public HTTPS OAuth endpoint") {
                discovery.discoverProtectedResource(serverUrl)
            }
            assertEquals(listOf(serverUrl, metadataUrl), requested.toList())
        }
    }

    @Test
    fun `discoverProtectedResource parses WWW-Authenticate resource_metadata and returns metadata`() = runBlocking {
        val serverUrl = "https://mcp.example.com/mcp"
        val metadataUrl = "https://mcp.example.com/.well-known/oauth-protected-resource/mcp"
        val requests = CopyOnWriteArrayList<Request>()
        val discovery = McpOAuthDiscoveryClient(
            fakeClient { request ->
                requests += request
                when (request.url.toString()) {
                    serverUrl -> response(
                        request = request,
                        code = 401,
                        headers = mapOf(
                            "WWW-Authenticate" to
                                "Bearer realm=\"mcp\", resource_metadata=\"$metadataUrl\", scope=\"files:read\"",
                        ),
                    )
                    metadataUrl -> response(
                        request = request,
                        code = 200,
                        body = protectedMetadataJson(
                            resource = serverUrl,
                            authorizationServers = listOf("https://auth.example.com", "https://auth2.example.com"),
                            scopes = listOf("mcp", "files:read"),
                        ),
                    )
                    else -> response(request, 500, "")
                }
            },
        )

        val metadata = discovery.discoverProtectedResource(serverUrl)
        assertEquals(serverUrl, metadata.resource)
        assertEquals(listOf("https://auth.example.com", "https://auth2.example.com"), metadata.authorizationServers)
        assertEquals(listOf("mcp", "files:read"), metadata.scopesSupported)
        assertEquals(listOf(serverUrl, metadataUrl), requests.map { it.url.toString() })
        assertTrue(requests[0].header("Accept").orEmpty().contains("application/json"))
        assertEquals("application/json", requests[1].header("Accept"))
    }

    @Test
    fun `probeResourceMetadataUrl ignores non-401 responses and falls back to well-known metadata`() = runBlocking {
        val serverUrl = "https://mcp.example.com/mcp"
        val ignoredCandidate = "https://mcp.example.com/should-not-be-used"
        val wellKnown = "https://mcp.example.com/.well-known/oauth-protected-resource/mcp"
        val requested = CopyOnWriteArrayList<String>()
        val discovery = McpOAuthDiscoveryClient(
            fakeClient { request ->
                val url = request.url.toString()
                requested += url
                when (url) {
                    serverUrl -> response(
                        request = request,
                        code = 200,
                        body = "{\"unused\":true}",
                        headers = mapOf("WWW-Authenticate" to "Bearer resource_metadata=\"$ignoredCandidate\""),
                    )
                    wellKnown -> response(
                        request = request,
                        code = 200,
                        body = protectedMetadataJson(serverUrl, listOf("https://auth.example.com")),
                    )
                    ignoredCandidate -> response(
                        request = request,
                        code = 200,
                        body = protectedMetadataJson(serverUrl, listOf("https://evil.example.com")),
                    )
                    else -> response(request, 500, "")
                }
            },
        )

        val metadata = discovery.discoverProtectedResource(serverUrl)
        assertEquals(listOf("https://auth.example.com"), metadata.authorizationServers)
        assertEquals(listOf(serverUrl, wellKnown), requested.toList())
        assertFalse(requested.contains(ignoredCandidate))
    }

    // -- discoverAuthorizationServer -------------------------------------------------------

    @Test
    fun `discoverAuthorizationServer rejects issuer mismatch`() = runBlocking {
        val issuer = "https://auth.example.com"
        for (metadataIssuer in listOf("https://auth.example.com/", "https://evil.example.com")) {
            val requested = CopyOnWriteArrayList<String>()
            val discovery = McpOAuthDiscoveryClient(
                fakeClient { request ->
                    requested += request.url.toString()
                    response(
                        request = request,
                        code = 200,
                        body = authorizationServerMetadataJson(issuer = metadataIssuer),
                    )
                },
            )
            requireFailure("OAuth issuer mismatch") {
                discovery.discoverAuthorizationServer(issuer)
            }
            assertEquals(listOf("https://auth.example.com/.well-known/oauth-authorization-server"), requested.toList())
        }
    }

    @Test
    fun `discoverAuthorizationServer requires PKCE S256 support`() = runBlocking {
        val issuer = "https://auth.example.com"
        for (methods in listOf(null, listOf("plain"), listOf("s256"))) {
            val discovery = McpOAuthDiscoveryClient(
                fakeClient { request ->
                    response(
                        request = request,
                        code = 200,
                        body = authorizationServerMetadataJson(issuer = issuer, pkceMethods = methods),
                    )
                },
            )
            requireFailure("PKCE S256 required") {
                discovery.discoverAuthorizationServer(issuer)
            }
        }
    }

    @Test
    fun `discoverAuthorizationServer rejects non-public authorization token and registration endpoints`() = runBlocking {
        val issuer = "https://auth.example.com"
        val invalidMetadata = listOf(
            authorizationServerMetadataJson(
                issuer = issuer,
                authorizationEndpoint = "http://auth.example.com/authorize",
            ),
            authorizationServerMetadataJson(
                issuer = issuer,
                authorizationEndpoint = "https://127.0.0.1/authorize",
            ),
            authorizationServerMetadataJson(
                issuer = issuer,
                tokenEndpoint = "http://auth.example.com/token",
            ),
            authorizationServerMetadataJson(
                issuer = issuer,
                tokenEndpoint = "https://10.0.0.1/token",
            ),
            authorizationServerMetadataJson(
                issuer = issuer,
                registrationEndpoint = "http://auth.example.com/register",
            ),
            authorizationServerMetadataJson(
                issuer = issuer,
                registrationEndpoint = "https://169.254.169.254/register",
            ),
        )
        for (body in invalidMetadata) {
            val discovery = McpOAuthDiscoveryClient(
                fakeClient { request -> response(request, 200, body) },
            )
            requireFailure("Expected public HTTPS OAuth endpoint") {
                discovery.discoverAuthorizationServer(issuer)
            }
        }
    }

    @Test
    fun `discoverAuthorizationServer parses metadata and falls back across well-known urls`() = runBlocking {
        val issuer = "https://auth.example.com/tenant1"
        val first = "https://auth.example.com/.well-known/oauth-authorization-server/tenant1"
        val second = "https://auth.example.com/.well-known/openid-configuration/tenant1"
        val requested = CopyOnWriteArrayList<String>()
        val discovery = McpOAuthDiscoveryClient(
            fakeClient { request ->
                val url = request.url.toString()
                requested += url
                when (url) {
                    first -> response(request, 404, "")
                    second -> response(
                        request = request,
                        code = 200,
                        body = authorizationServerMetadataJson(
                            issuer = issuer,
                            registrationEndpoint = "https://auth.example.com/register",
                            pkceMethods = listOf("S256"),
                            scopes = listOf("mcp", "files:read"),
                        ),
                    )
                    else -> response(request, 500, "")
                }
            },
        )

        val metadata = discovery.discoverAuthorizationServer(issuer)
        assertEquals(issuer, metadata.issuer)
        assertEquals("https://auth.example.com/authorize", metadata.authorizationEndpoint)
        assertEquals("https://auth.example.com/token", metadata.tokenEndpoint)
        assertEquals("https://auth.example.com/register", metadata.registrationEndpoint)
        assertEquals(listOf("S256"), metadata.codeChallengeMethodsSupported)
        assertEquals(listOf("mcp", "files:read"), metadata.scopesSupported)
        assertEquals(listOf(first, second), requested.toList())
    }

    // -- response size cap / redirects -----------------------------------------------------

    @Test
    fun `discoverProtectedResource rejects responses larger than one mebibyte`() = runBlocking {
        val serverUrl = "https://mcp.example.com/mcp"
        val hugeBody = withJsonPadding(
            protectedMetadataJson(serverUrl, listOf("https://auth.example.com")),
            1024 * 1024,
        )
        val requested = CopyOnWriteArrayList<String>()
        val discovery = McpOAuthDiscoveryClient(
            fakeClient { request ->
                requested += request.url.toString()
                if (request.url.toString() == serverUrl) {
                    response(request, 404, "")
                } else {
                    response(request, 200, hugeBody)
                }
            },
        )
        requireFailure("无法发现受保护资源元数据") {
            discovery.discoverProtectedResource(serverUrl)
        }
        // 1 probe + the two well-known candidates; each oversized body is rejected and the
        // discovery falls through to the next candidate before failing.
        assertEquals(3, requested.size)
    }

    @Test
    fun `discoverAuthorizationServer rejects responses larger than one mebibyte`() = runBlocking {
        val issuer = "https://auth.example.com"
        val hugeBody = withJsonPadding(
            authorizationServerMetadataJson(issuer = issuer),
            1024 * 1024,
        )
        val requested = CopyOnWriteArrayList<String>()
        val discovery = McpOAuthDiscoveryClient(
            fakeClient { request ->
                requested += request.url.toString()
                response(request, 200, hugeBody)
            },
        )
        requireFailure("无法发现授权服务器元数据") {
            discovery.discoverAuthorizationServer(issuer)
        }
        assertEquals(2, requested.size)
    }

    @Test
    fun `302 responses fail discovery and never request the redirect target`() = runBlocking {
        val requested = CopyOnWriteArrayList<String>()
        val discovery = McpOAuthDiscoveryClient(
            fakeClient { request ->
                requested += request.url.toString()
                response(
                    request = request,
                    code = 302,
                    headers = mapOf("Location" to "https://redirect.example.com/next"),
                )
            },
        )

        requireFailure("无法发现受保护资源元数据") {
            discovery.discoverProtectedResource("https://mcp.example.com/mcp")
        }
        assertEquals(
            listOf(
                "https://mcp.example.com/mcp",
                "https://mcp.example.com/.well-known/oauth-protected-resource/mcp",
                "https://mcp.example.com/.well-known/oauth-protected-resource",
            ),
            requested.toList(),
        )
    }

    @Test
    fun `constructed client disables redirects and keeps egress guard despite permissive base client`() {
        val base = OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
        val discovery = McpOAuthDiscoveryClient(base)

        val field = McpOAuthDiscoveryClient::class.java.getDeclaredField("httpClient")
        field.isAccessible = true
        val client = field.get(discovery) as OkHttpClient
        assertFalse("redirects must be disabled", client.followRedirects)
        assertFalse("SSL redirects must be disabled", client.followSslRedirects)
        assertTrue("discovery client must keep the egress DNS guard", client.dns is GuardedDns)
        assertEquals(30_000, client.callTimeoutMillis)
    }
}

private fun fakeClient(responder: (Request) -> Response): OkHttpClient =
    OkHttpClient.Builder()
        .addInterceptor { chain -> responder(chain.request()) }
        .build()

private fun response(
    request: Request,
    code: Int,
    body: String = "",
    headers: Map<String, String> = emptyMap(),
): Response = Response.Builder()
    .request(request)
    .protocol(Protocol.HTTP_1_1)
    .code(code)
    .message(
        when (code) {
            200 -> "OK"
            302 -> "Found"
            401 -> "Unauthorized"
            404 -> "Not Found"
            else -> "Error"
        },
    )
    .apply { headers.forEach { (name, value) -> header(name, value) } }
    .body(body.toResponseBody("application/json".toMediaType()))
    .build()

private fun protectedMetadataJson(
    resource: String?,
    authorizationServers: List<String>,
    scopes: List<String>? = listOf("mcp"),
): String = buildJsonObject {
    if (resource != null) put("resource", JsonPrimitive(resource))
    put("authorization_servers", JsonArray(authorizationServers.map { JsonPrimitive(it) }))
    if (scopes != null) put("scopes_supported", JsonArray(scopes.map { JsonPrimitive(it) }))
}.toString()

private fun authorizationServerMetadataJson(
    issuer: String,
    authorizationEndpoint: String? = "https://auth.example.com/authorize",
    tokenEndpoint: String? = "https://auth.example.com/token",
    registrationEndpoint: String? = "https://auth.example.com/register",
    pkceMethods: List<String>? = listOf("S256"),
    scopes: List<String>? = listOf("mcp"),
): String = buildJsonObject {
    put("issuer", JsonPrimitive(issuer))
    if (authorizationEndpoint != null) put("authorization_endpoint", JsonPrimitive(authorizationEndpoint))
    if (tokenEndpoint != null) put("token_endpoint", JsonPrimitive(tokenEndpoint))
    if (registrationEndpoint != null) put("registration_endpoint", JsonPrimitive(registrationEndpoint))
    if (pkceMethods != null) {
        put("code_challenge_methods_supported", JsonArray(pkceMethods.map { JsonPrimitive(it) }))
    }
    if (scopes != null) put("scopes_supported", JsonArray(scopes.map { JsonPrimitive(it) }))
}.toString()

private fun withJsonPadding(json: String, paddingLength: Int): String {
    require(json.endsWith("}"))
    return json.dropLast(1) + ",\"padding\":\"" + "x".repeat(paddingLength) + "\"}"
}

private suspend fun requireFailure(expectedMessage: String, block: suspend () -> Unit) {
    val failure = runCatching { block() }.exceptionOrNull()
        ?: throw AssertionError("expected failure containing '$expectedMessage'")
    assertTrue(
        "expected message containing '$expectedMessage', got: ${failure.message}",
        failure.message.orEmpty().contains(expectedMessage),
    )
}
