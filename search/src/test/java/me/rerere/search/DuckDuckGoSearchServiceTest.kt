package me.rerere.search

import java.io.IOException
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DuckDuckGoSearchServiceTest {

    private val sampleHtml = """
        <html><body>
          <div class="result results_links">
            <a class="result__a" href="https://example.com/one">First Result</a>
            <a class="result__snippet">The first snippet text.</a>
          </div>
          <div class="result results_links">
            <a class="result__a" href="https://example.org/two">Second Result</a>
            <a class="result__snippet">The second snippet text.</a>
          </div>
        </body></html>
    """.trimIndent()

    @Test
    fun `parses titles urls and snippets from the html endpoint`() {
        val items = DuckDuckGoSearchService.parseResults(sampleHtml, limit = 10)

        assertEquals(2, items.size)
        assertEquals("First Result", items[0].title)
        assertEquals("https://example.com/one", items[0].url)
        assertTrue(items[0].text.contains("first snippet"))
    }

    @Test
    fun `respects the result limit`() {
        assertEquals(1, DuckDuckGoSearchService.parseResults(sampleHtml, limit = 1).size)
    }

    @Test
    fun `unwraps duckduckgo redirect urls`() {
        val wrapped = """
            <html><body><div class="result results_links">
              <a class="result__a" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fexample.com%2Freal&rut=x">T</a>
              <a class="result__snippet">S</a>
            </div></body></html>
        """.trimIndent()

        val items = DuckDuckGoSearchService.parseResults(wrapped, limit = 10)

        assertEquals("https://example.com/real", items[0].url)
    }

    @Test
    fun `empty html yields no results rather than throwing`() {
        assertEquals(0, DuckDuckGoSearchService.parseResults("", limit = 10).size)
    }

    @Test
    fun `advertises scraping so scrape_web registers`() {
        assertNotNull(
            DuckDuckGoSearchService.scrapingParameters(SearchServiceOptions.DuckDuckGoOptions()),
        )
    }

    @Test
    fun `search transport uses cancellable okhttp and classifies response`() = runBlocking {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(sampleHtml.toResponseBody("text/html".toMediaType()))
                .build()
        }.build()
        val outcome = executeDuckDuckGoSearch(client, "https://example.test/html/?q=test", "en-US,en", 10)
        val results = outcome as DdgOutcome.Results
        assertEquals(2, results.items.size)
        assertEquals("First Result", results.items.first().title)
    }

    @Test
    fun `search transport cancellation closes the stalled response connection`() = runBlocking {
        val server = ServerSocket(0)
        val requestReceived = CountDownLatch(1)
        val partialBodySent = CountDownLatch(1)
        val clientClosedConnection = CountDownLatch(1)
        val serverThread = thread(isDaemon = true, name = "ddg-stalled-server") {
            try {
                server.accept().use { socket ->
                    socket.soTimeout = 10_000
                    val input = socket.getInputStream()
                    val reader = input.bufferedReader(Charsets.ISO_8859_1)
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    requestReceived.countDown()
                    val out = socket.getOutputStream()
                    out.write(
                        ("HTTP/1.1 200 OK\r\n" +
                            "Content-Type: text/html\r\n" +
                            "Content-Length: 100000\r\n\r\n").toByteArray(),
                    )
                    out.write("<html><body>".toByteArray())
                    out.flush()
                    partialBodySent.countDown()
                    try {
                        while (reader.read() != -1) {
                            // Wait for the client to cancel and close the stalled socket.
                        }
                    } catch (_: IOException) {
                        // Socket reset is expected when OkHttp cancels the call.
                    } finally {
                        clientClosedConnection.countDown()
                    }
                }
            } catch (_: IOException) {
                // Server socket closed during teardown.
            }
        }
        val client = OkHttpClient.Builder()
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
        val url = "http://127.0.0.1:${server.localPort}/stall"
        val caught = AtomicReference<Throwable?>(null)
        // runBlocking uses a single-threaded event loop. A plain launch { } here would not
        // start while the test thread blocks in CountDownLatch.await(); dispatch the job so it
        // can enter executeDuckDuckGoSearch and issue the HTTP request before we wait on latches.
        val job = launch(Dispatchers.Default) {
            try {
                executeDuckDuckGoSearch(client, url, "en-US,en", 10)
            } catch (e: CancellationException) {
                caught.set(e)
                throw e
            }
        }
        try {
            assertTrue("server must receive the search request", requestReceived.await(5, TimeUnit.SECONDS))
            assertTrue("stalled response must start before cancellation", partialBodySent.await(5, TimeUnit.SECONDS))
            job.cancel()
            withTimeout(5_000) { job.join() }

            assertTrue("cancellation must propagate", caught.get() is CancellationException)
            assertTrue(
                "cancellation must close the stalled upstream connection",
                clientClosedConnection.await(5, TimeUnit.SECONDS),
            )
        } finally {
            job.cancel()
            runCatching { server.close() }
            serverThread.join(1_000)
        }
    }
}
