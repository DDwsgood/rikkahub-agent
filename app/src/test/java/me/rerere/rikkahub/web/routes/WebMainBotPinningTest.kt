package me.rerere.rikkahub.web.routes

import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.Folder
import me.rerere.rikkahub.web.BadRequestException
import me.rerere.rikkahub.web.NotFoundException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * Web folder/conversation routes must use the pinned Main Bot assistant instead of the legacy
 * drifting assistant pointer, which can be stale after a backup restore or external write.
 */
class WebMainBotPinningTest {

    @Test
    fun `web main bot assistant is pinned to DEFAULT_ASSISTANT_ID`() {
        assertEquals(DEFAULT_ASSISTANT_ID, WEB_MAIN_BOT_ASSISTANT_ID)

        val legacyId = Uuid.random()
        val main = Assistant(id = DEFAULT_ASSISTANT_ID, name = "Main Bot")
        val legacy = Assistant(id = legacyId, name = "Legacy")
        val drifted = Settings(
            botModeMigrated = true,
            assistantId = legacyId,
            assistants = listOf(legacy, main),
        )
        assertSame(main, mainBotAssistantForWeb(drifted))
        assertNull(mainBotAssistantForWeb(drifted.copy(assistants = listOf(legacy))))
    }

    @Test
    fun `move authorization rejects legacy assistants and accepts only the pinned main bot`() {
        val legacyId = Uuid.random()
        val settings = Settings(
            botModeMigrated = true,
            assistantId = legacyId,
            assistants = listOf(
                Assistant(id = legacyId, name = "Legacy"),
                Assistant(id = DEFAULT_ASSISTANT_ID, name = "Main Bot"),
            ),
        )

        val legacyError = assertThrows(BadRequestException::class.java) {
            requireWebMainBotMoveTarget(settings, legacyId)
        }
        assertEquals("Conversations can only belong to the main bot", legacyError.message)

        // Moving to the pinned Main Bot target is valid; the Web source gate itself only
        // accepts existing Main Bot conversations (no legacy adoption).
        requireWebMainBotMoveTarget(settings, DEFAULT_ASSISTANT_ID)
    }

    @Test
    fun `move authorization rejects when the pinned main bot row is missing`() {
        val settings = Settings(
            botModeMigrated = true,
            assistantId = Uuid.random(),
            assistants = listOf(Assistant(id = Uuid.random(), name = "Legacy")),
        )
        val error = assertThrows(BadRequestException::class.java) {
            requireWebMainBotMoveTarget(settings, DEFAULT_ASSISTANT_ID)
        }
        assertEquals("Assistant not found", error.message)
    }

    @Test
    fun `event payload contracts always report the pinned main bot assistant`() {
        val invalidation = webConversationListInvalidationEvent(timestamp = 1234L)
        assertEquals(DEFAULT_ASSISTANT_ID.toString(), invalidation.assistantId)
        assertEquals(1234L, invalidation.timestamp)

        val folders = webFolderListEvent(emptyList())
        assertEquals(DEFAULT_ASSISTANT_ID.toString(), folders.assistantId)
        assertTrue(folders.folders.isEmpty())
    }

    @Test
    fun `folder helpers pin listing, creation and ownership to the main bot`() = runBlocking {
        val listedAssistantIds = mutableListOf<Uuid>()
        val folders = withTimeout(2_000L) {
            listWebFolders { assistantId ->
                listedAssistantIds += assistantId
                flowOf(listOf(Folder(assistantId = assistantId, name = "Work")))
            }
        }
        assertEquals(DEFAULT_ASSISTANT_ID, listedAssistantIds.single())
        assertEquals("Work", folders.single().name)
        assertEquals(DEFAULT_ASSISTANT_ID, folders.single().assistantId)

        val createdAssistantIds = mutableListOf<Uuid>()
        var createdName: String? = null
        val created = withTimeout(2_000L) {
            createWebFolder(
                createFolder = { assistantId, name ->
                    createdAssistantIds += assistantId
                    createdName = name
                    Folder(assistantId = assistantId, name = name)
                },
                rawName = "  Work  ",
            )
        }
        assertEquals(DEFAULT_ASSISTANT_ID, createdAssistantIds.single())
        assertEquals("Work", createdName)
        assertEquals(DEFAULT_ASSISTANT_ID, created.assistantId)
        assertEquals("Work", created.name)

        val blankError = runCatching {
            createWebFolder(
                createFolder = { _, _ -> error("blank folder name must not be created") },
                rawName = "   ",
            )
        }.exceptionOrNull()
        assertTrue("blank folder name must be rejected", blankError is BadRequestException)
        assertEquals("Folder name must not be blank", blankError?.message)

        val mainFolder = Folder(assistantId = DEFAULT_ASSISTANT_ID, name = "Main")
        assertSame(mainFolder, requireWebMainBotFolder(mainFolder))
        val legacyFolder = Folder(assistantId = Uuid.random(), name = "Legacy")
        val legacyError = assertThrows(NotFoundException::class.java) {
            requireWebMainBotFolder(legacyFolder)
        }
        assertEquals("Folder not found", legacyError.message)
        val missingError = assertThrows(NotFoundException::class.java) {
            requireWebMainBotFolder(null)
        }
        assertEquals("Folder not found", missingError.message)
    }

