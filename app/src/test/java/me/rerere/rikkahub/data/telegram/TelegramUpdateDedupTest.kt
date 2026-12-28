package me.rerere.rikkahub.data.telegram

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramUpdateDedupTest {

    @Test
    fun `deduper accepts new ids once and skips duplicates`() {
        val deduper = TelegramUpdateIdDeduper()
        assertTrue(deduper.markSeen(10L))
        assertTrue(deduper.markSeen(11L))
        assertFalse(deduper.markSeen(11L))
        assertFalse(deduper.markSeen(10L))
        assertTrue(deduper.isSeen(10L))
        assertEquals(listOf(10L, 11L), deduper.snapshot())
    }

    @Test
    fun `deduper evicts oldest ids past capacity`() {
        val deduper = TelegramUpdateIdDeduper(capacity = 3)
        assertTrue(deduper.markSeen(1L))
        assertTrue(deduper.markSeen(2L))
        assertTrue(deduper.markSeen(3L))
        assertTrue(deduper.markSeen(4L))
        assertEquals(3, deduper.size)
        assertFalse(deduper.isSeen(1L))
        assertEquals(listOf(2L, 3L, 4L), deduper.snapshot())
        // An evicted old id is treated as new again (bounded memory).
        assertTrue(deduper.markSeen(1L))
        assertEquals(listOf(3L, 4L, 1L), deduper.snapshot())
    }

    @Test
    fun `deduper initial input is normalized deduplicated and capped oldest first`() {
        val deduper = TelegramUpdateIdDeduper(listOf(1L, 2L, 2L, 3L, 4L, 5L), capacity = 3)
        assertEquals(listOf(3L, 4L, 5L), deduper.snapshot())
        assertFalse(deduper.isSeen(1L))
        assertTrue(deduper.isSeen(5L))
    }

    @Test
    fun `clear empties deduper`() {
        val deduper = TelegramUpdateIdDeduper(listOf(1L, 2L))
        deduper.clear()
        assertEquals(0, deduper.size)
        assertTrue(deduper.markSeen(1L))
    }

    @Test
    fun `serialize and parse recent update ids round trip oldest to newest`() {
        val raw = serializeRecentUpdateIds(listOf(10L, 11L, 10L, 12L))
        assertEquals("11,10,12", raw)
        assertEquals(listOf(11L, 10L, 12L), parseRecentUpdateIds(raw))
    }

    @Test
    fun `parse ignores malformed fragments and applies limit keeping newest`() {
        assertEquals(emptyList<Long>(), parseRecentUpdateIds(null))
        assertEquals(emptyList<Long>(), parseRecentUpdateIds(""))
        assertEquals(
            listOf(8L, 9L),
            parseRecentUpdateIds("abc,7,8,oops,9", limit = 2),
        )
        assertEquals(emptyList<Long>(), parseRecentUpdateIds("1,2", limit = 0))
    }

    @Test
    fun `serialize caps at limit and drops blank when limit zero`() {
        assertEquals("2,3", serializeRecentUpdateIds(listOf(1L, 2L, 3L), limit = 2))
        assertEquals("", serializeRecentUpdateIds(listOf(1L), limit = 0))
        assertEquals("", serializeRecentUpdateIds(emptyList()))
    }

    @Test
    fun `duplicate update in one batch is skipped without swallowing the following new update`() {
        val deduper = TelegramUpdateIdDeduper()
        var offset = 0L
        val dispatched = mutableListOf<Long>()
        for (id in listOf(100L, 100L, 101L)) {
            offset = advanceTelegramOffset(offset, id)
            if (deduper.markSeen(id)) dispatched += id
        }
        assertEquals(listOf(100L, 101L), dispatched)
        assertEquals(102L, offset)
        assertEquals(listOf(100L, 101L), deduper.snapshot())
    }

    @Test
    fun `advanceTelegramOffset only moves forward for received update ids`() {
        assertEquals(0L, advanceTelegramOffset(0L, null))
        assertEquals(106L, advanceTelegramOffset(0L, 105L))
        assertEquals(106L, advanceTelegramOffset(106L, 105L))
        assertEquals(120L, advanceTelegramOffset(106L, 119L))
        // A duplicate update id still confirms/advances offset; dispatch dedup is separate.
        assertEquals(106L, advanceTelegramOffset(105L, 105L))
    }
}
