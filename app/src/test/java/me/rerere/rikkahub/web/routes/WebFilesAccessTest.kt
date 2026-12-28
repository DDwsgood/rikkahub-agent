package me.rerere.rikkahub.web.routes

import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.DisplaySetting
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.entity.ManagedFileEntity
import me.rerere.rikkahub.data.files.androidUriEncodePath
import me.rerere.rikkahub.data.files.textReferencesUploadPath
import me.rerere.rikkahub.data.files.uploadFileReferenceNeedles
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.web.BadRequestException
import me.rerere.rikkahub.web.NotFoundException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.uuid.Uuid

/**
 * Web file routes share one authorization gate: only Main Bot owned/referenced `upload/`
 * files are visible; legacy/other-assistant/private-session and non-upload files resolve to
 * the same 404 as missing files. Path inputs are canonicalized to a single safe upload leaf
 * and delete is additionally blocked when hidden conversations, settings, drafts or task
 * artifacts reference the file.
 */
class WebFilesAccessTest {

    private class FakeOwnershipStore : WebFileOwnershipStore {
        val owners = mutableMapOf<String, Uuid>()
        val claimed = mutableListOf<Pair<String, Uuid>>()
        val released = mutableListOf<String>()

        override suspend fun ownerOf(relativePath: String): Uuid? = owners[relativePath]

        override suspend fun claim(relativePath: String, assistantId: Uuid) {
            owners[relativePath] = assistantId
            claimed += relativePath to assistantId
        }

        override suspend fun release(relativePath: String) {
            owners.remove(relativePath)
            released += relativePath
        }

        override suspend fun snapshot(): Map<String, Uuid> = owners.toMap()

        override suspend fun restoreFromBackup(entries: Map<String, Uuid>, filesDir: File) {
            owners.putAll(entries)
        }

        override suspend fun pruneMissing(filesDir: File) = Unit
    }

    private class FakeReferenceStore : WebFileReferenceStore {
        val visibleConversationRefs = mutableSetOf<String>()
        val visibleConversationUnselectedRefs = mutableSetOf<String>()
        val nonVisibleConversationRefs = mutableSetOf<String>()
        val visibleSettingsRefs = mutableSetOf<String>()
        val otherSettingsRefs = mutableSetOf<String>()
        val draftRefs = mutableSetOf<String>()
        val artifactRefs = mutableSetOf<String>()
        val requestedAssistantIds = mutableListOf<Uuid>()

        override suspend fun isReferencedByVisibleConversation(relativePath: String, assistantId: Uuid): Boolean {
            requestedAssistantIds += assistantId
            return relativePath in visibleConversationRefs
        }

        override suspend fun isReferencedByVisibleConversationOutsideSelectedBranch(
            relativePath: String,
            assistantId: Uuid,
        ): Boolean = relativePath in visibleConversationUnselectedRefs

        override suspend fun isReferencedByNonVisibleConversation(relativePath: String, assistantId: Uuid): Boolean {
            requestedAssistantIds += assistantId
            return relativePath in nonVisibleConversationRefs
        }

        override suspend fun isReferencedByVisibleSettings(relativePath: String, assistantId: Uuid): Boolean {
            requestedAssistantIds += assistantId
            return relativePath in visibleSettingsRefs
        }

        override suspend fun isReferencedByOtherSettings(relativePath: String, assistantId: Uuid): Boolean {
            requestedAssistantIds += assistantId
            return relativePath in otherSettingsRefs
        }

        override suspend fun isReferencedByDraft(relativePath: String): Boolean =
            relativePath in draftRefs

        override suspend fun isReferencedByTaskArtifact(relativePath: String): Boolean =
            relativePath in artifactRefs
    }

    private data class Fixture(
        val access: WebFilesAccess,
        val ownership: FakeOwnershipStore,
        val references: FakeReferenceStore,
    )

    private fun fixture(): Fixture {
        val ownership = FakeOwnershipStore()
        val references = FakeReferenceStore()
        return Fixture(WebFilesAccess(ownership, references), ownership, references)
    }