    @Test
    fun `conversation list helper queries pinned main bot filters private and maps generation state`() = runBlocking {
        val legacyId = Uuid.random()
        val visible = Uuid.random()
        val hidden = Uuid.random()
        val generating = Uuid.random()
        val queriedAssistantIds = mutableListOf<Uuid>()
        val generatingJob = Job()
        try {
            val result = withTimeout(2_000L) {
                listWebConversations(
                    conversationsOfAssistant = { assistantId ->
                        queriedAssistantIds += assistantId
                        listOf(
                            Conversation.ofId(visible, assistantId = legacyId),
                            Conversation.ofId(hidden, assistantId = DEFAULT_ASSISTANT_ID),
                            Conversation.ofId(generating, assistantId = DEFAULT_ASSISTANT_ID),
                        )
                    },
                    privateIds = setOf(hidden),
                    generationJobs = mapOf(generating to generatingJob),
                )
            }
            assertEquals(DEFAULT_ASSISTANT_ID, queriedAssistantIds.single())
            assertEquals(listOf(visible.toString(), generating.toString()), result.map { it.id })
            assertFalse(result[0].isGenerating)
            assertTrue(result[1].isGenerating)
        } finally {
            generatingJob.cancel()
        }
    }

    @Test
    fun `event stream helpers subscribe to pinned main bot conversations and folders`() = runBlocking {
        val conversationAssistantIds = mutableListOf<Uuid>()
        val folderAssistantIds = mutableListOf<Uuid>()
        val conversation = Conversation.ofId(Uuid.random())

        val conversationEvents = webConversationListEvents(
            conversationsOfAssistant = { assistantId ->
                conversationAssistantIds += assistantId
                flowOf(listOf(conversation))
            },
            generationJobs = MutableStateFlow<Map<Uuid, Job?>>(emptyMap()),
        )
        val conversationPayload = withTimeout(2_000L) { conversationEvents.first() }
        assertEquals(DEFAULT_ASSISTANT_ID, conversationAssistantIds.single())
        assertEquals("conversation_list_invalidate", conversationPayload.event)
        val conversationJson = Json.parseToJsonElement(conversationPayload.json).jsonObject
        assertEquals(
            DEFAULT_ASSISTANT_ID.toString(),
            conversationJson["assistantId"]?.jsonPrimitive?.content,
        )

        val folder = Folder(assistantId = DEFAULT_ASSISTANT_ID, name = "Main")
        val folderEvents = webFolderEvents { assistantId ->
            folderAssistantIds += assistantId
            flowOf(listOf(folder))
        }
        val folderPayload = withTimeout(2_000L) { folderEvents.first() }
        assertEquals(DEFAULT_ASSISTANT_ID, folderAssistantIds.single())
        assertEquals("folders", folderPayload.event)
        val folderJson = Json.parseToJsonElement(folderPayload.json).jsonObject
        assertEquals(
            DEFAULT_ASSISTANT_ID.toString(),
            folderJson["assistantId"]?.jsonPrimitive?.content,
        )
        val serializedFolders = folderJson["folders"]?.jsonArray
        assertEquals(1, serializedFolders?.size)
        assertEquals("Main", serializedFolders!![0].jsonObject["name"]?.jsonPrimitive?.content)
    }
}
