package me.rerere.rikkahub.data.files

import kotlinx.serialization.json.Json
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class UploadFileReferencesTest {
    private val filesDir = File("/data/user/0/excp.rikkahub.bot/files")

    private fun appFileUri(relativePath: String): String =
        androidFileUri("${filesDir.path}/$relativePath")

    @Test
    fun `local reference parser accepts only canonical uploads under app filesDir`() {
        val relative = "upload/a b!~ 文件.png"
        val absolute = "${filesDir.path}/$relative"
        val encoded = androidUriEncodePath(absolute)

        assertEquals(relative, localUploadPathFromReference("file://$absolute", filesDir))
        assertEquals(relative, localUploadPathFromReference("file://$encoded", filesDir))
        assertEquals(relative, localUploadPathFromReference(absolute, filesDir))
        assertEquals(relative, localUploadPathFromReference(encoded, filesDir))
        assertEquals(
            "upload/a+b.png",
            localUploadPathFromReference("/data/data/excp.rikkahub.bot/files/upload/a+b.png", filesDir),
        )
        assertFalse(
            urlReferencesUploadPath(
                "/data/data/excp.rikkahub.bot/files/upload/a+b.png",
                "upload/a b.png",
                filesDir,
            )
        )
        assertNull(localUploadPathFromReference("upload/a b!~ 文件.png", filesDir))
        assertNull(localUploadPathFromReference("https://example.com/files/$relative", filesDir))
        assertNull(localUploadPathFromReference("file:///other/path/$relative", filesDir))
        assertNull(localUploadPathFromReference("file://$absolute.bak", filesDir))
        assertNull(localUploadPathFromReference("file://$absolute/extra", filesDir))
        assertNull(localUploadPathFromReference("file://${filesDir.path}/upload/%2e%2e/secret", filesDir))
        assertNull(localUploadPathFromReference("file://${filesDir.path}/upload/%252e%252e/secret", filesDir))
        assertNull(localUploadPathFromReference("file://localhost$absolute", filesDir))
    }

    @Test
    fun `message JSON matching respects selected branch and exact token boundaries`() {
        val relative = "upload/a b!.png"
        val uri = appFileUri(relative)
        val otherUri = appFileUri("upload/other.png")

        val json = JsonInstant.encodeToString(
            listOf(
                """{"role":"user","parts":[{"type":"text","text":"$otherUri"}]}""",
                """{"role":"user","parts":[{"type":"text","text":"see $uri"}]}""",
            )
        )
        assertTrue(messageJsonReferencesUploadPath(json, relative, filesDir, selectedIndex = 1))
        assertFalse(messageJsonReferencesUploadPath(json, relative, filesDir, selectedIndex = 0))
        assertTrue(messageJsonReferencesUploadPath(json, relative, filesDir, selectedIndex = null))

        val bodyOnly = JsonInstant.encodeToString(listOf("""{"text":"upload/a b!.png"}"""))
        assertFalse(messageJsonReferencesUploadPath(bodyOnly, relative, filesDir, selectedIndex = null))

        val encodedUri = appFileUri("upload/a b!.png")
        val escapedToolInput = JsonInstant.encodeToString(
            listOf(mapOf("tool" to mapOf("input" to """{"url":"${encodedUri.replace("/", "\\/")}"}""")))
        )
        assertTrue(messageJsonReferencesUploadPath(escapedToolInput, relative, filesDir, selectedIndex = null))

        val external = JsonInstant.encodeToString(listOf("""{"url":"file:///other/path/$relative"}"""))
        assertFalse(messageJsonReferencesUploadPath(external, relative, filesDir, selectedIndex = null))
    }

    @Test
    fun `json element scanning handles nested JSON strings and Unicode without overmatching`() {
        val relative = "upload/%s".format("文件 1!.png")
        val uri = appFileUri(relative)
        val nested = JsonInstant.encodeToString("""{"image":{"url":"$uri"}}""")
        val element = Json.parseToJsonElement(JsonInstant.encodeToString(mapOf("text" to nested)))
        assertTrue(jsonElementReferencesUploadPath(element, relative, filesDir))
        assertFalse(jsonElementReferencesUploadPath(JsonPrimitiveString("upload/文件 1!.png"), relative, filesDir))
        assertTrue(textReferencesUploadPath("\"src\":\"$uri\"", relative, filesDir))
        assertFalse(textReferencesUploadPath("\"src\":\"$uri.bak\"", relative, filesDir))
    }

    private fun JsonPrimitiveString(text: String) = Json.parseToJsonElement(JsonInstant.encodeToString(text))
}