    private fun uploadEntity(
        id: Long = 1L,
        folder: String = "upload",
        relativePath: String = "upload/abc.png",
    ) = ManagedFileEntity(
        id = id,
        folder = folder,
        relativePath = relativePath,
        displayName = "abc.png",
        mimeType = "image/png",
        sizeBytes = 3L,
        createdAt = 1L,
        updatedAt = 1L,
    )

    private suspend fun failureOf(block: suspend () -> Unit): Throwable? =
        runCatching { block() }.exceptionOrNull()

    @Test
    fun `main bot owned upload is visible and claim records the pinned principal`() = runBlocking {
        val f = fixture()
        f.access.claimUpload("upload/abc.png")

        assertEquals(listOf("upload/abc.png" to WEB_MAIN_BOT_ASSISTANT_ID), f.ownership.claimed)
        assertTrue(f.access.isVisible("upload/abc.png"))
        assertEquals("upload/abc.png", f.access.requireVisiblePath("upload/abc.png"))
        assertEquals("upload/abc.png", f.access.requireVisibleEntity(uploadEntity()))
        assertEquals("upload/abc.png", f.access.requireDeletableEntity(uploadEntity()))
    }

    @Test
    fun `visible conversation and visible settings references grant access without ownership`() = runBlocking {
        val f = fixture()
        f.references.visibleConversationRefs += "upload/conv.png"
        f.references.visibleSettingsRefs += "upload/avatar.png"

        assertEquals("upload/conv.png", f.access.requireVisiblePath("upload/conv.png"))
        assertEquals("upload/avatar.png", f.access.requireVisiblePath("upload/avatar.png"))
        assertEquals(
            setOf(WEB_MAIN_BOT_ASSISTANT_ID),
            f.references.requestedAssistantIds.toSet(),
        )
    }

    @Test
    fun `other assistant private and non-upload targets are indistinguishable not found`() = runBlocking {
        val f = fixture()
        val otherAssistant = Uuid.random()
        f.ownership.owners["upload/other.png"] = otherAssistant
        f.references.nonVisibleConversationRefs += "upload/private.png"

        val hiddenTargets = listOf(
            uploadEntity(relativePath = "upload/other.png"),
            uploadEntity(relativePath = "upload/private.png"),
            uploadEntity(relativePath = "upload/missing.png"),
            uploadEntity(folder = "images", relativePath = "images/old.png"),
            uploadEntity(folder = "images", relativePath = "upload/wrong-folder.png"),
            uploadEntity(folder = "task_artifacts", relativePath = "task_artifacts/task/file.png"),
            uploadEntity(folder = "skills", relativePath = "skills/demo/SKILL.md"),
            uploadEntity(folder = "upload", relativePath = "upload/../secret"),
            uploadEntity(folder = "upload", relativePath = "upload/%2e%2e%2fsecret"),
        )

        for (entity in hiddenTargets) {
            val readError = failureOf { f.access.requireVisibleEntity(entity) }
            val deleteError = failureOf { f.access.requireDeletableEntity(entity) }
            assertTrue("hide read ${entity.relativePath}", readError is NotFoundException)
            assertTrue("hide delete ${entity.relativePath}", deleteError is NotFoundException)
            assertEquals(WEB_FILE_NOT_FOUND, readError?.message)
            assertEquals(WEB_FILE_NOT_FOUND, deleteError?.message)
        }

        val pathError = failureOf { f.access.requireVisiblePath("upload/other.png") }
        assertTrue(pathError is NotFoundException)
        assertEquals(WEB_FILE_NOT_FOUND, pathError?.message)

        val nonUploadPathError = failureOf { f.access.requireVisiblePath("task_artifacts/task/file.png") }
        assertTrue(nonUploadPathError is BadRequestException)
    }

    @Test
    fun `release removes ownership and makes an unreferenced upload invisible`() = runBlocking {
        val f = fixture()
        f.access.claimUpload("upload/abc.png")
        assertTrue(f.access.isVisible("upload/abc.png"))

        f.access.releaseUpload("upload/abc.png")

        assertEquals(listOf("upload/abc.png"), f.ownership.released)
        assertFalse(f.access.isVisible("upload/abc.png"))
    }

