package me.rerere.rikkahub.data.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class BoundedTextTest {
    @Test
    fun `short reads continue until EOF or cap and only incomplete trailing bytes are ignored`() {
        val stream = object : ByteArrayInputStream("中".repeat(22_000).toByteArray()) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(7, len))
        }
        val (bytes, truncated) = readBoundedBytes(stream, 65_536)
        assertTrue(truncated)
        assertEquals("中".repeat(65_536 / 3), decodeBoundedUtf8(bytes, truncated))
        assertNull(decodeBoundedUtf8(bytes, false))
        assertNull(decodeBoundedUtf8(byteArrayOf(-1, 65), true))
        val (exact, clipped) = readBoundedBytes("中".byteInputStream(), 3)
        assertFalse(clipped)
        assertEquals("中", decodeBoundedUtf8(exact, clipped))
    }
}
