package me.rerere.rikkahub.data.db

import android.content.ContextWrapper
import androidx.paging.PagingSource
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.bot.MAIN_BOT_CONVERSATION_ID
import me.rerere.rikkahub.data.bot.SessionKind
import me.rerere.rikkahub.data.bot.TaskArtifact
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.dao.ConversationDAO
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.db.entity.ManagedFileEntity
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.db.entity.TaskArtifactEntity
import me.rerere.rikkahub.data.db.entity.TaskSessionEntity
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.db.fts.MessageSearchSource
import me.rerere.rikkahub.data.db.fts.SearchIndexMaintenance
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.WebFileOwnershipStore
import me.rerere.rikkahub.data.files.androidFileUri
import me.rerere.rikkahub.data.files.draftsReferenceUploadPath
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FilesRepository
import me.rerere.rikkahub.data.repository.TaskArtifactRepository
import me.rerere.rikkahub.data.repository.TaskSessionRepository
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.web.BadRequestException
import me.rerere.rikkahub.web.NotFoundException
import me.rerere.rikkahub.web.routes.WEB_FILE_NOT_FOUND
import me.rerere.rikkahub.web.routes.WEB_MAIN_BOT_ASSISTANT_ID
import me.rerere.rikkahub.web.routes.WebFilesAccess
import me.rerere.rikkahub.web.routes.asWebFileReferenceStore
import me.rerere.rikkahub.web.routes.requireArtifactBelongsToTask
import me.rerere.rikkahub.web.routes.requireVisibleTaskForWeb
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * End-to-end data-layer coverage for Web conversation isolation: legacy/info assistants,
 * Task/Scratchpad/unknown session kinds and folder paging must not leak through ownership
 * queries or Main-Bot-scoped FTS search, while local all-assistant search stays unchanged.
 */
