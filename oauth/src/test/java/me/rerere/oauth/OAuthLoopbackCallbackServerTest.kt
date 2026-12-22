package me.rerere.oauth

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import kotlin.time.Duration.Companion.seconds

class OAuthLoopbackCallbackServerTest {
    private val httpClient = OkHttpClient()

    @Test
    fun `callback is delivered only to matching state`() = runBlocking {
        val server = OAuthLoopbackCallbackServer()
        val session = server.openSession("expected-state")
        try {
            execute("${session.redirectUri}?code=wrong-code&state=wrong-state").use { response ->
                assertEquals(400, response.code)
            }

            val callbackAndClose = async(Dispatchers.IO) {
                session.awaitCallback(2.seconds).also { session.close() }
            }
            withContext(Dispatchers.IO) {
                execute("${session.redirectUri}?code=auth-code&state=expected-state").use { response ->
                    assertEquals(200, response.code)
                    assertTrue(response.body.string().contains("Authorization complete"))
                }
            }

            val callback = callbackAndClose.await()
            assertEquals("auth-code", callback?.code)
            assertEquals("expected-state", callback?.state)
            assertFalse(callback?.error != null)
        } finally {
            session.close()
        }
    }

    @Test
    fun `preferred callback port is reused when free and falls back to an ephemeral port when occupied`() = runBlocking {
        val server = OAuthLoopbackCallbackServer()
        val first = server.openSession("first-state")
        val preferredPort = URI(first.redirectUri).port
        first.close()

        val second = server.openSession("second-state", preferredPort)
        try {
            assertEquals(preferredPort, URI(second.redirectUri).port)
        } finally {
            second.close()
        }

        ServerSocket(preferredPort, 50, InetAddress.getByName("127.0.0.1")).use {
            val third = server.openSession("third-state", preferredPort)
            try {
                val resolved = URI(third.redirectUri)
                assertNotEquals(preferredPort, resolved.port)
                assertTrue(resolved.port in 1..65535)
            } finally {
                third.close()
            }
        }
    }

    private fun execute(url: String) = httpClient.newCall(
        Request.Builder()
            .url(url)
            .build()
    ).execute()
}