    @Test
    fun `delete is blocked when a non-visible conversation references the file`() = runBlocking {
        val f = fixture()
        f.access.claimUpload("upload/shared.png")
        f.references.nonVisibleConversationRefs += "upload/shared.png"

        // Read remains allowed while delete is rejected with the same 404 as missing files.
        assertTrue(f.access.isVisible("upload/shared.png"))
        val deleteError = failureOf {
            f.access.requireDeletableEntity(uploadEntity(relativePath = "upload/shared.png"))
        }
        assertTrue(deleteError is NotFoundException)
        assertEquals(WEB_FILE_NOT_FOUND, deleteError?.message)
        assertEquals(
            setOf(WEB_MAIN_BOT_ASSISTANT_ID),
            f.references.requestedAssistantIds.toSet(),
        )
    }

    @Test
    fun `delete of a web owned file is blocked when main bot settings reference it`() = runBlocking {
        val f = fixture()
        f.access.claimUpload("upload/avatar.png")
        f.references.visibleSettingsRefs += "upload/avatar.png"

        assertTrue(f.access.isVisible("upload/avatar.png"))
        val deleteError = failureOf {
            f.access.requireDeletableEntity(uploadEntity(relativePath = "upload/avatar.png"))
        }
        assertTrue(deleteError is NotFoundException)
        assertEquals(WEB_FILE_NOT_FOUND, deleteError?.message)
    }

    @Test
    fun `delete is blocked by other assistant settings drafts and task artifacts`() = runBlocking {
        for (protect in listOf(
            { f: Fixture -> f.references.otherSettingsRefs += "upload/protected.png" },
            { f: Fixture -> f.references.draftRefs += "upload/protected.png" },
            { f: Fixture -> f.references.artifactRefs += "upload/protected.png" },
            { f: Fixture -> f.references.visibleSettingsRefs += "upload/protected.png" },
        )) {
            val f = fixture()
            f.access.claimUpload("upload/protected.png")
            protect(f)

            assertTrue("read stays allowed", f.access.isVisible("upload/protected.png"))
            val deleteError = failureOf {
                f.access.requireDeletableEntity(uploadEntity(relativePath = "upload/protected.png"))
            }
            assertTrue(deleteError is NotFoundException)
            assertEquals(WEB_FILE_NOT_FOUND, deleteError?.message)
        }
    }

    @Test
    fun `visible conversation referenced file may be deleted when no hidden reference exists`() = runBlocking {
        val f = fixture()
        f.references.visibleConversationRefs += "upload/conv.png"

        assertEquals(
            "upload/conv.png",
            f.access.requireDeletableEntity(uploadEntity(relativePath = "upload/conv.png")),
        )
    }

    @Test
    fun `delete is blocked by an unselected branch of a visible conversation without granting visibility`() = runBlocking {
        val f = fixture()
        f.references.visibleConversationUnselectedRefs += "upload/branch.png"

        // Visibility still only follows the selected branch (ownership absent here).
        assertFalse(f.access.isVisible("upload/branch.png"))
        val readError = failureOf { f.access.requireVisiblePath("upload/branch.png") }
        assertTrue(readError is NotFoundException)

        // A Web-owned file referenced by an unselected visible branch is protected from delete.
        f.access.claimUpload("upload/branch.png")
        assertTrue(f.access.isVisible("upload/branch.png"))
        val deleteError = failureOf {
            f.access.requireDeletableEntity(uploadEntity(relativePath = "upload/branch.png"))
        }
        assertTrue(deleteError is NotFoundException)
        assertEquals(WEB_FILE_NOT_FOUND, deleteError?.message)
    }

    @Test
    fun `settings only asset is readable but not deletable`() = runBlocking {
        val f = fixture()
        f.references.visibleSettingsRefs += "upload/avatar.png"

        assertEquals("upload/avatar.png", f.access.requireVisiblePath("upload/avatar.png"))
        val deleteError = failureOf {
            f.access.requireDeletableEntity(uploadEntity(relativePath = "upload/avatar.png"))
        }
        assertTrue(deleteError is NotFoundException)
        assertEquals(WEB_FILE_NOT_FOUND, deleteError?.message)
    }

