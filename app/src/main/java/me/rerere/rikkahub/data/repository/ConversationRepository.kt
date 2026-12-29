package me.rerere.rikkahub.data.repository

import android.database.sqlite.SQLiteBlobTooBigException
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.util.Log
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.PagingSource
import androidx.paging.map
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import me.rerere.common.android.Logging
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.db.fts.MessageSearchScope
import me.rerere.rikkahub.data.db.fts.MessageSearchSort
import me.rerere.rikkahub.data.db.fts.SearchIndexMaintenance
import me.rerere.rikkahub.data.db.dao.ConversationDAO
import me.rerere.rikkahub.data.db.dao.ConversationCompactionDAO
import me.rerere.rikkahub.data.db.dao.FavoriteDAO
import me.rerere.rikkahub.data.db.dao.MessageNodeDAO
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.db.entity.ConversationCompactionEntity
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.files.ChatDraftStore
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.messageJsonReferencesUploadPath
import me.rerere.rikkahub.data.files.messageJsonReferencesUploadPathOutsideSelectedBranch
import me.rerere.rikkahub.data.files.normalizeUploadPathOrNull
import me.rerere.rikkahub.data.files.textOrJsonReferencesUploadPath
import me.rerere.rikkahub.data.files.uploadReferencePrefilterText
import me.rerere.rikkahub.data.files.urlReferencesUploadPath
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationCompaction
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.replaceLoneSurrogates
import java.time.Instant
import kotlin.uuid.Uuid

internal inline fun <T> readMessageNodePageOrNull(
    readPage: () -> List<T>,
    onUnreadable: (RuntimeException) -> Unit,
): List<T>? = try {
    readPage()
} catch (e: SQLiteBlobTooBigException) {
    onUnreadable(e)
    null
} catch (e: CancellationException) {
    // CancellationException is an IllegalStateException, not a corrupt cursor to recover from.
    throw e
} catch (e: IllegalStateException) {
    onUnreadable(e)
    null
}

