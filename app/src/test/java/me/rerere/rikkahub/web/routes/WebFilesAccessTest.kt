package me.rerere.rikkahub.web.routes

import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.DisplaySetting
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.entity.ManagedFileEntity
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
import kotlin.uuid.Uuid

/**
 * Web file routes share one authorization gate: only Main Bot owned/referenced `upload/`
 * files are visible; legacy/other-assistant/private-session and non-upload files resolve to
 * the same 404 as missing files. Path inputs are canonicalized to a single safe upload leaf
 * and delete is additionally blocked when hidden conversations reference the file.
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
    }

    private class FakeReferenceStore : WebFileReferenceStore {
        val visibleConversationRefs = mutableSetOf<String>()
        val nonVisibleConversationRefs = mutableSetOf<String>()
        val visibleSettingsRefs = mutableSetOf<String>()
        val requestedAssistantIds = mutableListOf<Uuid>()

        override suspend fun isReferencedByVisibleConversation(relativePath: String, assistantId: Uuid): Boolean {
            requestedAssistantIds += assistantId
            return relativePath in visibleConversationRefs
        }

        override suspend fun isReferencedByNonVisibleConversation(relativePath: String, assistantId: Uuid): Boolean {
            requestedAssistantIds += assistantId
            return relativePath in nonVisibleConversationRefs
        }

        override suspend fun isReferencedByVisibleSettings(relativePath: String, assistantId: Uuid): Boolean {
            requestedAssistantIds += assistantId
            return relativePath in visibleSettingsRefs
        }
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
    fun `visible conversation referenced file may be deleted when no hidden reference exists`() = runBlocking {
        val f = fixture()
        f.references.visibleConversationRefs += "upload/conv.png"

        assertEquals(
            "upload/conv.png",
            f.access.requireDeletableEntity(uploadEntity(relativePath = "upload/conv.png")),
        )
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
    fun `settings asset references only match local upload paths for the main bot`() {
        val otherAssistant = Uuid.random()
        val settings = Settings(
            displaySetting = DisplaySetting(
                userAvatar = Avatar.Image("file:///data/user/0/pkg/files/upload/user.png"),
            ),
            assistants = listOf(
                Assistant(
                    id = DEFAULT_ASSISTANT_ID,
                    name = "Main Bot",
                    avatar = Avatar.Image("file:///data/user/0/pkg/files/upload/avatar.png"),
                    background = "/data/user/0/pkg/files/upload/bg.png",
                ),
                Assistant(
                    id = otherAssistant,
                    name = "Legacy",
                    avatar = Avatar.Image("file:///data/user/0/pkg/files/upload/other.png"),
                ),
            ),
        )

        assertTrue(settingsReferencesUploadPath(settings, WEB_MAIN_BOT_ASSISTANT_ID, "upload/avatar.png"))
        assertTrue(settingsReferencesUploadPath(settings, WEB_MAIN_BOT_ASSISTANT_ID, "upload/bg.png"))
        assertTrue(settingsReferencesUploadPath(settings, WEB_MAIN_BOT_ASSISTANT_ID, "upload/user.png"))
        assertFalse(settingsReferencesUploadPath(settings, WEB_MAIN_BOT_ASSISTANT_ID, "upload/other.png"))

        assertTrue(urlReferencesUploadPath("file:///data/user/0/pkg/files/upload/a%20b.png", "upload/a b.png"))
        assertFalse(urlReferencesUploadPath("https://example.com/files/upload/avatar.png", "upload/avatar.png"))
        assertFalse(urlReferencesUploadPath("file:///data/user/0/pkg/files/upload/avatar.png.bak", "upload/avatar.png"))
        assertFalse(urlReferencesUploadPath("file:///data/user/0/pkg/files/upload2/avatar.png", "upload/avatar.png"))
        assertFalse(urlReferencesUploadPath("file:///data/user/0/pkg/files/upload/avatar.png/evil", "upload/avatar.png"))
    }

    @Test
    fun `upload reference needles cover raw and url encoded message forms`() {
        val plain = uploadFileReferenceNeedles("upload/uuid.png")
        assertEquals("upload/uuid.png", plain.raw)
        assertEquals("upload/uuid.png", plain.urlEncoded)

        val encoded = uploadFileReferenceNeedles("upload/a b.png")
        assertEquals("upload/a b.png", encoded.raw)
        assertTrue(encoded.urlEncoded.startsWith("upload/"))
        assertTrue(encoded.urlEncoded.contains("%20"))
        assertFalse(encoded.urlEncoded.contains(' '))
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