    @Test
    fun `upload path validation rejects traversal prefix encoding and control characters`() {
        assertEquals("upload/abc-123", normalizeUploadPath("upload/abc-123"))
        assertEquals("upload/uuid.png", normalizeUploadPath("upload/uuid.png"))

        val invalidPaths = listOf(
            "",
            "/upload/abc",
            " upload/abc",
            "upload/abc ",
            "upload/",
            "upload//abc",
            "upload/abc/def",
            "upload/.",
            "upload/..",
            "upload/../secret",
            "upload/./abc",
            "upload/a..b/../secret",
            "upload2/abc",
            "datastore/settings.preferences_pb",
            "task_artifacts/task/file",
            "skills/demo/SKILL.md",
            "fonts/custom.ttf",
            "images/old.png",
            "upload/%2e%2e%2fsecret",
            "upload/%252e%252e%252fsecret",
            "upload/%2Fetc%2Fpasswd",
            "upload/%252Fetc%252Fpasswd",
            "upload/a%2fb",
            "upload/abc\\file",
            "upload/a\u0000b",
            "upload/a\nb",
            "upload/..\\secret",
        )
        for (path in invalidPaths) {
            val error = assertThrows(BadRequestException::class.java) {
                requireUploadPath(path)
            }
            assertEquals("Invalid upload path", error.message)
        }
    }

    @Test
    fun `asset paths reject traversal encoding and empty segments`() {
        assertEquals("icons/gemini-color.svg", normalizeAssetPath("icons/gemini-color.svg"))
        assertEquals("banner/banner-1.png", normalizeAssetPath("banner/banner-1.png"))

        val invalidPaths = listOf(
            "",
            "/icons/gemini.svg",
            "../secret",
            "icons/../secret",
            "icons/./gemini.svg",
            "icons//gemini.svg",
            "icons/%2e%2e/secret",
            "icons/%252e%252e/secret",
            "icons/%2fsecret",
            "icons\\gemini.svg",
            "icons/a\u0000b",
        )
        for (path in invalidPaths) {
            val error = assertThrows(BadRequestException::class.java) {
                normalizeAssetPath(path)
            }
            assertEquals("Invalid asset path", error.message)
        }
    }

    @Test
    fun `settings asset references only match local upload paths under app filesDir`() {
        val appFiles = File("/data/user/0/excp.rikkahub.bot/files")
        val otherAssistant = Uuid.random()
        val settings = Settings(
            displaySetting = DisplaySetting(
                userAvatar = Avatar.Image("file:///data/user/0/excp.rikkahub.bot/files/upload/user.png"),
            ),
            assistants = listOf(
                Assistant(
                    id = DEFAULT_ASSISTANT_ID,
                    name = "Main Bot",
                    avatar = Avatar.Image("file:///data/data/excp.rikkahub.bot/files/upload/avatar.png"),
                    background = "/data/user/0/excp.rikkahub.bot/files/upload/bg.png",
                ),
                Assistant(
                    id = otherAssistant,
                    name = "Legacy",
                    avatar = Avatar.Image("file:///data/user/0/excp.rikkahub.bot/files/upload/other.png"),
                ),
            ),
        )

        assertTrue(settingsReferencesUploadPath(settings, WEB_MAIN_BOT_ASSISTANT_ID, "upload/avatar.png", appFiles))
        assertTrue(settingsReferencesUploadPath(settings, WEB_MAIN_BOT_ASSISTANT_ID, "upload/bg.png", appFiles))
        assertTrue(settingsReferencesUploadPath(settings, WEB_MAIN_BOT_ASSISTANT_ID, "upload/user.png", appFiles))
        assertFalse(settingsReferencesUploadPath(settings, WEB_MAIN_BOT_ASSISTANT_ID, "upload/other.png", appFiles))
        assertTrue(otherAssistantSettingsReferenceUploadPath(settings, WEB_MAIN_BOT_ASSISTANT_ID, "upload/other.png", appFiles))
        assertFalse(otherAssistantSettingsReferenceUploadPath(settings, WEB_MAIN_BOT_ASSISTANT_ID, "upload/bg.png", appFiles))

        assertTrue(urlReferencesUploadPath("file:///data/user/0/excp.rikkahub.bot/files/upload/a%20b.png", "upload/a b.png", appFiles))
        assertTrue(urlReferencesUploadPath("file:///data/user/0/excp.rikkahub.bot/files/upload/a b.png", "upload/a b.png", appFiles))
        assertTrue(urlReferencesUploadPath("/data/user/0/excp.rikkahub.bot/files/upload/a b.png", "upload/a b.png", appFiles))
        assertTrue(urlReferencesUploadPath("/data/data/excp.rikkahub.bot/files/upload/a+b.png", "upload/a+b.png", appFiles))
        assertFalse(urlReferencesUploadPath("/data/data/excp.rikkahub.bot/files/upload/a+b.png", "upload/a b.png", appFiles))
        assertFalse(urlReferencesUploadPath("https://example.com/files/upload/avatar.png", "upload/avatar.png", appFiles))
        assertFalse(urlReferencesUploadPath("file:///data/user/0/excp.rikkahub.bot/files/upload/avatar.png.bak", "upload/avatar.png", appFiles))
        assertFalse(urlReferencesUploadPath("file:///data/user/0/excp.rikkahub.bot/files/upload2/avatar.png", "upload/avatar.png", appFiles))
        assertFalse(urlReferencesUploadPath("file:///data/user/0/excp.rikkahub.bot/files/upload/avatar.png/evil", "upload/avatar.png", appFiles))
        assertFalse(urlReferencesUploadPath("file:///other/path/upload/avatar.png", "upload/avatar.png", appFiles))
        assertFalse(urlReferencesUploadPath("upload/avatar.png", "upload/avatar.png", appFiles))
        assertFalse(urlReferencesUploadPath("file:///data/user/0/excp.rikkahub.bot/files/upload/%252e%252e%252fsecret", "upload/secret", appFiles))
    }

