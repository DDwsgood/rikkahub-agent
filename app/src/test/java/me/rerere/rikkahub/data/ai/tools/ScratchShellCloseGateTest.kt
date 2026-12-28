package me.rerere.rikkahub.data.ai.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScratchShellCloseGateTest {

    @Test
    fun `close with no active operation closes immediately and rejects new operations`() {
        val gate = ScratchShellCloseGate()
        assertEquals(ScratchShellCloseGate.CloseResult.CLOSED_NOW, gate.requestClose())
        assertTrue(gate.isClosed)
        assertTrue(runCatching { gate.beginOperation() }.isFailure)
        assertEquals(ScratchShellCloseGate.CloseResult.ALREADY_CLOSED, gate.requestClose())
    }

    @Test
    fun `close during active command is deferred until the last operation finishes`() {
        val gate = ScratchShellCloseGate()
        gate.beginOperation()
        gate.beginOperation()

        assertEquals(ScratchShellCloseGate.CloseResult.DEFERRED, gate.requestClose())
        assertFalse("resources must stay available while a command is running", gate.isClosed)
        assertTrue("new commands must be rejected once closing starts", runCatching { gate.beginOperation() }.isFailure)

        assertFalse("first completion must not trigger deferred cleanup early", gate.endOperation())
        assertTrue("last completion must trigger deferred cleanup", gate.endOperation())
        assertTrue(gate.isClosed)
        assertEquals(ScratchShellCloseGate.CloseResult.ALREADY_CLOSED, gate.requestClose())
    }

    @Test
    fun `close requested after an operation started still lets that operation end cleanly`() {
        val gate = ScratchShellCloseGate()
        gate.beginOperation()
        assertEquals(ScratchShellCloseGate.CloseResult.DEFERRED, gate.requestClose())
        assertFalse(gate.isClosed)
        assertTrue(gate.endOperation())
        assertTrue(gate.isClosed)
    }
}