class ConversationRepository(
    private val conversationDAO: ConversationDAO,
    private val conversationCompactionDAO: ConversationCompactionDAO,
    private val messageNodeDAO: MessageNodeDAO,
    private val favoriteDAO: FavoriteDAO,
    private val database: AppDatabase,
    private val filesManager: FilesManager,
    private val messageFtsManager: MessageFtsManager,
    private val searchIndexMaintenance: SearchIndexMaintenance,
    private val draftStore: ChatDraftStore? = null,
    private val taskArtifactRepository: TaskArtifactRepository? = null,
    private val taskSessionRepository: TaskSessionRepository? = null,
    private val removeWidgetState: (Uuid, Uuid?) -> Unit = { _, _ -> },
) {
    companion object {
        private const val TAG = "ConversationRepository"
        private const val PAGE_SIZE = 20
        private const val INITIAL_LOAD_SIZE = 40
    }

    suspend fun hasFileReference(fileUrl: String): Boolean =
        messageNodeDAO.hasFileReference(JsonInstant.encodeToString(fileUrl))

    suspend fun hasFileReferenceExcludingConversation(fileUrl: String, conversationId: Uuid): Boolean =
        messageNodeDAO.hasFileReferenceExcludingConversation(
            JsonInstant.encodeToString(fileUrl),
            conversationId.toString(),
        )

    /**
     * True only when [relativePath] (an `upload/<leaf>` path) is referenced by the selected
     * message of a node in a visible Main Bot conversation for [assistantId]. Private
     * Task/Scratchpad/unknown-kind and legacy-assistant conversations are excluded inside SQL;
     * the exact local path/URI match (raw, encoded, Unicode and reserved characters) is
     * evaluated against this app's filesDir with boundary checks so body text, external URLs
     * and suffix lookalikes never grant access.
     */
    suspend fun hasVisibleFileReferenceForAssistant(relativePath: String, assistantId: Uuid): Boolean {
        val canonical = normalizeUploadPathOrNull(relativePath) ?: return false
        val filesDir = filesManager.filesDir()
        val prefilter = uploadReferencePrefilterText(canonical)
        val nodes = messageNodeDAO.listVisibleMessageNodesForAssistant(
            assistantId = assistantId.toString(),
            prefilter = prefilter,
            scanAll = prefilter.isEmpty(),
        )
        return nodes.any { node ->
            messageJsonReferencesUploadPath(
                messagesJson = node.messages,
                relativePath = canonical,
                filesDir = filesDir,
                selectedIndex = node.selectIndex,
            )
        }
    }

    /**
     * True when [relativePath] is referenced outside the selected branch of a node in a
     * visible Main Bot conversation for [assistantId]. Conservative for destructive operations:
     * an unselected branch can be selected again, so deleting the file would break history.
     */
    suspend fun hasVisibleConversationFileReferenceOutsideSelectedBranchForAssistant(
        relativePath: String,
        assistantId: Uuid,
    ): Boolean {
        val canonical = normalizeUploadPathOrNull(relativePath) ?: return false
        val filesDir = filesManager.filesDir()
        val prefilter = uploadReferencePrefilterText(canonical)
        val nodes = messageNodeDAO.listVisibleMessageNodesForAssistant(
            assistantId = assistantId.toString(),
            prefilter = prefilter,
            scanAll = prefilter.isEmpty(),
        )
        return nodes.any { node ->
            messageJsonReferencesUploadPathOutsideSelectedBranch(
                messagesJson = node.messages,
                relativePath = canonical,
                filesDir = filesDir,
                selectedIndex = node.selectIndex,
            )
        }
    }

    /**
     * True when any conversation outside the Web-visible Main Bot scope references the file in
     * any branch. Conservative for destructive operations.
     */
    suspend fun hasNonVisibleFileReferenceForAssistant(relativePath: String, assistantId: Uuid): Boolean {
        val canonical = normalizeUploadPathOrNull(relativePath) ?: return false
        val filesDir = filesManager.filesDir()
        val prefilter = uploadReferencePrefilterText(canonical)
        val nodes = messageNodeDAO.listNonVisibleMessageNodesForAssistant(
            assistantId = assistantId.toString(),
            prefilter = prefilter,
            scanAll = prefilter.isEmpty(),
        )
        return nodes.any { node ->
            messageJsonReferencesUploadPath(
                messagesJson = node.messages,
                relativePath = canonical,
                filesDir = filesDir,
                selectedIndex = null,
            )
        }
    }

    /** Conservative delete protection for task artifacts referencing an upload by path/content. */
    suspend fun hasTaskArtifactFileReferenceForAssistant(relativePath: String): Boolean =
        withContext(Dispatchers.IO) {
            val canonical = normalizeUploadPathOrNull(relativePath) ?: return@withContext false
            val filesDir = filesManager.filesDir()
            val prefilter = uploadReferencePrefilterText(canonical)
            val scanAll = prefilter.isEmpty()
            val sql = "SELECT uri_or_path, content FROM task_artifacts WHERE (" +
                ":scanAll != 0 OR instr(COALESCE(uri_or_path, ''), ?) > 0 " +
                "OR instr(COALESCE(content, ''), ?) > 0)"
            val params = arrayOf<Any>(if (scanAll) 1 else 0, prefilter, prefilter)
            database.openHelper.readableDatabase.query(sql, params).use { cursor ->
                val uriIndex = cursor.getColumnIndex("uri_or_path")
                val contentIndex = cursor.getColumnIndex("content")
                while (cursor.moveToNext()) {
                    val uri = if (uriIndex >= 0 && !cursor.isNull(uriIndex)) cursor.getString(uriIndex) else null
                    if (uri != null && urlReferencesUploadPath(uri, canonical, filesDir)) {
                        return@withContext true
                    }
                    val content = if (contentIndex >= 0 && !cursor.isNull(contentIndex)) {
                        cursor.getString(contentIndex)
                    } else {
                        null
                    }
                    if (content != null && textOrJsonReferencesUploadPath(content, canonical, filesDir)) {
                        return@withContext true
                    }
                }
            }
            false
        }

    suspend fun getRecentConversations(assistantId: Uuid, limit: Int = 10): List<Conversation> {
        return conversationDAO.getRecentConversationsOfAssistant(
            assistantId = assistantId.toString(),
            limit = limit
        ).map { entity ->
            val nodes = loadMessageNodes(entity.id)
            conversationEntityToConversation(entity, nodes)
        }
    }

    /** Recent conversations across all legacy assistants, updated at or after [cutoffMs]. */
    suspend fun getConversationsUpdatedSince(cutoffMs: Long, limit: Int = 200): List<Conversation> {
        return conversationDAO.getConversationsUpdatedSince(cutoffMs, limit).map { entity ->
            val nodes = loadMessageNodes(entity.id)
            conversationEntityToConversation(entity, nodes)
        }
    }

    /**
     * Lightweight metadata-only recent conversations lookup (never loads message_node rows)
     * that excludes Scratchpad and Task sessions in SQL plus any additional [excludeIds].
     */
    suspend fun getRecentConversationSummaries(
        assistantId: Uuid,
        limit: Int = 10,
        excludeIds: Set<Uuid> = emptySet(),
    ): List<Conversation> {
        val fetchLimit = (limit + excludeIds.size).coerceIn(1, 100)
        return conversationDAO.getRecentConversationsOfAssistantLightExcludingScratchpads(
            assistantId = assistantId.toString(),
            limit = fetchLimit,
        ).map { summary ->
            conversationSummaryToConversation(summary)
        }.filterNot { it.id in excludeIds }.take(limit)
    }

    suspend fun isPrivateSession(id: Uuid) = conversationDAO.isPrivateSession(id.toString())

    fun historyKinds() = conversationDAO.historyKinds().map { rows ->
        rows.associate { Uuid.parse(it.id) to me.rerere.rikkahub.data.bot.SessionKind.fromWire(it.kind) }
    }

    fun getAllConversationsLight(): Flow<List<Conversation>> {
        // HistoryPage renders explicit Scratchpad/Task filter tabs, so this repository method
        // intentionally exposes all kinds; the generic DAO list methods are filtered.
        return conversationDAO.getAllLightIncludingPrivate().map { list ->
            list.map { conversationSummaryToConversation(it) }
        }
    }

    fun getConversationsOfAssistant(assistantId: Uuid): Flow<List<Conversation>> {
        return conversationDAO
            .getConversationsOfAssistant(assistantId.toString())
            .map { flow ->
                flow.map { entity ->
                    // 列表视图不需要完整的 nodes，使用空列表
                    conversationEntityToConversation(entity, emptyList())
                }
            }
    }

    fun getConversationsOfAssistantPaging(assistantId: Uuid): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = { conversationDAO.getConversationsOfAssistantPaging(assistantId.toString()) }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    suspend fun getConversationsOfAssistantPage(
        assistantId: Uuid,
        offset: Int,
        limit: Int,
    ): ConversationPageResult {
        val pagingSource = conversationDAO.getConversationsOfAssistantPaging(assistantId.toString())
        return try {
            when (
                val result = pagingSource.load(
                    PagingSource.LoadParams.Refresh(
                        key = if (offset == 0) null else offset,
                        loadSize = limit,
                        placeholdersEnabled = false
                    )
                )
            ) {
                is PagingSource.LoadResult.Page -> ConversationPageResult(
                    items = result.data.map { entity ->
                        conversationSummaryToConversation(entity)
                    },
                    nextOffset = result.nextKey
                )

                is PagingSource.LoadResult.Error -> throw result.throwable
                is PagingSource.LoadResult.Invalid -> ConversationPageResult(emptyList(), null)
            }
        } finally {
            pagingSource.invalidate()
        }
    }

    suspend fun searchConversationsOfAssistantPage(
        assistantId: Uuid,
        titleKeyword: String,
        offset: Int,
        limit: Int,
    ): ConversationPageResult {
        val pagingSource = conversationDAO.searchConversationsOfAssistantPaging(
            assistantId = assistantId.toString(),
            searchText = titleKeyword
        )
        return try {
            when (
                val result = pagingSource.load(
                    PagingSource.LoadParams.Refresh(
                        key = if (offset == 0) null else offset,
                        loadSize = limit,
                        placeholdersEnabled = false
                    )
                )
            ) {
                is PagingSource.LoadResult.Page -> ConversationPageResult(
                    items = result.data.map { entity ->
                        conversationSummaryToConversation(entity)
                    },
                    nextOffset = result.nextKey
                )

                is PagingSource.LoadResult.Error -> throw result.throwable
                is PagingSource.LoadResult.Invalid -> ConversationPageResult(emptyList(), null)
            }
        } finally {
            pagingSource.invalidate()
        }
    }

    suspend fun getUnfiledConversationsOfAssistantPage(
        assistantId: Uuid,
        offset: Int,
        limit: Int,
    ): ConversationPageResult = loadConversationPage(
        conversationDAO.getUnfiledConversationsOfAssistantPaging(assistantId.toString()),
        offset,
        limit,
    )

    suspend fun getConversationsOfFolderPage(
        folderId: Uuid,
        assistantId: Uuid,
        offset: Int,
        limit: Int,
    ): ConversationPageResult = loadConversationPage(
        conversationDAO.getConversationsOfFolderPaging(folderId.toString(), assistantId.toString()),
        offset,
        limit,
    )

    private suspend fun loadConversationPage(
        pagingSource: PagingSource<Int, LightConversationEntity>,
        offset: Int,
        limit: Int,
    ): ConversationPageResult {
        return try {
            when (
                val result = pagingSource.load(
                    PagingSource.LoadParams.Refresh(
                        key = if (offset == 0) null else offset,
                        loadSize = limit,
                        placeholdersEnabled = false
                    )
                )
            ) {
                is PagingSource.LoadResult.Page -> ConversationPageResult(
                    items = result.data.map { entity ->
                        conversationSummaryToConversation(entity)
                    },
                    nextOffset = result.nextKey
                )

                is PagingSource.LoadResult.Error -> throw result.throwable
                is PagingSource.LoadResult.Invalid -> ConversationPageResult(emptyList(), null)
            }
        } finally {
            pagingSource.invalidate()
        }
    }

    fun searchConversations(titleKeyword: String): Flow<List<Conversation>> {
        return conversationDAO
            .searchConversations(titleKeyword)
            .map { flow ->
                flow.map { entity ->
                    conversationEntityToConversation(entity, emptyList())
                }
            }
    }

    fun searchConversationsPaging(titleKeyword: String): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = { conversationDAO.searchConversationsPaging(titleKeyword) }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    fun searchConversationsOfAssistant(assistantId: Uuid, titleKeyword: String): Flow<List<Conversation>> {
        return conversationDAO
            .searchConversationsOfAssistant(assistantId.toString(), titleKeyword)
            .map { flow ->
                flow.map { entity ->
                    conversationEntityToConversation(entity, emptyList())
                }
            }
    }

    fun searchConversationsOfAssistantPaging(assistantId: Uuid, titleKeyword: String): Flow<PagingData<Conversation>> =
        Pager(
            config = PagingConfig(
                pageSize = PAGE_SIZE,
                initialLoadSize = INITIAL_LOAD_SIZE,
                enablePlaceholders = false
            ),
            pagingSourceFactory = {
                conversationDAO.searchConversationsOfAssistantPaging(
                    assistantId.toString(),
                    titleKeyword
                )
            }
        ).flow.map { pagingData ->
            pagingData.map { entity ->
                conversationSummaryToConversation(entity)
            }
        }

    suspend fun getConversationById(uuid: Uuid): Conversation? {
        val entity = conversationDAO.getConversationById(uuid.toString())
        return if (entity != null) {
            val nodes = loadMessageNodes(entity.id)
            conversationEntityToConversation(entity, nodes)
        } else null
    }

    /**
     * Ownership-checked read for Web-scoped callers: returns null unless the conversation
     * belongs to [assistantId] and is not private (Task/Scratchpad/unknown session kind).
     * Generic [getConversationById] stays unfiltered for local History/internal callers.
     */
    suspend fun getVisibleConversationForAssistant(uuid: Uuid, assistantId: Uuid): Conversation? {
        val entity = conversationDAO.getVisibleConversationOfAssistant(
            id = uuid.toString(),
            assistantId = assistantId.toString(),
        ) ?: return null
        val nodes = loadMessageNodes(entity.id)
        return conversationEntityToConversation(entity, nodes)
    }

    suspend fun existsVisibleConversationForAssistant(uuid: Uuid, assistantId: Uuid): Boolean =
        conversationDAO.existsVisibleConversationOfAssistant(
            id = uuid.toString(),
            assistantId = assistantId.toString(),
        )

    suspend fun existsConversationById(uuid: Uuid): Boolean {
        return conversationDAO.existsById(uuid.toString())
    }

    suspend fun countConversations(): Int {
        return conversationDAO.countAll()
    }

    suspend fun getCompaction(conversationId: Uuid): ConversationCompaction? =
        conversationCompactionDAO.getByConversationId(conversationId.toString())?.let { entity ->
            ConversationCompaction(
                conversationId = Uuid.parse(entity.conversationId),
                summary = entity.summary,
                tailStartNodeId = entity.tailStartNodeId?.let(Uuid::parse),
                sourceEndNodeId = Uuid.parse(entity.sourceEndNodeId),
                summaryModelId = Uuid.parse(entity.summaryModelId),
                isAuto = entity.isAuto,
                sourceTokenEstimate = entity.sourceTokenEstimate,
                createdAt = Instant.ofEpochMilli(entity.createdAt),
                microCompactWatermarkNodeId = entity.microCompactWatermarkNodeId?.let { runCatching { Uuid.parse(it) }.getOrNull() },
                pendingSummary = entity.pendingSummary,
                pendingSourceEndNodeId = entity.pendingSourceEndNodeId?.let { runCatching { Uuid.parse(it) }.getOrNull() },
                pendingTailStartNodeId = entity.pendingTailStartNodeId?.let { runCatching { Uuid.parse(it) }.getOrNull() },
                pendingSourceTokenEstimate = entity.pendingSourceTokenEstimate,
            )
        }

    suspend fun upsertCompaction(compaction: ConversationCompaction) {
        conversationCompactionDAO.upsert(
            ConversationCompactionEntity(
                conversationId = compaction.conversationId.toString(),
                summary = compaction.summary,
                tailStartNodeId = compaction.tailStartNodeId?.toString(),
                sourceEndNodeId = compaction.sourceEndNodeId.toString(),
                summaryModelId = compaction.summaryModelId.toString(),
                isAuto = compaction.isAuto,
                sourceTokenEstimate = compaction.sourceTokenEstimate,
                createdAt = compaction.createdAt.toEpochMilli(),
                microCompactWatermarkNodeId = compaction.microCompactWatermarkNodeId?.toString(),
                pendingSummary = compaction.pendingSummary,
                pendingSourceEndNodeId = compaction.pendingSourceEndNodeId?.toString(),
                pendingTailStartNodeId = compaction.pendingTailStartNodeId?.toString(),
                pendingSourceTokenEstimate = compaction.pendingSourceTokenEstimate,
            )
        )
    }

    suspend fun clearCompaction(conversationId: Uuid) {
        conversationCompactionDAO.deleteByConversationId(conversationId.toString())
    }

    suspend fun insertConversation(
        conversation: Conversation,
        updateSearchIndex: Boolean = true,
    ) {
        database.withTransaction {
            conversationDAO.insert(
                conversationToConversationEntity(conversation)
            )
            saveMessageNodes(conversation.id.toString(), conversation.messageNodes)
        }
        if (updateSearchIndex) {
            searchIndexMaintenance.withIndexRecovery(Unit) {
                messageFtsManager.indexConversation(conversation)
            }
        }
    }

    suspend fun updateConversation(
        conversation: Conversation,
        updateSearchIndex: Boolean = true,
    ) {
        database.withTransaction {
            conversationDAO.update(
                conversationToConversationEntity(conversation)
            )
            // 删除旧的节点，插入新的节点
            messageNodeDAO.deleteByConversation(conversation.id.toString())
            saveMessageNodes(conversation.id.toString(), conversation.messageNodes)
        }
        if (updateSearchIndex) {
            searchIndexMaintenance.withIndexRecovery(Unit) {
                messageFtsManager.indexConversation(conversation)
            }
        }
    }

    fun removeMessageWidgetState(conversationId: Uuid, messageId: Uuid) {
        removeWidgetState(conversationId, messageId)
    }

    suspend fun deleteConversation(conversation: Conversation) {
        // 获取完整的 Conversation（包含 messageNodes）以正确清理文件
        val fullConversation = if (conversation.messageNodes.isEmpty()) {
            getConversationById(conversation.id) ?: conversation
        } else {
            conversation
        }
        val conversationId = conversation.id.toString()
        database.withTransaction {
            // Explicit cleanup for every dependent table (FK cascades are the backstop for
            // rows whose legacy/backup provenance predates the v34 FKs). Delete by primary key
            // instead of round-tripping the whole entity: deletion only needs the id, and
            // re-encoding would needlessly fail on transient base64 message payloads.
            favoriteDAO.deleteByConversationId(conversationId)
            database.telegramChatDao().deleteByConversationId(conversationId)
            conversationCompactionDAO.deleteByConversationId(conversationId)
            taskArtifactRepository?.deleteRowsForTask(conversation.id)
            taskSessionRepository?.deleteRowsOnly(conversation.id)
            conversationDAO.deleteById(conversationId)
        }
        // Post-commit cleanup is best-effort per step: one cleanup failure must not skip the
        // remaining derived-index/file/draft/artifact cleanup. Cancellation still propagates,
        // and the first failure is rethrown after every step has been attempted.
        val cleanupFailures = runAllCleanupSteps(listOf<suspend () -> Unit>(
            // message_fts is a derived index over the same rows: only touch it after the
            // authoritative delete has committed, so a failed/rolled-back transaction can't
            // leave the conversation still present but unsearchable (matches insert/update,
            // which already index only after their transaction completes).
            {
                searchIndexMaintenance.withIndexRecovery(Unit) {
                    messageFtsManager.deleteConversation(conversationId)
                }
            },
            {
                // Old forks and a failed local copy may share nested tool attachments.
                val orphaned = fullConversation.files.filterNot { hasFileReference(it.toString()) }
                if (orphaned.isNotEmpty()) filesManager.deleteChatFiles(orphaned)
            },
            { draftStore?.discard(conversation.id) },
            { removeWidgetState(conversation.id, null) },
            // Staged task artifact files are removed after the DB transaction committed so a
            // rollback can never leave rows pointing at deleted files.
            { taskArtifactRepository?.deleteStagedFilesForTask(conversation.id) },
        ))
        cleanupFailures.firstOrNull()?.let { throw it }
    }

    /**
     * Assistant-scoped message search. [assistantId] is required so callers cannot fall back
     * to an all-assistant search accidentally; Task/Scratchpad filtering follows the generic
     * search semantics (Scratchpad excluded, Task metadata included).
     */
    suspend fun searchMessages(
        keyword: String,
        sort: MessageSearchSort = MessageSearchSort.RELEVANCE,
        assistantId: Uuid,
    ) = searchIndexMaintenance.withIndexRecovery(emptyList()) {
        messageFtsManager.search(keyword, sort, assistantId.toString())
    }

    /**
     * Web-scoped message search: only messages belonging to [assistantId] and visible Main Bot
     * sessions (no task_sessions row or explicit MAIN_BOT) plus shared/owned memories. Both
     * ownership and private-session exclusions are evaluated in SQL before LIMIT so hidden
     * rows cannot appear or crowd out visible results.
     */
    suspend fun searchVisibleMessagesForAssistant(
        keyword: String,
        assistantId: Uuid,
        sort: MessageSearchSort = MessageSearchSort.RELEVANCE,
    ) = searchIndexMaintenance.withIndexRecovery(emptyList()) {
        messageFtsManager.search(
            keyword = keyword,
            sort = sort,
            assistantId = assistantId.toString(),
            visibleMainBotOnly = true,
        )
    }

    suspend fun searchMessagesScoped(
        keyword: String,
        sort: MessageSearchSort = MessageSearchSort.RELEVANCE,
        scope: MessageSearchScope = MessageSearchScope.ALL,
        limit: Int = 80,
        assistantId: Uuid? = null,
    ) = searchIndexMaintenance.withIndexRecovery(emptyList()) {
        messageFtsManager.searchScoped(
            keyword = keyword,
            sort = sort,
            scope = scope,
            limit = limit,
            assistantId = assistantId?.toString(),
        )
    }

    suspend fun rebuildAllIndexes(onProgress: (current: Int, total: Int) -> Unit = { _, _ -> }) {
        searchIndexMaintenance.rebuildAllIndexes(onProgress)
    }

    /**
     * Repair the FTS5 search index when SQLite reports a malformed inverted index. Drops
     * and recreates both FTS virtual tables (freeing corrupted index pages), then re-indexes
     * every conversation, orphan task/artifact rows, and memory notes. Returns the number of
     * conversations re-indexed so the Doctor can report progress.
     */
    suspend fun repairAndRebuildIndexes(onProgress: (current: Int, total: Int) -> Unit = { _, _ -> }): Int {
        return searchIndexMaintenance.repairAndRebuildIndexes(onProgress)
    }

    suspend fun deleteConversationOfAssistant(assistantId: Uuid) {
        // Deliberately unfiltered: deleting an assistant removes its private conversations too.
        conversationDAO.getAllConversationsOfAssistant(assistantId.toString()).forEach { entity ->
            deleteConversation(conversationEntityToConversation(entity, emptyList()))
        }
    }

    fun conversationToConversationEntity(conversation: Conversation): ConversationEntity {
        require(conversation.messageNodes.none { it.messages.any { message -> message.hasBase64Part() } })
        return ConversationEntity(
            id = conversation.id.toString(),
            title = conversation.title.replaceLoneSurrogates(),
            nodes = "[]",  // nodes 现在存储在单独的表中
            createAt = conversation.createAt.toEpochMilli(),
            updateAt = conversation.updateAt.toEpochMilli(),
            assistantId = conversation.assistantId.toString(),
            chatSuggestions = JsonInstant.encodeToString(conversation.chatSuggestions).replaceLoneSurrogates(),
            isPinned = conversation.isPinned,
            customSystemPrompt = (conversation.customSystemPrompt ?: "").replaceLoneSurrogates(),
            modeInjectionIds = JsonInstant.encodeToString(conversation.modeInjectionIds),
            lorebookIds = JsonInstant.encodeToString(conversation.lorebookIds),
            workspaceCwd = conversation.workspaceCwd ?: "",
            folderId = conversation.folderId?.toString() ?: "",
            chatModelId = encodeChatModelId(conversation.chatModelId),
        )
    }

    fun conversationEntityToConversation(
        conversationEntity: ConversationEntity,
        messageNodes: List<MessageNode>
    ): Conversation = conversationEntityToConversationModel(conversationEntity, messageNodes)

    fun getPinnedConversations(): Flow<List<Conversation>> {
        return conversationDAO
            .getPinnedConversations()
            .map { flow ->
                flow.map { entity ->
                    conversationEntityToConversation(entity, emptyList())
                }
            }
    }

    /**
     * Atomically flips is_pinned and returns the resulting value, or null when the row no
     * longer exists. Never rewrites message nodes or metadata columns.
     */
    suspend fun togglePinStatus(conversationId: Uuid): Boolean? = database.withTransaction {
        val id = conversationId.toString()
        if (conversationDAO.togglePinStatus(id) == 0) return@withTransaction null
        conversationDAO.getPinnedState(id)?.let { it != 0 }
    }

    /**
     * 单列更新会话的文件夹归属，folderId 为 null 表示移出文件夹（未归类）。
     */
    suspend fun updateConversationFolderId(conversationId: Uuid, folderId: Uuid?) {
        conversationDAO.updateFolderId(
            id = conversationId.toString(),
            folderId = folderId?.toString() ?: ""
        )
    }

    /** Atomic single-column suggestions update; returns false when the row no longer exists. */
    suspend fun updateConversationChatSuggestions(
        conversationId: Uuid,
        suggestions: List<String>,
    ): Boolean {
        val encoded = JsonInstant.encodeToString(suggestions).replaceLoneSurrogates()
        return conversationDAO.updateChatSuggestions(conversationId.toString(), encoded) > 0
    }

    /** Atomic single-row injection update; never touches message_node rows or attachments. */
    suspend fun updateConversationInjections(
        conversationId: Uuid,
        modeInjectionIds: Set<Uuid>,
        lorebookIds: Set<Uuid>,
    ): Boolean {
        val encodedModeIds = JsonInstant.encodeToString(modeInjectionIds).replaceLoneSurrogates()
        val encodedLorebookIds = JsonInstant.encodeToString(lorebookIds).replaceLoneSurrogates()
        return conversationDAO.updateInjectionIds(
            conversationId.toString(),
            encodedModeIds,
            encodedLorebookIds,
        ) > 0
    }

    suspend fun updateConversationCustomSystemPrompt(
        conversationId: Uuid,
        prompt: String?,
    ): Boolean {
        val encoded = (prompt ?: "").replaceLoneSurrogates()
        return conversationDAO.updateCustomSystemPrompt(conversationId.toString(), encoded) > 0
    }

    suspend fun updateConversationWorkspaceCwd(
        conversationId: Uuid,
        cwd: String?,
    ): Boolean {
        val encoded = (cwd ?: "").replaceLoneSurrogates()
        return conversationDAO.updateWorkspaceCwd(conversationId.toString(), encoded) > 0
    }

    /**
     * Atomic single-column title update on an existing conversation row.
     * Never inserts a deleted row and never rewrites `message_node` rows or attachments.
     * When [onlyIfBlank] is true, only updates rows whose current title is blank.
     * Returns `true` if a row was updated.
     */
    suspend fun updateConversationTitle(
        conversationId: Uuid,
        title: String,
        onlyIfBlank: Boolean = false,
    ): Boolean {
        val idStr = conversationId.toString()
        val affected = if (onlyIfBlank) {
            conversationDAO.updateTitleIfBlank(idStr, title)
        } else {
            conversationDAO.updateTitle(idStr, title)
        }
        if (affected > 0) {
            // Keep FTS title metadata in sync without touching message_node rows or attachments.
            // FTS-only corruption auto-recovers; main database corruption still propagates.
            try {
                searchIndexMaintenance.withIndexRecovery(Unit) {
                    messageFtsManager.updateConversationTitle(idStr, title)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: SQLiteDatabaseCorruptException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "updateConversationTitle: failed to update FTS title metadata", e)
            }
        }
        return affected > 0
    }

    /**
     * 单列更新会话标题。刻意不走 [updateConversation]：抽屉列表项来自
     * [LightConversationEntity] 投影，messageNodes 为空，若传入 updateConversation
     * 会把消息节点全部删除重建，等于清空聊天记录。
     */
    suspend fun renameConversation(conversationId: Uuid, title: String) {
        conversationDAO.updateTitle(conversationId.toString(), title)
        searchIndexMaintenance.withIndexRecovery(Unit) {
            messageFtsManager.updateConversationTitle(conversationId.toString(), title)
        }
    }

    private fun conversationSummaryToConversation(entity: LightConversationEntity): Conversation {
        return Conversation(
            id = Uuid.parse(entity.id),
            assistantId = Uuid.parse(entity.assistantId),
            title = entity.title,
            isPinned = entity.isPinned,
            createAt = Instant.ofEpochMilli(entity.createAt),
            updateAt = Instant.ofEpochMilli(entity.updateAt),
            messageNodes = emptyList(),
            folderId = entity.folderId.ifEmpty { null }?.let { Uuid.parse(it) },
        )
    }

    private suspend fun loadMessageNodes(conversationId: String): List<MessageNode> =
        database.withTransaction {
            loadMessageNodesLocked(conversationId, messageNodeDAO, favoriteDAO)
        }

    private suspend fun saveMessageNodes(conversationId: String, nodes: List<MessageNode>) {
        val entities = nodes.mapIndexed { index, node ->
            MessageNodeEntity(
                id = node.id.toString(),
                conversationId = conversationId,
                nodeIndex = index,
                messages = JsonInstant.encodeToString(node.messages).replaceLoneSurrogates(),
                selectIndex = node.selectIndex
            )
        }
        messageNodeDAO.insertAll(entities)
    }
}

