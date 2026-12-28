package me.rerere.rikkahub.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ImageFileFormatTest {
    private val png = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0, 0, 0, 0)
    private val jpeg = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xe0.toByte(), 0, 0, 0, 0)
    private val webp = "RIFF\u0000\u0000\u0000\u0000WEBPVP8 ".toByteArray(Charsets.US_ASCII)
    private val gif = "GIF89a".toByteArray(Charsets.US_ASCII)

    @Test
    fun `detects common image formats by magic bytes`() {
        assertEquals(ImageFileFormat("image/png", "png"), detectImageFileFormat(png))
        assertEquals(ImageFileFormat("image/jpeg", "jpg"), detectImageFileFormat(jpeg))
        assertEquals(ImageFileFormat("image/webp", "webp"), detectImageFileFormat(webp))
        assertEquals(ImageFileFormat("image/gif", "gif"), detectImageFileFormat(gif))
        assertEquals(ImageFileFormat("image/svg+xml", "svg"),
            detectImageFileFormat("  <svg xmlns=\"http://www.w3.org/2000/svg\"></svg>".toByteArray()))
        assertNull(detectImageFileFormat(byteArrayOf(1, 2, 3, 4)))
        val longCommentSvg = ("<!-- " + "x".repeat(700) + " -->\n<svg xmlns=\"http://www.w3.org/2000/svg\"></svg>").toByteArray()
        assertEquals(ImageFileFormat("image/svg+xml", "svg"), detectImageFileFormat(longCommentSvg))
    }

    @Test
    fun `export metadata corrects cached jpeg and webp names and mime types`() {
        assertEquals(
            ExportImageMetadata("RikkaHub_1.jpg", "image/jpeg"),
            resolveExportImageMetadata("RikkaHub_1.png", jpeg),
        )
        assertEquals(
            ExportImageMetadata("RikkaHub_1.webp", "image/webp"),
            resolveExportImageMetadata("RikkaHub_1.png", webp),
        )
        assertEquals(
            ExportImageMetadata("RikkaHub_1.png", "image/png"),
            resolveExportImageMetadata("RikkaHub_1.png", png),
        )
        assertEquals(
            ExportImageMetadata("custom.jpg", "image/jpeg"),
            resolveExportImageMetadata("custom.jpg", jpeg),
        )
    }

    @Test
    fun `unknown payload keeps filename and falls back to extension mime`() {
        val unknown = byteArrayOf(9, 8, 7)
        assertEquals(
            ExportImageMetadata("photo.webp", "image/webp"),
            resolveExportImageMetadata("photo.webp", unknown),
        )
        assertEquals(
            ExportImageMetadata("noext", "image/png"),
            resolveExportImageMetadata("noext", unknown),
        )
    }
}