    @Test
    fun `local file reference matching aligns with Android Uri encoding and preserves reserved characters`() {
        val appFiles = File("/data/user/0/excp.rikkahub.bot/files")
        val name = "a b!'()~ 文件+1.png"
        val relativePath = "upload/$name"
        val rawAbs = "/data/user/0/excp.rikkahub.bot/files/$relativePath"
        val encodedAbs = "/data/user/0/excp.rikkahub.bot/files/" + androidUriEncodePath(relativePath)

        assertTrue(androidUriEncodePath("upload/a b!'()~.png") == "upload/a%20b!'()~.png")
        assertTrue(androidUriEncodePath("upload/文件.png") == "upload/%E6%96%87%E4%BB%B6.png")
        assertTrue(urlReferencesUploadPath("file://$rawAbs", relativePath, appFiles))
        assertTrue(urlReferencesUploadPath("file://$encodedAbs", relativePath, appFiles))
        assertTrue(urlReferencesUploadPath(rawAbs, relativePath, appFiles))
        assertTrue(urlReferencesUploadPath(encodedAbs, relativePath, appFiles))
        // URLEncoder-style encoding of `! ' ( ) ~` and lowercase percent hex also decode exactly.
        assertTrue(
            urlReferencesUploadPath(
                "file:///data/user/0/excp.rikkahub.bot/files/upload/a%20b%21%27%28%29%7e%20%e6%96%87%e4%bb%b6%2b1.png",
                relativePath,
                appFiles,
            )
        )
        assertFalse(urlReferencesUploadPath("file://$rawAbs.bak", relativePath, appFiles))
        assertFalse(urlReferencesUploadPath("https://example.com$encodedAbs", relativePath, appFiles))
    }