private const val CONVERSATION_REPOSITORY_TAG = "ConversationRepository"

/** Runs every post-commit cleanup step, collecting failures while propagating cancellation. */
internal suspend fun runAllCleanupSteps(
    steps: List<suspend () -> Unit>,
): List<Throwable> {
    val failures = mutableListOf<Throwable>()
    for (step in steps) {
        try {
            step()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            failures += t
        }
    }
    return failures
}

/**
 * Encodes [Conversation.chatModelId] for the `chat_model_id` column. `null` (no override)
 * stores as the empty string, matching the `folder_id` convention.
 */
internal fun encodeChatModelId(chatModelId: Uuid?): String = chatModelId?.toString() ?: ""

/**
 * Decodes the `chat_model_id` column back to [Conversation.chatModelId]. A blank column means
 * "no override". A malformed stored value must not throw - a corrupt row would otherwise make
 * the conversation unopenable - so it decodes to `null` with a warning naming the bad value.
 */
internal fun decodeChatModelId(stored: String): Uuid? {
    if (stored.isEmpty()) return null
    return try {
        Uuid.parse(stored)
    } catch (e: IllegalArgumentException) {
        // android.util.Log is unmocked in JVM unit tests (throws instead of logging), so this
        // testable top-level function uses the Logging facade instead - see the identical note
        // in GeminiProvider.kt's resolveStreamFailureCause.
        Logging.log(CONVERSATION_REPOSITORY_TAG, "Malformed chat_model_id \"$stored\" in conversation row; treating as unset: ${e.message}")
        null
    }
}

/**
 * 轻量级的会话查询结果，不包含 nodes 和 suggestions 字段
 */
data class LightConversationEntity(
    val id: String,
    val assistantId: String,
    val title: String,
    val isPinned: Boolean,
    val createAt: Long,
    val updateAt: Long,
    val folderId: String = "",
)

data class ConversationPageResult(
    val items: List<Conversation>,
    val nextOffset: Int?,
)
