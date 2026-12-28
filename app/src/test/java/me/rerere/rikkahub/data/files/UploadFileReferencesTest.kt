package me.rerere.rikkahub.data.files

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
        // `.bak` is a different legal leaf filename, not a prefix match for the original file.
        val backupRelative = "upload/a b!~ 文件.png.bak"
        assertEquals(backupRelative, localUploadPathFromReference("file://$absolute.bak", filesDir))
        assertTrue(urlReferencesUploadPath("file://$absolute.bak", backupRelative, filesDir))
        assertFalse(urlReferencesUploadPath("file://$absolute.bak", relative, filesDir))
        assertFalse(textReferencesUploadPath("file://$absolute.bak", relative, filesDir))
        assertNull(localUploadPathFromReference("file://$absolute/extra", filesDir))
        assertNull(localUploadPathFromReference("file://$absolute%2fextra", filesDir))
        assertNull(localUploadPathFromReference("file://${filesDir.path}/upload/%2e%2e/secret", filesDir))
        assertNull(localUploadPathFromReference("file://${filesDir.path}/upload/%252e%252e/secret", filesDir))
        assertNull(localUploadPathFromReference("file://localhost$absolute", filesDir))
    }

    @Test
    fun `message JSON matching respects selected branch and exact token boundaries`() {
        val relative = "upload/a b!.png"
        val uri = appFileUri(relative)
        val otherUri = appFileUri("upload/other.png")

        val json = JsonArray(
            listOf(
                JsonPrimitive("""{"role":"user","parts":[{"type":"text","text":"$otherUri"}]}"""),
                JsonPrimitive("""{"role":"user","parts":[{"type":"text","text":"see $uri"}]}"""),
            )
        ).toString()
        assertTrue(messageJsonReferencesUploadPath(json, relative, filesDir, selectedIndex = 1))
        assertFalse(messageJsonReferencesUploadPath(json, relative, filesDir, selectedIndex = 0))
        assertTrue(messageJsonReferencesUploadPath(json, relative, filesDir, selectedIndex = null))

        // Out-of-range or negative selected indexes fail closed instead of scanning branch 0.
        val branchZeroHit = JsonArray(
            listOf(JsonPrimitive("""{"role":"user","parts":[{"type":"text","text":"see $uri"}]}"""))
        ).toString()
        assertFalse(messageJsonReferencesUploadPath(branchZeroHit, relative, filesDir, selectedIndex = 1))
        assertFalse(messageJsonReferencesUploadPath(branchZeroHit, relative, filesDir, selectedIndex = -1))
        assertFalse(messageJsonReferencesUploadPath(branchZeroHit, relative, filesDir, selectedIndex = Int.MAX_VALUE))
        assertFalse(
            messageJsonReferencesUploadPath(
                """{"role":"user","parts":[{"type":"text","text":"see $uri"}]}""",
                relative,
                filesDir,
                selectedIndex = 0,
            )
        )

        val bodyOnly = JsonArray(listOf(JsonPrimitive("""{"text":"upload/a b!.png"}"""))).toString()
        assertFalse(messageJsonReferencesUploadPath(bodyOnly, relative, filesDir, selectedIndex = null))

        val backupLeafOnly = JsonArray(
            listOf(JsonPrimitive("""{"url":"${uri}.bak"}"""))
        ).toString()
        assertFalse(messageJsonReferencesUploadPath(backupLeafOnly, relative, filesDir, selectedIndex = null))

        val encodedUri = appFileUri("upload/a b!.png")
        val escapedToolInput = JsonArray(
            listOf(
                JsonObject(
                    mapOf(
                        "tool" to JsonObject(
                            mapOf("input" to JsonPrimitive("""{"url":"${encodedUri.replace("/", "\\/")}"}"""))
                        )
                    )
                )
            )
        ).toString()
        assertTrue(messageJsonReferencesUploadPath(escapedToolInput, relative, filesDir, selectedIndex = null))

        val external = JsonArray(
            listOf(JsonPrimitive("""{"url":"file:///other/path/$relative"}"""))
        ).toString()
        assertFalse(messageJsonReferencesUploadPath(external, relative, filesDir, selectedIndex = null))
    }

    @Test
    fun `delete protection scans unselected branches conservatively`() {
        val relative = "upload/a b!.png"
        val uri = appFileUri(relative)
        val json = JsonArray(
            listOf(
                JsonPrimitive("""{"role":"user","parts":[{"type":"text","text":"see $uri"}]}"""),
                JsonPrimitive("""{"role":"user","parts":[{"type":"text","text":"nothing"}]}"""),
            )
        ).toString()
        assertTrue(messageJsonReferencesUploadPath(json, relative, filesDir, selectedIndex = 0))
        assertFalse(messageJsonReferencesUploadPath(json, relative, filesDir, selectedIndex = 1))
        // Branch 0 references the upload while selectIndex=1 selects branch 1, so delete
        // protection sees the unselected reference; the reverse selection does not.
        assertTrue(messageJsonReferencesUploadPathOutsideSelectedBranch(json, relative, filesDir, selectedIndex = 1))
        assertFalse(messageJsonReferencesUploadPathOutsideSelectedBranch(json, relative, filesDir, selectedIndex = 0))
        // Invalid selected index conservatively scans all branches for delete protection.
        assertTrue(messageJsonReferencesUploadPathOutsideSelectedBranch(json, relative, filesDir, selectedIndex = 9))
        assertTrue(messageJsonReferencesUploadPathOutsideSelectedBranch(json, relative, filesDir, selectedIndex = -1))
    }

    @Test
    fun `json element scanning handles nested JSON strings and Unicode without overmatching`() {
        val relative = "upload/%s".format("文件 1!.png")
        val uri = appFileUri(relative)
        val nested = """{"image":{"url":"$uri"}}"""
        val element = JsonObject(mapOf("text" to JsonPrimitive(nested)))
        assertTrue(jsonElementReferencesUploadPath(element, relative, filesDir))
        assertFalse(jsonElementReferencesUploadPath(JsonPrimitive("upload/文件 1!.png"), relative, filesDir))
        assertTrue(textReferencesUploadPath("\"src\":\"$uri\"", relative, filesDir))
        assertFalse(textReferencesUploadPath("\"src\":\"$uri.bak\"", relative, filesDir))
    }
}