@OptIn(ExperimentalUuidApi::class)
@RunWith(AndroidJUnit4::class)
class WebConversationIsolationInstrumentedTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val testDbName = "web-conversation-isolation-test"
    private lateinit var database: AppDatabase
    private lateinit var conversationDao: ConversationDAO
    private lateinit var fts: MessageFtsManager

    private val mainBotId = DEFAULT_ASSISTANT_ID.toString()
    private val infoAssistantId = Uuid.random().toString()
    private val legacyAssistantId = Uuid.random().toString()

    @Before
    fun setUp() {
        context.deleteDatabase(testDbName)
        database = AppDatabaseFactory.create(context, testDbName)
        conversationDao = database.conversationDao()
        fts = MessageFtsManager(database)
    }

    @After
    fun tearDown() {
        database.close()
        context.deleteDatabase(testDbName)
    }

    private suspend fun insertConversation(
        id: Uuid,
        assistantId: String,
        title: String,
        folderId: String = "",
    ) {
        conversationDao.insert(
            ConversationEntity(
                id = id.toString(),
                assistantId = assistantId,
                title = title,
                nodes = "[]",
                createAt = 1,
                updateAt = 2,
                chatSuggestions = "[]",
                isPinned = false,
                folderId = folderId,
            )
        )
    }

    private suspend fun insertSession(id: Uuid, kind: String, title: String = "") {
        database.taskSessionDao().upsert(
            TaskSessionEntity(
                conversationId = id.toString(),
                sessionKind = kind,
                title = title,
                createdAtMs = 1,
                updatedAtMs = 2,
            )
        )
    }

    private suspend fun seedIndexedConversation(
        id: Uuid,
        assistantId: String,
        title: String,
        messageText: String,
    ): Conversation {
        insertConversation(id, assistantId, title)
        val node = MessageNode(
            id = Uuid.random(),
            messages = listOf(
                UIMessage(
                    role = MessageRole.USER,
                    parts = listOf(UIMessagePart.Text(messageText)),
                )
            ),
            selectIndex = 0,
        )
        database.messageNodeDao().insert(
            MessageNodeEntity(
                id = node.id.toString(),
                conversationId = id.toString(),
                nodeIndex = 0,
                messages = JsonInstant.encodeToString(node.messages),
                selectIndex = 0,
            )
        )
        return Conversation.ofId(id, Uuid.parse(assistantId)).copy(
            title = title,
            messageNodes = listOf(node),
        )
    }

    @Test
    fun visibleConversationLookupRequiresMainBotOwnershipAndNonPrivateSession() = runBlocking {
        val mainVisible = Uuid.random()
        val mainBotRow = Uuid.random()
        val legacy = Uuid.random()
        val info = Uuid.random()
        val task = Uuid.random()
        val scratchpad = Uuid.random()
        val unknownKind = Uuid.random()

        insertConversation(mainVisible, mainBotId, "Main visible")
        insertConversation(mainBotRow, mainBotId, "Main row")
        insertSession(mainBotRow, SessionKind.MAIN_BOT.wire, "Main row")
        insertConversation(legacy, legacyAssistantId, "Legacy")
        insertConversation(info, infoAssistantId, "Info")
        insertConversation(task, mainBotId, "Task")
        insertSession(task, SessionKind.TASK.wire, "Task")
        insertConversation(scratchpad, mainBotId, "Scratchpad")
        insertSession(scratchpad, SessionKind.SCRATCHPAD.wire, "Scratchpad")
        insertConversation(unknownKind, mainBotId, "Unknown")
        insertSession(unknownKind, "future_unknown_kind", "Unknown")

        val visibleIds = listOf(mainVisible, mainBotRow)
        val hiddenIds = listOf(legacy, info, task, scratchpad, unknownKind, Uuid.random())

        for (id in visibleIds) {
            assertNotNull(
                "Main Bot conversation $id must be visible",
                conversationDao.getVisibleConversationOfAssistant(id.toString(), mainBotId),
            )
            assertTrue(conversationDao.existsVisibleConversationOfAssistant(id.toString(), mainBotId))
        }
        for (id in hiddenIds) {
            assertNull(
                "Hidden conversation $id must not resolve for the Main Bot",
                conversationDao.getVisibleConversationOfAssistant(id.toString(), mainBotId),
            )
            assertFalse(conversationDao.existsVisibleConversationOfAssistant(id.toString(), mainBotId))
        }

        // The predicate is owner-parameterised, so legacy assistants still resolve their own
        // rows through the same query when explicitly requested.
        assertEquals(
            legacy.toString(),
            conversationDao.getVisibleConversationOfAssistant(legacy.toString(), legacyAssistantId)?.id,
        )
        assertEquals(
            info.toString(),
            conversationDao.getVisibleConversationOfAssistant(info.toString(), infoAssistantId)?.id,
        )

        assertEquals(
            setOf(mainVisible.toString(), mainBotRow.toString()),
            conversationDao.getConversationsOfAssistant(mainBotId).first().map { it.id }.toSet(),
        )
    }

    @Test
    fun folderPagingFiltersByAssistantOwnershipAndPrivateSessions() = runBlocking {
        val folderId = Uuid.random().toString()
        val mainVisible = Uuid.random()
        val mainBotRow = Uuid.random()
        val legacy = Uuid.random()
        val task = Uuid.random()

        insertConversation(mainVisible, mainBotId, "Main visible", folderId)
        insertConversation(mainBotRow, mainBotId, "Main row", folderId)
        insertSession(mainBotRow, SessionKind.MAIN_BOT.wire, "Main row")
        insertConversation(legacy, legacyAssistantId, "Legacy", folderId)
        insertConversation(task, mainBotId, "Task", folderId)
        insertSession(task, SessionKind.TASK.wire, "Task")

        val mainPage = conversationDao
            .getConversationsOfFolderPaging(folderId, mainBotId)
            .load(PagingSource.LoadParams.Refresh<Int>(key = null, loadSize = 20, placeholdersEnabled = false))
        assertTrue(mainPage is PagingSource.LoadResult.Page)
        assertEquals(
            setOf(mainVisible.toString(), mainBotRow.toString()),
            (mainPage as PagingSource.LoadResult.Page).data.map { it.id }.toSet(),
        )

        val legacyPage = conversationDao
            .getConversationsOfFolderPaging(folderId, legacyAssistantId)
            .load(PagingSource.LoadParams.Refresh<Int>(key = null, loadSize = 20, placeholdersEnabled = false))
        assertTrue(legacyPage is PagingSource.LoadResult.Page)
        assertEquals(
            setOf(legacy.toString()),
            (legacyPage as PagingSource.LoadResult.Page).data.map { it.id }.toSet(),
        )
    }

    @Test
    fun mainBotVisibleSearchExcludesLegacyTaskAndForeignOwnedMemoryRowsBeforeLimit() = runBlocking {
        val mainId = Uuid.random()
        val legacyId = Uuid.random()
        val taskId = Uuid.random()

        val main = seedIndexedConversation(mainId, mainBotId, "Main", "isolationtoken main visible")
        val legacy = seedIndexedConversation(legacyId, legacyAssistantId, "Legacy", "isolationtoken legacy secret")
        val task = seedIndexedConversation(taskId, mainBotId, "Task", "isolationtoken task secret")
        insertSession(taskId, SessionKind.TASK.wire, "Task metadata")

        database.memoryDao().insertMemory(
            MemoryEntity(assistantId = "__global__", content = "isolationtoken global note", updatedAtMs = 10)
        )
        database.memoryDao().insertMemory(
            MemoryEntity(assistantId = legacyAssistantId, content = "isolationtoken legacy note", updatedAtMs = 11)
        )

        fts.indexConversation(main)
        fts.indexConversation(legacy)
        fts.indexConversation(task)
        fts.syncAllMemories()

        val visible = fts.search(
            keyword = "isolationtoken",
            assistantId = mainBotId,
            visibleMainBotOnly = true,
        )
        assertEquals(2, visible.size)
        assertEquals(
            setOf(
                mainId.toString() to MessageSearchSource.MESSAGE,
                MAIN_BOT_CONVERSATION_ID.toString() to MessageSearchSource.MEMORY,
            ),
            visible.map { it.conversationId to it.source }.toSet(),
        )

        // Existing assistant-scoped API (tool search) keeps Task hits but still excludes legacy
        // assistant rows; all-assistant search (local phone UI) keeps legacy and task hits.
        val assistantScoped = fts.search("isolationtoken", assistantId = mainBotId)
        assertTrue(assistantScoped.any { it.conversationId == mainId.toString() })
        assertTrue(assistantScoped.any { it.conversationId == taskId.toString() })
        assertFalse(assistantScoped.any { it.conversationId == legacyId.toString() })

        val allAssistants = fts.search("isolationtoken")
        assertTrue(allAssistants.any { it.conversationId == legacyId.toString() })
        assertTrue(allAssistants.any { it.conversationId == taskId.toString() })
        assertEquals(2, allAssistants.count { it.source == MessageSearchSource.MEMORY })
    }

    private suspend fun insertMessageNode(
        conversationId: Uuid,
        messages: List<UIMessage>,
        selectIndex: Int = 0,
        nodeIndex: Int = 0,
    ) {
        database.messageNodeDao().insert(
            MessageNodeEntity(
                id = Uuid.random().toString(),
                conversationId = conversationId.toString(),
                nodeIndex = nodeIndex,
                messages = JsonInstant.encodeToString(messages),
                selectIndex = selectIndex,
            )
        )
    }

    private suspend fun insertTaskRow(
        taskId: Uuid,
        parentId: Uuid?,
        updatedAtMs: Long,
    ) {
        insertConversation(taskId, mainBotId, "Task ${taskId.toString().take(8)}")
        database.taskSessionDao().upsert(
            TaskSessionEntity(
                conversationId = taskId.toString(),
                parentConversationId = parentId?.toString(),
                sessionKind = SessionKind.TASK.wire,
                title = "Task",
                createdAtMs = 1,
                updatedAtMs = updatedAtMs,
            )
        )
    }

    private suspend fun insertArtifact(
        id: String,
        taskId: Uuid,
        uriOrPath: String? = null,
        content: String? = null,
    ) {
        database.taskArtifactDao().upsert(
            TaskArtifactEntity(
                id = id,
                taskConversationId = taskId.toString(),
                type = "text",
                title = "Artifact",
                description = "",
                uriOrPath = uriOrPath,
                content = content,
                createdAtMs = 1,
                exposeToParent = false,
            )
        )
    }

    private suspend fun <T> withWebRepository(
        rootFilesDir: File,
        block: suspend (ConversationRepository) -> T,
    ): T {
        val wrapper = object : ContextWrapper(context) {
            override fun getFilesDir(): File = rootFilesDir
        }
        val scope = AppScope()
        val repoFts = MessageFtsManager(database)
        val maintenance = SearchIndexMaintenance(
            context = context,
            database = database,
            messageFtsManager = repoFts,
            conversationDAO = conversationDao,
            messageNodeDAO = database.messageNodeDao(),
            favoriteDAO = database.favoriteDao(),
            appScope = scope,
        )
        val repo = ConversationRepository(
            conversationDAO = conversationDao,
            conversationCompactionDAO = database.conversationCompactionDao(),
            messageNodeDAO = database.messageNodeDao(),
            favoriteDAO = database.favoriteDao(),
            database = database,
            filesManager = FilesManager(
                wrapper,
                FilesRepository(database.managedFileDao()),
                scope,
            ),
            messageFtsManager = repoFts,
            searchIndexMaintenance = maintenance,
            taskArtifactRepository = TaskArtifactRepository(database.taskArtifactDao()),
        )
        try {
            return block(repo)
        } finally {
            scope.cancel()
        }
    }

    private class MapOwnershipStore : WebFileOwnershipStore {
        val owners = mutableMapOf<String, Uuid>()
        override suspend fun ownerOf(relativePath: String): Uuid? = owners[relativePath]
        override suspend fun claim(relativePath: String, assistantId: Uuid) {
            owners[relativePath] = assistantId
        }
        override suspend fun release(relativePath: String) {
            owners.remove(relativePath)
        }
        override suspend fun snapshot(): Map<String, Uuid> = owners.toMap()
        override suspend fun restoreFromBackup(entries: Map<String, Uuid>, filesDir: File) {
            owners.clear()
            owners.putAll(entries)
        }
        override suspend fun pruneMissing(filesDir: File) = Unit
    }

    @Test
    fun messageFileReferencesUseExactAppPathsEncodingsAndBranches() = runBlocking {
        val filesDir = File(context.cacheDir, "web-ref-${Uuid.random()}").apply { mkdirs() }
        try {
            val visible = Uuid.random()
            val legacy = Uuid.random()
            insertConversation(visible, mainBotId, "Visible")
            insertConversation(legacy, legacyAssistantId, "Legacy")
            val appUri = { relative: String -> androidFileUri("${filesDir.path}/$relative") }

            insertMessageNode(
                visible,
                listOf(
                    UIMessage(
                        role = MessageRole.USER,
                        parts = listOf(
                            UIMessagePart.Text("upload/body.png"),
                            UIMessagePart.Text("https://example.com/upload/ext.png"),
                            UIMessagePart.Text("${appUri("upload/suffix.png")}.bak"),
                            UIMessagePart.Text("file:///other/path/upload/external.png"),
                        ),
                    ),
                ),
            )
            withWebRepository(filesDir) { repo ->
                for (unreferenced in listOf(
                    "upload/body.png",
                    "upload/ext.png",
                    "upload/suffix.png",
                    "upload/external.png",
                )) {
                    assertFalse(unreferenced, repo.hasVisibleFileReferenceForAssistant(unreferenced, WEB_MAIN_BOT_ASSISTANT_ID))
                }
            }

            val rawName = "upload/raw space!.png"
            val encodedName = "upload/encoded 文件!.png"
            insertMessageNode(
                visible,
                listOf(
                    UIMessage(
                        role = MessageRole.USER,
                        parts = listOf(
                            UIMessagePart.Image(url = appUri(rawName)),
                            UIMessagePart.Image(url = appUri(encodedName)),
                        ),
                    ),
                ),
                nodeIndex = 1,
            )
            // Only the selected branch of a node counts for visibility.
            insertMessageNode(
                visible,
                listOf(
                    UIMessage.user(appUri("upload/unselected.png")),
                    UIMessage.user("nothing here"),
                ),
                selectIndex = 1,
                nodeIndex = 2,
            )

            // Hidden conversation references, including encodings Android Uri and URLEncoder use.
            val hiddenRaw = "upload/hidden file!.png"
            insertMessageNode(
                legacy,
                listOf(
                    UIMessage(
                        role = MessageRole.USER,
                        parts = listOf(UIMessagePart.Image(url = appUri(hiddenRaw))),
                    ),
                    UIMessage.user(
                        "file://${filesDir.path}/upload/hidden%20encoded%21.png",
                    ),
                ),
            )

            withWebRepository(filesDir) { repo ->
                assertTrue(repo.hasVisibleFileReferenceForAssistant(rawName, WEB_MAIN_BOT_ASSISTANT_ID))
                assertTrue(repo.hasVisibleFileReferenceForAssistant(encodedName, WEB_MAIN_BOT_ASSISTANT_ID))
                assertFalse(repo.hasVisibleFileReferenceForAssistant("upload/unselected.png", WEB_MAIN_BOT_ASSISTANT_ID))
                assertTrue(
                    repo.hasVisibleConversationFileReferenceOutsideSelectedBranchForAssistant(
                        "upload/unselected.png",
                        WEB_MAIN_BOT_ASSISTANT_ID,
                    )
                )
                assertFalse(
                    repo.hasVisibleConversationFileReferenceOutsideSelectedBranchForAssistant(
                        rawName,
                        WEB_MAIN_BOT_ASSISTANT_ID,
                    )
                )
                assertFalse(repo.hasVisibleFileReferenceForAssistant(hiddenRaw, WEB_MAIN_BOT_ASSISTANT_ID))
                assertTrue(repo.hasNonVisibleFileReferenceForAssistant(hiddenRaw, WEB_MAIN_BOT_ASSISTANT_ID))
                assertTrue(
                    repo.hasNonVisibleFileReferenceForAssistant("upload/hidden encoded!.png", WEB_MAIN_BOT_ASSISTANT_ID)
                )
            }

            // Drafts and task artifacts are conservative deletion blockers using the same
            // exact local-path matching and no-follow draft traversal.
            val draftsDir = File(filesDir, "chat_drafts").apply { mkdirs() }
            File(draftsDir, "draft.json").writeText(
                """{"parts":[{"type":"image","url":"${appUri("upload/draft file.png")}"}]}"""
            )
            assertTrue(draftsReferenceUploadPath(filesDir, "upload/draft file.png"))
            assertFalse(draftsReferenceUploadPath(filesDir, "upload/other.png"))

            val artifactTask = Uuid.random()
            insertConversation(artifactTask, mainBotId, "Artifact task")
            insertArtifact(
                id = "artifact-path",
                taskId = artifactTask,
                uriOrPath = appUri("upload/artifact file.png"),
            )
            insertArtifact(
                id = "artifact-content",
                taskId = artifactTask,
                content = """<img src="${appUri("upload/artifact content.png")}">""",
            )
            insertArtifact(
                id = "artifact-external",
                taskId = artifactTask,
                uriOrPath = "file:///other/path/upload/external.png",
            )
            withWebRepository(filesDir) { repo ->
                assertTrue(repo.hasTaskArtifactFileReferenceForAssistant("upload/artifact file.png"))
                assertTrue(repo.hasTaskArtifactFileReferenceForAssistant("upload/artifact content.png"))
                assertFalse(repo.hasTaskArtifactFileReferenceForAssistant("upload/external.png"))
            }
        } finally {
            filesDir.deleteRecursively()
        }
    }

    @Test
    fun productionReferenceStoreBlocksDeletionForSettingsDraftsArtifactsAndHiddenMessages() = runBlocking {
        val filesDir = File(context.cacheDir, "web-delete-${Uuid.random()}").apply { mkdirs() }
        try {
            val upload = File(filesDir, "upload").apply { mkdirs() }
            val paths = listOf(
                "upload/owned.png",
                "upload/settings.png",
                "upload/draft.png",
                "upload/artifact.png",
                "upload/hidden file!.png",
                "upload/unselected-branch.png",
            )
            paths.forEach { File(filesDir, it).apply { parentFile!!.mkdirs(); writeText("x") } }

            val visible = Uuid.random()
            val hidden = Uuid.random()
            insertConversation(visible, mainBotId, "Visible")
            insertConversation(hidden, legacyAssistantId, "Hidden")
            insertMessageNode(
                visible,
                listOf(
                    UIMessage.user(androidFileUri(File(upload, "unselected-branch.png").path)),
                    UIMessage.user("selected branch"),
                ),
                selectIndex = 1,
            )
            insertMessageNode(
                hidden,
                listOf(
                    UIMessage(
                        role = MessageRole.USER,
                        parts = listOf(
                            UIMessagePart.Image(
                                url = androidFileUri(File(upload, "hidden file!.png").path),
                            )
                        ),
                    )
                ),
            )
            val draftsDir = File(filesDir, "chat_drafts").apply { mkdirs() }
            File(draftsDir, "draft.json").writeText(
                """{"parts":[{"type":"image","url":"${androidFileUri(File(upload, "draft.png").path)}"}]}"""
            )
            val artifactTask = Uuid.random()
            insertConversation(artifactTask, mainBotId, "Artifact task")
            insertArtifact(
                id = "artifact-delete",
                taskId = artifactTask,
                uriOrPath = androidFileUri(File(upload, "artifact.png").path),
            )
            val settings = Settings(
                assistants = listOf(
                    Assistant(
                        id = DEFAULT_ASSISTANT_ID,
                        name = "Main Bot",
                        avatar = Avatar.Image(androidFileUri(File(upload, "settings.png").path)),
                    )
                )
            )
            val ownership = MapOwnershipStore().apply {
                paths.forEach { owners[it] = WEB_MAIN_BOT_ASSISTANT_ID }
            }
            withWebRepository(filesDir) { repo ->
                val access = WebFilesAccess(
                    ownershipStore = ownership,
                    referenceStore = repo.asWebFileReferenceStore({ settings }, filesDir),
                )
                fun entity(relativePath: String) = ManagedFileEntity(
                    id = 1L,
                    folder = "upload",
                    relativePath = relativePath,
                    displayName = relativePath.substringAfter('/'),
                    mimeType = "image/png",
                    sizeBytes = 1,
                    createdAt = 1,
                    updatedAt = 1,
                )
                for (protected in paths.drop(1)) {
                    val error = runCatching { access.requireDeletableEntity(entity(protected)) }.exceptionOrNull()
                    assertTrue("$protected must be blocked, got $error", error is NotFoundException)
                    assertEquals(WEB_FILE_NOT_FOUND, error?.message)
                }
                assertEquals("upload/owned.png", access.requireDeletableEntity(entity("upload/owned.png")))
            }
        } finally {
            filesDir.deleteRecursively()
        }
    }

    @Test
    fun visibleTaskFeedFiltersInSqlBeforeLimitAndExposesOnlyMainBotVisibleParents() = runBlocking {
        val visibleParent = Uuid.random()
        val mainBotSessionParent = Uuid.random()
        val otherParent = Uuid.random()
        val privateParent = Uuid.random()
        val missingParent = Uuid.random()
        insertConversation(visibleParent, mainBotId, "Visible parent")
        insertConversation(mainBotSessionParent, mainBotId, "Main bot parent")
        insertSession(mainBotSessionParent, SessionKind.MAIN_BOT.wire, "Main bot parent")
        insertConversation(otherParent, legacyAssistantId, "Other assistant parent")
        insertConversation(privateParent, mainBotId, "Private parent")
        insertSession(privateParent, SessionKind.TASK.wire, "Private parent")

        val hiddenIds = mutableListOf<Uuid>()
        repeat(205) { index ->
            val hidden = when (index % 3) {
                0 -> otherParent
                1 -> privateParent
                else -> missingParent
            }
            val taskId = Uuid.random()
            hiddenIds += taskId
            insertTaskRow(taskId, hidden, updatedAtMs = 10_000L + index)
        }
        val hiddenIdStrings = hiddenIds.map { it.toString() }.toSet()
        val visibleTasks = Uuid.random() to 1L
        val visibleTasks2 = Uuid.random() to 2L
        val visibleTasks3 = Uuid.random() to 3L
        val mainBotTask = Uuid.random() to 4L
        listOf(visibleTasks, visibleTasks2, visibleTasks3).forEach { (id, updated) ->
            insertTaskRow(id, visibleParent, updatedAtMs = updated)
        }
        insertTaskRow(mainBotTask.first, mainBotSessionParent, updatedAtMs = mainBotTask.second)

        val firstPage = database.taskWebDao().listVisibleTasksForAssistant(mainBotId, limit = 2, offset = 0)
        assertEquals(
            listOf(mainBotTask.first.toString(), visibleTasks3.first.toString()),
            firstPage.map { it.conversationId },
        )
        val secondPage = database.taskWebDao().listVisibleTasksForAssistant(mainBotId, limit = 2, offset = 1)
        assertEquals(
            listOf(visibleTasks3.first.toString(), visibleTasks2.first.toString()),
            secondPage.map { it.conversationId },
        )
        val allVisible = database.taskWebDao().listVisibleTasksForAssistant(mainBotId, limit = 200, offset = 0)
        assertEquals(4, allVisible.size)
        assertTrue(allVisible.none { it.conversationId in hiddenIdStrings })
        assertTrue(database.taskWebDao().listVisibleTasksForAssistant(legacyAssistantId, 200, 0).isEmpty())

        val taskRepo = TaskSessionRepository(
            dao = database.taskSessionDao(),
            webTaskDao = database.taskWebDao(),
        )
        val visibleTask = requireVisibleTaskForWeb(taskRepo, visibleTasks.first.toString())
        assertEquals(visibleTasks.first, visibleTask.conversationId)
        for (hiddenId in listOf(hiddenIds.first(), Uuid.random())) {
            val error = runCatching { requireVisibleTaskForWeb(taskRepo, hiddenId.toString()) }.exceptionOrNull()
            assertTrue(error is NotFoundException)
            assertEquals("Task session not found", error?.message)
        }
        val malformed = runCatching { requireVisibleTaskForWeb(taskRepo, "not-a-uuid") }.exceptionOrNull()
        assertTrue(malformed is BadRequestException)
        val unavailable = runCatching { requireVisibleTaskForWeb(null, visibleTasks.first.toString()) }.exceptionOrNull()
        assertTrue(unavailable is NotFoundException)

        val artifact = TaskArtifact(
            id = "artifact-1",
            taskConversationId = visibleTask.conversationId,
            type = me.rerere.rikkahub.data.bot.ArtifactType.TEXT,
            title = "Report",
            description = "",
            createdAtMs = 1,
        )
        assertEquals(artifact, requireArtifactBelongsToTask(visibleTask, artifact))
        val otherTask = requireVisibleTaskForWeb(taskRepo, visibleTasks2.first.toString())
        val wrongArtifact = runCatching { requireArtifactBelongsToTask(otherTask, artifact) }.exceptionOrNull()
        assertTrue(wrongArtifact is NotFoundException)
        assertEquals("Task artifact not found", wrongArtifact?.message)
    }
}
