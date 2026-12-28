package me.rerere.rikkahub.data.db.fts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FtsCorruptionClassifierTest {

    private val messageProblem = "malformed inverted index for FTS5 table main.message_fts"
    private val memoryProblem = "malformed inverted index for FTS5 table main.memory_fts"

    @Test
    fun `only message_fts corruption is repairable`() {
        assertEquals(setOf(FtsTable.MESSAGE), classifyOnlyFtsCorruption(listOf(messageProblem)))
    }

    @Test
    fun `only memory_fts corruption is repairable`() {
        assertEquals(setOf(FtsTable.MEMORY), classifyOnlyFtsCorruption(listOf(memoryProblem)))
    }

    @Test
    fun `both fts tables corruption is repairable together`() {
        assertEquals(
            setOf(FtsTable.MESSAGE, FtsTable.MEMORY),
            classifyOnlyFtsCorruption(listOf(messageProblem, memoryProblem)),
        )
    }

    @Test
    fun `ok row alongside fts corruption is accepted`() {
        assertEquals(setOf(FtsTable.MEMORY), classifyOnlyFtsCorruption(listOf("ok", memoryProblem)))
    }

    @Test
    fun `plain ok and empty checks must not trigger rebuild`() {
        assertNull(classifyOnlyFtsCorruption(listOf("ok")))
        assertNull(classifyOnlyFtsCorruption(emptyList()))
    }

    @Test
    fun `main database errors are rejected`() {
        assertNull(classifyOnlyFtsCorruption(listOf("*** in database main ***", "Page 12 is never used")))
        assertNull(classifyOnlyFtsCorruption(listOf("database disk image is malformed")))
    }

    @Test
    fun `mixed main and fts errors are rejected`() {
        assertNull(classifyOnlyFtsCorruption(listOf(messageProblem, "Page 12: btreeInitPage() returns error code 11")))
    }

    @Test
    fun `mixed ordinary index corruption and fts errors are rejected`() {
        assertNull(
            classifyOnlyFtsCorruption(
                listOf(messageProblem, "row 101 missing from index idx_probe_value"),
            )
        )
        assertNull(classifyOnlyFtsCorruption(listOf("row 101 missing from index idx_probe_value")))
        assertNull(
            classifyOnlyFtsCorruption(
                listOf(memoryProblem, "UNIQUE constraint failed: probe.value"),
            )
        )
    }

    @Test
    fun `unknown table names or suffixes are rejected`() {
        assertNull(classifyOnlyFtsCorruption(listOf("malformed inverted index for FTS5 table main.other_fts")))
        assertNull(classifyOnlyFtsCorruption(listOf("${messageProblem}_extra")))
    }

    @Test
    fun `non-corrupt validation errors are rejected`() {
        assertNull(
            classifyOnlyFtsCorruption(
                listOf("unable to validate the inverted index for FTS5 table main.message_fts: error"),
            )
        )
    }

    @Test
    fun `recovery phase wire values decode strictly`() {
        assertEquals(FtsRecoveryPhase.NONE, FtsRecoveryMarker.decodePhase("none"))
        assertEquals(FtsRecoveryPhase.RESET_AND_REBUILD, FtsRecoveryMarker.decodePhase("reset_and_rebuild"))
        assertEquals(FtsRecoveryPhase.REBUILD, FtsRecoveryMarker.decodePhase("rebuild"))
        assertNull(FtsRecoveryMarker.decodePhase("unknown"))
        assertNull(FtsRecoveryMarker.decodePhase(null))
    }
}