    @Test
    fun `text path references reject relative body text external URLs and suffix lookalikes`() {
        val appFiles = File("/data/user/0/excp.rikkahub.bot/files")
        val relativePath = "upload/a b!.png"
        val rawAbs = "/data/user/0/excp.rikkahub.bot/files/$relativePath"
        val encodedAbs = "/data/user/0/excp.rikkahub.bot/files/" + androidUriEncodePath(relativePath)

        val positive = listOf(
            "see $rawAbs now",
            "\"url\":\"file://$rawAbs\"",
            "\"url\":\"file://$encodedAbs\"",
            "path=$rawAbs",
            "($rawAbs)",
            "file:///data/data/excp.rikkahub.bot/files/upload/a%20b%21.png",
            "\"url\":\"file:\\/\\/\\/data\\/user\\/0\\/excp.rikkahub.bot\\/files\\/upload\\/a%20b!.png\"",
        )
        for (text in positive) {
            assertTrue("expected reference in: $text", textReferencesUploadPath(text, relativePath, appFiles))
        }

        val negative = listOf(
            relativePath,
            "please read $relativePath",
            "https://example.com$rawAbs",
            "https://example.com/files/upload/a%20b!.png",
            "$rawAbs.bak",
            "${rawAbs}evil",
            "x$rawAbs",
            "/other/path/upload/a b!.png",
            "file:///other/path/upload/a b!.png",
            "file:///data/user/0/excp.rikkahub.bot/files/upload/a b!.png.bak",
            "file:///data/user/0/excp.rikkahub.bot/files/upload2/a b!.png",
        )
        for (text in negative) {
            assertFalse("unexpected reference in: $text", textReferencesUploadPath(text, relativePath, appFiles))
        }
    }

    @Test
    fun `upload reference needles cover raw and Android url encoded message forms`() {
        val plain = uploadFileReferenceNeedles("upload/uuid.png")
        assertEquals("upload/uuid.png", plain.raw)
        assertEquals("upload/uuid.png", plain.urlEncoded)

        val encoded = uploadFileReferenceNeedles("upload/a b.png")
        assertEquals("upload/a b.png", encoded.raw)
        assertTrue(encoded.urlEncoded.startsWith("upload/"))
        assertTrue(encoded.urlEncoded.contains("%20"))
        assertFalse(encoded.urlEncoded.contains(' '))

        val reserved = uploadFileReferenceNeedles("upload/a b!'()~.png")
        assertEquals("upload/a b!'()~.png", reserved.raw)
        assertEquals("upload/a%20b!'()~.png", reserved.urlEncoded)
    }

    @Test
    fun `file id parsing reports missing and invalid ids as bad requests`() {
        assertEquals(42L, parseFileId("42"))

        val missing = assertThrows(BadRequestException::class.java) { parseFileId(null) }
        assertEquals("Missing file id", missing.message)

        val invalid = assertThrows(BadRequestException::class.java) { parseFileId("not-a-number") }
        assertEquals("Invalid file id", invalid.message)

        val overflow = assertThrows(BadRequestException::class.java) { parseFileId("999999999999999999999") }
        assertEquals("Invalid file id", overflow.message)
    }

    @Test
    fun `upload limits enforce file count storage quota and free space`() {
        WebUploadLimits.requireFileCount(WebUploadLimits.MAX_FILES_PER_REQUEST)
        val countError = assertThrows(BadRequestException::class.java) {
            WebUploadLimits.requireFileCount(WebUploadLimits.MAX_FILES_PER_REQUEST + 1)
        }
        assertEquals("Too many files: max 16", countError.message)

        WebUploadLimits.requireStorageCapacity(
            existingBytes = WebUploadLimits.MAX_STORED_BYTES - 100,
            incomingBytes = 100,
            usableBytes = WebUploadLimits.MIN_FREE_SPACE_BYTES + 100,
        )
        val quotaError = assertThrows(BadRequestException::class.java) {
            WebUploadLimits.requireStorageCapacity(
                existingBytes = WebUploadLimits.MAX_STORED_BYTES,
                incomingBytes = 1,
                usableBytes = Long.MAX_VALUE / 2,
            )
        }
        assertEquals("Upload storage quota exceeded", quotaError.message)

        val spaceError = assertThrows(BadRequestException::class.java) {
            WebUploadLimits.requireStorageCapacity(
                existingBytes = 0,
                incomingBytes = 1024,
                usableBytes = WebUploadLimits.MIN_FREE_SPACE_BYTES,
            )
        }
        assertEquals("Insufficient storage space", spaceError.message)

        val negativeError = assertThrows(BadRequestException::class.java) {
            WebUploadLimits.requireStorageCapacity(
                existingBytes = -1,
                incomingBytes = 1,
                usableBytes = Long.MAX_VALUE / 2,
            )
        }
        assertEquals("Upload quota exceeded", negativeError.message)
    }
}
