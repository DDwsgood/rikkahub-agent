package me.rerere.search

import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.search.extract.ExtractMode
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
    fun `search transport is cancelled promptly while reading a stalled response`() {
        runBlocking {
        val server = ServerSocket(0)
        thread(isDaemon = true) {
            runCatching {
                server.accept().use {
                    Thread.sleep(5_000)
                }
            }
        }
        val client = OkHttpClient.Builder().readTimeout(10, java.util.concurrent.TimeUnit.SECONDS).build()
        val url = "http://127.0.0.1:${server.localPort}/stall"
        val started = System.nanoTime()
        val outcome = withTimeoutOrNull(250) {
            executeDuckDuckGoSearch(client, url, "en-US,en", 10)
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertEquals(null, outcome)
        assertTrue("cancellation took ${elapsedMs}ms", elapsedMs < 2_000)
        runCatching { server.close() }
        }
    }
}
