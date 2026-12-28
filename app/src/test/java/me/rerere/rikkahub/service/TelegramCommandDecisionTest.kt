package me.rerere.rikkahub.service

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P3-2/P3-5 P2-1 behavior checks for pure command/stop helpers: shared-MAIN_BOT /stop must not
 * cascade or claim cancellation, approval mutex cache is bounded, and long-reply document
 * delivery never duplicates a preview when the upload fails or the preview fails.
 */
class TelegramCommandDecisionTest {

    @Test
    fun `stop reply distinguishes unowned shared main bot turn from real cancellation`() {
        val unowned = buildTelegramStopCommandReply(stoppedOwned = false, cancelledBackgroundTasks = 3)
        assertTrue(unowned.contains("Nothing to stop"))
        assertTrue(unowned.contains("another client"))
        assertFalse(unowned.contains("Generation cancelled"))
        assertFalse(shouldCascadeTelegramStopToSharedChildren(stoppedOwned = false))

        val plain = buildTelegramStopCommandReply(stoppedOwned = true, cancelledBackgroundTasks = 0)
        assertTrue(plain.contains("Generation cancelled"))
        assertFalse(plain.contains("also stopped"))

        val cascade = buildTelegramStopCommandReply(stoppedOwned = true, cancelledBackgroundTasks = 1)
        assertTrue(cascade.contains("also stopped 1 background task"))
        val cascadeMany = buildTelegramStopCommandReply(stoppedOwned = true, cancelledBackgroundTasks = 2)
        assertTrue(cascadeMany.contains("also stopped 2 background tasks"))
        assertTrue(shouldCascadeTelegramStopToSharedChildren(stoppedOwned = true))
    }

    @Test
    fun `main reconnect includes main bot conversation in owner scoped stop`() {
        val main = me.rerere.rikkahub.data.bot.MAIN_BOT_CONVERSATION_ID
        val scratchpad = kotlin.uuid.Uuid.random()
        assertEquals(
            "already-on-main /main must still use owner-scoped stop (never only cancel handler)",
            main,
            telegramReconnectStopConversationId(existingConvId = main, ownedConvId = null),
        )
        assertEquals(scratchpad, telegramReconnectStopConversationId(existingConvId = scratchpad, ownedConvId = main))
        assertEquals(main, telegramReconnectStopConversationId(existingConvId = null, ownedConvId = main))
        assertTrue(telegramReconnectStopConversationId(existingConvId = null, ownedConvId = null) == null)
    }

    @Test
    fun `approval mutex cache stays bounded and only removes matching mutex`() {
        val cache = BoundedMutexCache(maxEntries = 3)
        val first = cache.forKey("a")
        assertSame(first, cache.forKey("a"))
        cache.forKey("b")
        val c = cache.forKey("c")
        assertEquals(3, cache.size())
        val d = cache.forKey("d")
        assertEquals("oldest entry must be evicted at cap", 3, cache.size())
        val currentA = cache.forKey("a")
        assertNotSame("evicted key gets a fresh mutex", first, currentA)
        assertEquals(3, cache.size())

        cache.remove("a", first)
        assertEquals("mismatched mutex removal must be ignored", 3, cache.size())
        cache.remove("a", currentA)
        assertEquals(2, cache.size())
        assertSame(c, cache.forKey("c"))
        assertSame(d, cache.forKey("d"))
    }

    @Test
    fun `approval mutex cache skips locked entries and never removes a held mutex`() = runBlocking {
        val cache = BoundedMutexCache(maxEntries = 2)
        val a = cache.forKey("a")
        val b = cache.forKey("b")
        assertTrue(a.tryLock())
        assertTrue(b.tryLock())
        val c = cache.forKey("c")
        assertEquals("all locked entries allow temporary growth", 3, cache.size())
        assertSame(a, cache.forKey("a"))
        assertSame(b, cache.forKey("b"))
        assertSame(c, cache.forKey("c"))

        cache.remove("a", a)
        assertSame("held mutex must not be removed from cache", a, cache.forKey("a"))
        a.unlock()
        b.unlock()
        cache.remove("a", a)
        assertEquals(2, cache.size())
        val freshA = cache.forKey("a")
        assertNotSame("removed idle mutex can be replaced", a, freshA)

        // With one locked key at cap, only unlocked entries are evicted.
        val cache2 = BoundedMutexCache(maxEntries = 2)
        val x = cache2.forKey("x")
        val y = cache2.forKey("y")
        assertTrue(x.tryLock())
        val z = cache2.forKey("z")
        assertEquals(2, cache2.size())
        assertSame("locked oldest entry must survive eviction", x, cache2.forKey("x"))
        assertSame(z, cache2.forKey("z"))
        assertNotSame("unlocked oldest entry was evicted", y, cache2.forKey("y"))
        val freshY = cache2.forKey("y")
        x.unlock()
        cache2.remove("x", x)
        assertSame(freshY, cache2.forKey("y"))
    }

    @Test
    fun `concurrent callbacks for same tool call share one cached mutex`() = runBlocking {
        val cache = BoundedMutexCache(maxEntries = 2)
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        coroutineScope {
            repeat(4) {
                launch(Dispatchers.Default) {
                    cache.forKey("same-tool-call").withLock {
                        val now = active.incrementAndGet()
                        maxActive.accumulateAndGet(now) { previous, current -> maxOf(previous, current) }
                        try {
                            yield()
                        } finally {
                            active.decrementAndGet()
                        }
                    }
                }
            }
        }
        assertEquals("same toolCallId callbacks must be serialized", 1, maxActive.get())
        assertSame(cache.forKey("same-tool-call"), cache.forKey("same-tool-call"))
    }

    @Test
    fun `long reply document upload failure does not send preview and allows fallback`() = runBlocking {
        var previewSent = false
        var documentAttempts = 0
        val delivered = deliverTelegramLongReplyAsDocument(
            sendDocument = {
                documentAttempts++
                throw IllegalStateException("upload failed")
            },
            sendPreview = { previewSent = true },
        )
        assertFalse(delivered)
        assertEquals(1, documentAttempts)
        assertFalse("preview must not be sent when document upload fails", previewSent)
    }

    @Test
    fun `long reply preview failure after document upload counts as delivered without fallback`() = runBlocking {
        var documentSent = false
        val delivered = deliverTelegramLongReplyAsDocument(
            sendDocument = { documentSent = true },
            sendPreview = { throw IllegalStateException("preview failed") },
        )
        assertTrue(delivered)
        assertTrue(documentSent)
    }

    @Test
    fun `long reply document and preview success returns delivered`() = runBlocking {
        val order = mutableListOf<String>()
        val delivered = deliverTelegramLongReplyAsDocument(
            sendDocument = { order += "document" },
            sendPreview = { order += "preview" },
        )
        assertTrue(delivered)
        assertEquals(listOf("document", "preview"), order)
    }

    @Test
    fun `long reply document cancellation is rethrown`() = runBlocking {
        var thrown = false
        try {
            deliverTelegramLongReplyAsDocument(
                sendDocument = { throw CancellationException("cancelled") },
                sendPreview = {},
            )
        } catch (_: CancellationException) {
            thrown = true
        }
        assertTrue("CancellationException must not be swallowed", thrown)
    }
}
