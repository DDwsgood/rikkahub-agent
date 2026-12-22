package me.rerere.rikkahub.data.sync.webdav

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files

/**
 * Coverage for WebDAV response/body bounds, download cleanup, displayName sanitization and
 * href-based resource path resolution. A malicious/misbehaving server fully controls PROPFIND
 * <displayname> text; stripping path separators here still protects UI labels and any local
 * file naming that uses displayName, while restore/delete derive their request path from the
 * decoded href relative to the configured collection.
 */
class WebDavClientTest {

    @Test
    fun `strips parent-directory traversal segments from displayname`() {
        val sanitized = sanitizeWebDavDisplayName("backup_../../../../data/data/evil/databases/rikka_hub.db.zip")
        assertEquals("rikka_hub.db.zip", sanitized)
        assertTrue(!sanitized.contains("/"))
        assertTrue(!sanitized.contains(".."))
    }

    @Test
    fun `strips backslash traversal segments from displayname`() {
        assertEquals("evil.zip", sanitizeWebDavDisplayName("backup_..\\..\\evil.zip"))
    }

    @Test
    fun `leaves an ordinary backup filename untouched`() {
        assertEquals("backup_20260803_120000.zip", sanitizeWebDavDisplayName("backup_20260803_120000.zip"))
    }

    @Test
    fun `a displayname that is only a traversal segment sanitizes to blank`() {
        assertEquals("", sanitizeWebDavDisplayName(".."))
    }

    @Test
    fun `a bare current-directory displayname sanitizes to blank`() {
        assertEquals("", sanitizeWebDavDisplayName("."))
    }

    @Test
    fun `a blank displayname sanitizes to blank`() {
        assertEquals("", sanitizeWebDavDisplayName(""))
    }

    @Test
    fun `path segment validation rejects raw and percent-encoded traversal`() {
        assertThrows(IllegalArgumentException::class.java) { validateWebDavPathSegment("..") }
        assertThrows(IllegalArgumentException::class.java) { validateWebDavPathSegment(".") }
        assertThrows(IllegalArgumentException::class.java) { validateWebDavPathSegment("%2e%2e%2fetc") }
        // Ordinary names containing dots are still valid.
        validateWebDavPathSegment("backup_2026..zip")
    }

    @Test
    fun `path segments are URL encoded for WebDAV requests`() {
        assertEquals("My%20File.zip", "My File.zip".encodeWebDavSegment())
        assertEquals("a%2Bb", "a+b".encodeWebDavSegment())
    }

    @Test
    fun `basic auth over plaintext http is rejected while https and credential-less http are allowed`() {
        assertThrows(IllegalArgumentException::class.java) {
            requireSecureWebDavAuth("http://dav.example.com", "alice", "secret")
        }
        assertThrows(IllegalArgumentException::class.java) {
            requireSecureWebDavAuth("http://dav.example.com", "", "token-as-password")
        }
        requireSecureWebDavAuth("https://dav.example.com", "alice", "secret")
        requireSecureWebDavAuth("http://dav.example.com", "", "")
    }

    @Test
    fun `self collection detection matches by path rather than list position`() {
        val self = WebDavResourceInfo(
            href = "/dav/backups/",
            displayName = "backups",
            contentLength = 0,
            contentType = "http",
            lastModified = null,
            isCollection = true,
        )
        val childDir = self.copy(href = "/dav/backups/sub/", displayName = "sub")
        val file = self.copy(href = "/dav/backups/a.zip", displayName = "a.zip", isCollection = false)
        assertTrue(isWebDavSelfCollection(self, "https://example.com/dav/backups"))
        assertFalse(isWebDavSelfCollection(childDir, "https://example.com/dav/backups"))
        assertFalse(isWebDavSelfCollection(file, "https://example.com/dav/backups"))
    }

    @Test
    fun `bounded WebDAV response reads reject oversized bodies with a clear label`() {
        val payload = ByteArray(64) { it.toByte() }
        assertEquals(
            64,
            readBoundedWebDavBytes(ByteArrayInputStream(payload), maxBytes = 64, label = "PROPFIND XML").size,
        )
        val error = assertThrows(IllegalStateException::class.java) {
            readBoundedWebDavBytes(ByteArrayInputStream(payload), maxBytes = 63, label = "PROPFIND XML")
        }
        assertTrue(error.message.orEmpty().contains("PROPFIND XML"))
        assertTrue(error.message.orEmpty().contains("63"))
    }

    @Test
    fun `WebDAV download helper enforces byte cap and cleans temp file on failure`() {
        val dir = Files.createTempDirectory("webdav-download-test").toFile()
        try {
            val target = File(dir, "restore.zip")
            target.writeBytes(byteArrayOf(9, 8, 7))
            assertThrows(IllegalStateException::class.java) {
                writeWebDavDownloadToFile(
                    input = ByteArrayInputStream(ByteArray(128)),
                    targetFile = target,
                    maxBytes = 64,
                )
            }
            assertArrayEquals(
                "failed download must leave the existing target untouched",
                byteArrayOf(9, 8, 7),
                target.readBytes(),
            )
            assertEquals(
                "failed download must clean its temporary file",
                listOf("restore.zip"),
                dir.list()!!.sorted(),
            )

            val payload = ByteArray(64) { it.toByte() }
            assertEquals(64L, writeWebDavDownloadToFile(ByteArrayInputStream(payload), target, maxBytes = 64))
            assertArrayEquals(payload, target.readBytes())
            assertEquals(listOf("restore.zip"), dir.list()!!.sorted())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `resource path is parsed and decoded reliably from href`() {
        val collection = "https://dav.example.com/base/rikkahub%20backups"
        assertEquals(
            "backup_2026 space.zip",
            webDavResourcePathFromHref(
                "https://dav.example.com/base/rikkahub%20backups/backup_2026%20space.zip",
                collection,
            ),
        )
        assertEquals(
            "backup_2026 space.zip",
            webDavResourcePathFromHref(
                "/base/rikkahub%20backups/backup_2026%20space.zip",
                collection,
            ),
        )
        assertEquals(
            "backup_2026 space.zip",
            webDavResourcePathFromHref("backup_2026%20space.zip", collection),
        )
        assertEquals(
            "backup_2026 space.zip",
            webDavResourcePathFromHref(
                "https://dav.example.com/base/rikkahub%20backups/backup_2026 space.zip",
                collection,
            ),
        )
        assertEquals(
            "backup+a.zip",
            webDavResourcePathFromHref("backup+a.zip", collection),
        )
        assertEquals(
            "backup_root.zip",
            webDavResourcePathFromHref("/backup_root.zip", "https://dav.example.com"),
        )
    }

    @Test
    fun `resource path parsing rejects hrefs outside the configured collection or with traversal`() {
        val collection = "https://dav.example.com/base/backups"
        assertNull(webDavResourcePathFromHref("/base/other/backup_1.zip", collection))
        assertNull(webDavResourcePathFromHref("../other/backup_1.zip", collection))
        assertNull(
            webDavResourcePathFromHref(
                "https://dav.example.com/base/backups/%2e%2e/backup_1.zip",
                collection,
            )
        )
        assertNull(webDavResourcePathFromHref("/base/backups/", collection))
        assertNull(webDavResourcePathFromHref("", collection))
    }
}
