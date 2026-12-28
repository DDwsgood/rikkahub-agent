package me.rerere.rikkahub.service

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SanitizeAttachmentFilenameTest {

    // ---- normal filename ----

    @Test
    fun `normal filename passes through unchanged`() {
        assertEquals("Invoice.pdf", sanitizeAttachmentFilename("Invoice.pdf", "abc123", "pdf"))
    }

    @Test
    fun `filename with spaces is preserved`() {
        assertEquals("Invoice March 2026.pdf", sanitizeAttachmentFilename("Invoice March 2026.pdf", "abc123", "pdf"))
    }

    // ---- path traversal ----

    @Test
    fun `path separators stripped — only basename kept`() {
        assertEquals("passwd", sanitizeAttachmentFilename("../../etc/passwd", "abc123", "bin"))
    }

    @Test
    fun `windows path separators stripped`() {
        assertEquals("secret.txt", sanitizeAttachmentFilename("..\\..\\secret.txt", "abc123", "txt"))
    }

    @Test
    fun `absolute unix path — only last component`() {
        assertEquals("shadow", sanitizeAttachmentFilename("/etc/shadow", "abc123", "bin"))
    }

    // ---- leading dots ----

    @Test
    fun `leading dots stripped`() {
        val result = sanitizeAttachmentFilename(".hidden", "abc123", "txt")
        assertFalse("Result should not start with dot: $result", result.startsWith('.'))
        assertEquals("hidden", result)
    }

    @Test
    fun `leading dots stripped from traversal component`() {
        val result = sanitizeAttachmentFilename("../../.bashrc", "abc123", "txt")
        // After stripping separators we get ".bashrc", then strip leading dot -> "bashrc"
        assertEquals("bashrc", result)
    }

    // ---- control characters ----

    @Test
    fun `ASCII control characters 0x00 through 0x1F are stripped`() {
        val controls = (0..0x1F).joinToString("") { it.toChar().toString() }
        val result = sanitizeAttachmentFilename("pre${controls}post.txt", "abc123", "txt")
        assertEquals("prepost.txt", result)
        assertTrue(result.none { it.code in 0..0x1F })
    }

    @Test
    fun `newline tab and null byte are removed`() {
        val withControls = "line1" + 0x0A.toChar() + "line2" + 0x09.toChar() + "col" + '\u0000' + ".pdf"
        val result = sanitizeAttachmentFilename(withControls, "abc123", "pdf")
        assertEquals("line1line2col.pdf", result)
        assertFalse(result.contains('\u0000'))
        assertFalse(result.contains(0x0A.toChar()))
        assertFalse(result.contains(0x09.toChar()))
    }

    @Test
    fun `null byte and unicode names are preserved apart from the removed controls`() {
        val withNull = "evil\u0000.pdf"
        assertEquals("evil.pdf", sanitizeAttachmentFilename(withNull, "abc123", "pdf"))

        val unicode = "报告-2026_日本語_😀.pdf"
        assertEquals(unicode, sanitizeAttachmentFilename(unicode, "abc123", "pdf"))
    }

    // ---- empty / blank after sanitization — fallback ----

    @Test
    fun `null raw name uses fallback with fileId suffix`() {
        val result = sanitizeAttachmentFilename(null, "ABCDEFGH", "ogg")
        assertTrue("Fallback should end with .ogg: $result", result.endsWith(".ogg"))
        assertTrue("Fallback should contain file_id suffix: $result", result.endsWith("-ABCDEFGH.ogg"))
        assertTrue("Fallback should start with tg-: $result", result.startsWith("tg-"))
    }

    @Test
    fun `fallback uses the last eight characters of the file id`() {
        val result = sanitizeAttachmentFilename("...", "ABCDEFGHIJ", "bin")
        assertTrue("Fallback should end with .bin: $result", result.endsWith(".bin"))
        assertTrue("Fallback should use file_id last 8 chars: $result", result.endsWith("-CDEFGHIJ.bin"))
    }

    @Test
    fun `blank raw name uses fallback`() {
        val result = sanitizeAttachmentFilename("   ", "XYZABC12", "mp4")
        assertTrue(result.endsWith(".mp4"))
        assertTrue(result.endsWith("-XYZABC12.mp4"))
    }

    // ---- very long names truncated ----

    @Test
    fun `name longer than 200 chars is truncated`() {
        val longBase = "a".repeat(250)
        val raw = "$longBase.pdf"
        val result = sanitizeAttachmentFilename(raw, "abc123", "pdf")
        assertTrue("Result length ${result.length} should be <= 200", result.length <= 200)
        assertTrue("Extension preserved", result.endsWith(".pdf"))
    }

    @Test
    fun `name exactly 200 chars is not truncated`() {
        // 196 chars + ".pdf" = 200 exactly
        val raw = "a".repeat(196) + ".pdf"
        assertEquals(200, raw.length)
        val result = sanitizeAttachmentFilename(raw, "abc123", "pdf")
        assertEquals(200, result.length)
        assertEquals(raw, result)
    }

    @Test
    fun `very long name with no extension is truncated to 200`() {
        val raw = "a".repeat(300)
        val result = sanitizeAttachmentFilename(raw, "abc123", "bin")
        assertEquals(200, result.length)
        assertEquals("a".repeat(200), result)
    }

    @Test
    fun `very long extension is preserved while the base is truncated to the cap`() {
        val longExtension = "x".repeat(195)
        val raw = "a".repeat(10) + "." + longExtension
        val result = sanitizeAttachmentFilename(raw, "abc123", "bin")
        assertEquals(200, result.length)
        assertTrue(result.endsWith(".$longExtension"))
        assertEquals("aaaa", result.substringBeforeLast('.'))
    }

    @Test
    fun `extensions of 200 201 and 500 chars truncate safely without throwing`() {
        for (extLen in listOf(200, 201, 500)) {
            val raw = "a." + "x".repeat(extLen)
            val result = sanitizeAttachmentFilename(raw, "abc123", "bin")
            assertTrue("ext=$extLen result length=${result.length}", result.length <= 200)
            assertTrue("ext=$extLen result must not be empty", result.isNotEmpty())
            assertFalse("ext=$extLen result must not be hidden", result.startsWith('.'))
            assertFalse("ext=$extLen result must not end with high surrogate", result.last().isHighSurrogate())
        }
    }

    @Test
    fun `extension of 199 chars still preserves extension with one char base`() {
        val raw = "ab." + "x".repeat(198)
        val result = sanitizeAttachmentFilename(raw, "abc123", "bin")
        assertEquals(200, result.length)
        assertTrue(result.startsWith("a."))
        assertEquals("a", result.substringBeforeLast('.'))
    }

    @Test
    fun `name with only dots or no base falls back safely`() {
        val longNoDot = "." + "x".repeat(300)
        assertEquals("x".repeat(200), sanitizeAttachmentFilename(longNoDot, "abc123", "bin"))

        val onlyDots = sanitizeAttachmentFilename("...", "ABCDEFGH", "txt")
        assertTrue(onlyDots.startsWith("tg-"))
        assertTrue(onlyDots.endsWith("-ABCDEFGH.txt"))
    }

    @Test
    fun `truncation never splits a surrogate pair at the filename boundary`() {
        val raw = "a" + "😀".repeat(120)
        val result = sanitizeAttachmentFilename(raw, "abc123", "bin")
        assertTrue("UTF-8 byte budget exceeded: ${result.toByteArray().size}", result.toByteArray().size <= 200)
        assertFalse("must not leave an orphan high surrogate", result.last().isHighSurrogate())
        assertEquals("a" + "😀".repeat(49), result)
    }

    @Test
    fun `CJK filenames are truncated by UTF-8 byte budget and preserve extension`() {
        val withExt = "报".repeat(100) + ".pdf"
        val result = sanitizeAttachmentFilename(withExt, "abc123", "pdf")
        assertTrue("UTF-8 byte budget exceeded: ${result.toByteArray().size}", result.toByteArray().size <= 200)
        assertTrue("Extension preserved", result.endsWith(".pdf"))
        assertEquals("报".repeat(65) + ".pdf", result)

        val noExt = "报".repeat(100)
        val noExtResult = sanitizeAttachmentFilename(noExt, "abc123", "bin")
        assertTrue(noExtResult.toByteArray().size <= 200)
        assertEquals("报".repeat(66), noExtResult)
    }

    @Test
    fun `emoji filenames are truncated by UTF-8 byte budget and preserve extension`() {
        val raw = "😀".repeat(80) + ".pdf"
        val result = sanitizeAttachmentFilename(raw, "abc123", "pdf")
        assertTrue("UTF-8 byte budget exceeded: ${result.toByteArray().size}", result.toByteArray().size <= 200)
        assertTrue(result.endsWith(".pdf"))
        assertEquals("😀".repeat(49) + ".pdf", result)
        assertFalse(result.last().isHighSurrogate())
    }

    @Test
    fun `emoji base with near-cap extension falls back without leading dot`() {
        val raw = "😀." + "x".repeat(198)
        val result = sanitizeAttachmentFilename(raw, "abc123", "bin")
        assertTrue(result.length <= 200)
        assertFalse(result.startsWith('.'))
        assertFalse(result.last().isHighSurrogate())
    }

    @Test
    fun `DEL 0x7F is stripped as a control character`() {
        assertEquals("prepost.txt", sanitizeAttachmentFilename("pre\u007Fpost.txt", "abc123", "txt"))
        assertTrue(sanitizeAttachmentFilename("a\u007F.\u007Ft", "abc123", "txt").none { it.code == 0x7F })
    }

    // ---- uniqueFile ----

    @Test
    fun `uniqueFile returns preferred name when unused and appends timestamp on collision`() {
        val dir = Files.createTempDirectory("telegram-unique-file-test").toFile()
        try {
            val preferred = uniqueFile(dir, "photo.jpg")
            assertEquals(File(dir, "photo.jpg"), preferred)
            assertFalse(preferred.exists())
            preferred.writeText("first")

            val collision = uniqueFile(dir, "photo.jpg")
            assertTrue("expected timestamp suffix: ${collision.name}", collision.name.startsWith("photo-"))
            assertTrue(collision.name.endsWith(".jpg"))
            assertTrue(collision.name != preferred.name)
            assertEquals(dir, collision.parentFile)

            val noExt = File(dir, "README").apply { writeText("already here") }
            val noExtCollision = uniqueFile(dir, "README")
            assertTrue("expected timestamp suffix: ${noExtCollision.name}", noExtCollision.name.startsWith("README-"))
            assertFalse(noExtCollision.name.contains('.'))
            assertEquals(dir, noExtCollision.parentFile)
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---- pruneInbox ----

    @Test
    fun `uniqueFile collision suffix keeps timestamped name within 255 UTF-8 bytes`() {
        val dir = Files.createTempDirectory("telegram-unique-long-test").toFile()
        try {
            val preferred = sanitizeAttachmentFilename("报".repeat(100) + ".pdf", "abc123", "pdf")
            assertTrue(preferred.toByteArray().size <= 200)
            val existing = File(dir, preferred).apply { writeText("first") }
            assertTrue(existing.exists())

            val collision = uniqueFile(dir, preferred)
            assertTrue(
                "collision name exceeds 255 bytes: ${collision.name.toByteArray().size}",
                collision.name.toByteArray().size <= 255,
            )
            assertTrue(collision.name.endsWith(".pdf"))
            assertTrue(collision.name != preferred)
            assertEquals(dir, collision.parentFile)

            // Direct uniqueFile callers with a very long base are also bounded.
            val noExtCollision = File(dir, "a".repeat(250)).apply { writeText("long") }
            val renamed = uniqueFile(dir, noExtCollision.name)
            assertTrue(renamed.name.toByteArray().size <= 255)
            assertTrue(renamed.name.startsWith("a"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `uniqueFile caps very long extensions and preserves normal extensions`() {
        val dir = Files.createTempDirectory("telegram-unique-ext-test").toFile()
        try {
            val longExtension = "b".repeat(300)
            val preferred = "a.$longExtension"
            val first = uniqueFile(dir, preferred)
            assertTrue(
                "first bounded name exceeds 255 bytes: ${first.name.toByteArray().size}",
                first.name.toByteArray().size <= 255,
            )
            assertTrue(first.name.startsWith("a."))
            val cappedExtension = first.name.substringAfterLast('.')
            assertTrue("extension must be capped: ${cappedExtension.length}", cappedExtension.length <= 32)
            assertTrue(first.name.endsWith(".$cappedExtension"))
            first.writeText("first")
            assertTrue(first.exists())

            val collision = uniqueFile(dir, preferred)
            assertTrue(
                "collision name exceeds 255 bytes: ${collision.name.toByteArray().size}",
                collision.name.toByteArray().size <= 255,
            )
            assertTrue(collision.name != first.name)
            assertTrue(collision.name.startsWith("a-"))
            assertTrue(collision.name.endsWith(".$cappedExtension"))

            val emoji = uniqueFile(dir, "x." + "😀".repeat(100))
            assertTrue(emoji.name.toByteArray().size <= 255)
            assertFalse(emoji.name.last().isHighSurrogate())
            assertFalse(emoji.name.contains('\uFFFD'))

            val normalExisting = File(dir, "photo.jpg").apply { writeText("normal") }
            assertTrue(normalExisting.exists())
            val normalCollision = uniqueFile(dir, "photo.jpg")
            assertTrue(normalCollision.name.startsWith("photo-"))
            assertTrue(normalCollision.name.endsWith(".jpg"))
            assertTrue(normalCollision.name.toByteArray().size <= 255)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `leading whitespace or control characters cannot bypass hidden-file stripping`() {
        assertEquals("hidden", sanitizeAttachmentFilename(" .hidden", "abc123", "bin"))
        assertEquals("hidden", sanitizeAttachmentFilename("\u0001.hidden", "abc123", "bin"))
        assertEquals("x", sanitizeAttachmentFilename(".. .x", "abc123", "bin"))
    }

    @Test
    fun `fallback extension and file path extension are sanitized and bounded`() {
        val rawExt = "p/df\u0001" + "x".repeat(40)
        val fallback = sanitizeAttachmentFilename(null, "ABCDEFGH", rawExt)
        assertTrue("fallback length=${fallback.length}", fallback.length <= 200)
        assertFalse(fallback.contains('/'))
        assertFalse(fallback.contains('\u0001'))
        assertTrue(Regex("""\.[A-Za-z0-9]{1,16}$""").containsMatchIn(fallback))

        assertEquals("bin", safeTelegramFileExtension("documents/file", "bin"))
        assertEquals("jpg", safeTelegramFileExtension("photos/photo", "jpg"))
        assertEquals("pdf", safeTelegramFileExtension("documents/a.pdf", "bin"))
        val longExt = safeTelegramFileExtension("documents/a." + "x".repeat(100), "bin")
        assertEquals(16, longExt.length)
        assertTrue(longExt.all { it.isLetterOrDigit() })
    }

    @Test
    fun `pruneInbox removes files older than 24 hours and keeps fresh files and directories`() {
        val dir = Files.createTempDirectory("telegram-inbox-prune-test").toFile()
        try {
            val old = File(dir, "old.txt").apply { writeText("old") }
            val fresh = File(dir, "fresh.txt").apply { writeText("fresh") }
            val nested = File(dir, "nested").apply { mkdirs() }
            val now = System.currentTimeMillis()
            assertTrue(old.setLastModified(now - 25L * 60 * 60 * 1000))
            assertTrue(fresh.setLastModified(now))

            pruneInbox(dir)

            assertFalse("files older than 24h must be pruned", old.exists())
            assertTrue("fresh files must be kept", fresh.isFile)
            assertTrue("directories are not files and must be left alone", nested.isDirectory)
        } finally {
            dir.deleteRecursively()
        }
    }
}
