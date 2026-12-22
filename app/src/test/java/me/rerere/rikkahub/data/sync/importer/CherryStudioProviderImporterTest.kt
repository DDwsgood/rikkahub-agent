package me.rerere.rikkahub.data.sync.importer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream

class CherryStudioProviderImporterTest {
    @Test
    fun `bounded text reader enforces max bytes and decodes UTF-8`() {
        val text = "{\"hello\":\"世界\"}"
        assertEquals(text, readStreamTextBounded(ByteArrayInputStream(text.toByteArray()), 1024, "data.json"))
        assertThrows(IllegalArgumentException::class.java) {
            readStreamTextBounded(ByteArrayInputStream(ByteArray(65)), 64, "data.json")
        }
    }
}
