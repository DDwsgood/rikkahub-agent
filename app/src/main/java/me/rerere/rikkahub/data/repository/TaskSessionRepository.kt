package me.rerere.rikkahub.data.repository

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import me.rerere.rikkahub.data.agentrun.AgentRunDao
import me.rerere.rikkahub.data.agentrun.AgentRunRepository
import me.rerere.rikkahub.data.bot.CapabilityPack
import me.rerere.rikkahub.data.bot.ModelTier
import me.rerere.rikkahub.data.bot.PendingTaskEscalation
import me.rerere.rikkahub.data.bot.SessionKind
import me.rerere.rikkahub.data.bot.TaskPresentationMode
import me.rerere.rikkahub.data.bot.TaskSession
import me.rerere.rikkahub.data.bot.TaskSessionStatus
import me.rerere.rikkahub.data.bot.TaskTriggerSource
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.db.dao.ConversationDAO
import me.rerere.rikkahub.data.db.dao.TaskSessionDao
import me.rerere.rikkahub.data.db.dao.TaskWebDao
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.db.entity.TaskSessionEntity
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.db.fts.SearchIndexMaintenance
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.replaceLoneSurrogates
import kotlin.uuid.Uuid

class TaskSessionRepository(
    private val dao: TaskSessionDao,
    private val messageFtsManager: MessageFtsManager? = null,
    private val agentRunDao: AgentRunDao? = null,
    private val conversationDao: ConversationDAO? = null,
    private val agentRunRepository: AgentRunRepository? = null,
    private val searchIndexMaintenance: SearchIndexMaintenance? = null,
    private val webTaskDao: TaskWebDao? = null,
) {
    private suspend fun indexTaskSessionSearch(conversationId: String) {
        val fts = messageFtsManager ?: return
        val maintenance = searchIndexMaintenance
        if (maintenance != null) {
            maintenance.withIndexRecovery(Unit) { fts.indexTaskSession(conversationId) }
        } else {
            fts.indexTaskSession(conversationId)
        }
    }

    private suspend fun deleteTaskSearchRowsSearch(conversationId: String) {
        val fts = messageFtsManager ?: return
        val maintenance = searchIndexMaintenance
        if (maintenance != null) {
            maintenance.withIndexRecovery(Unit) { fts.deleteTaskSearchRows(conversationId) }
        } else {
            fts.deleteTaskSearchRows(conversationId)
        }
    }

    suspend fun upsert(session: TaskSession) {
        val id = session.conversationId.toString()
        // task_sessions.conversation_id has an ON DELETE CASCADE FK in v34. Workflow fires
        // (and any other caller) may create a task ledger row before/without a conversation
        // row; materialize a minimal ConversationEntity so the FK holds and the task is
        // openable from the Task feed instead of silently failing the insert.
        val conversations = conversationDao
        if (conversations != null && !conversations.existsById(id)) {
            conversations.insert(
                ConversationEntity(
                    id = id,
                    assistantId = DEFAULT_ASSISTANT_ID.toString(),
                    title = session.title.replaceLoneSurrogates(),
                    nodes = "[]",
                    createAt = session.createdAtMs,
                    updateAt = session.updatedAtMs,
                    chatSuggestions = "[]",
                    isPinned = false,
                )
            )
        }
        dao.upsert(session.toEntity())
        indexTaskSessionSearch(id)
    }

    suspend fun getById(conversationId: Uuid): TaskSession? =
        dao.getById(conversationId.toString())?.toModel()

    fun observeById(conversationId: Uuid): Flow<TaskSession?> =
        dao.observeById(conversationId.toString()).map { it?.toModel() }

    fun observeTasks(limit: Int = 200): Flow<List<TaskSession>> =
        dao.observeTasksFlow(limit).map { list -> list.map { it.toModel() } }

    suspend fun listTasks(limit: Int = 200): List<TaskSession> =
        dao.listTasks(limit).map { it.toModel() }

    /**
     * Web-scoped task feed: only `SessionKind.TASK` rows whose parent conversation belongs to
     * [assistantId] and passes the strict visible-session whitelist, filtered and paginated in
     * SQL so hidden tasks never crowd out visible ones.
     */
    suspend fun listVisibleTasks(
        assistantId: Uuid,
        limit: Int = 200,
        offset: Int = 0,
    ): List<TaskSession> =
        webTaskDao?.listVisibleTasksForAssistant(assistantId.toString(), limit, offset)
            ?.map { it.toModel() }
            .orEmpty()

    suspend fun getVisibleTask(conversationId: Uuid, assistantId: Uuid): TaskSession? =
        webTaskDao?.getVisibleTaskForAssistant(conversationId.toString(), assistantId.toString())
            ?.toModel()

    suspend fun listTasksSince(sinceMs: Long): List<TaskSession> =
        dao.listTasksSince(sinceMs).map { it.toModel() }

    fun observeActiveTasks(): Flow<List<TaskSession>> =
        dao.observeActiveTasksFlow().map { list -> list.map { it.toModel() } }

    fun observeAwaitingTasks(): Flow<List<TaskSession>> =
        dao.observeAwaitingTasksFlow().map { list -> list.map { it.toModel() } }

    fun observeScratchpads(limit: Int = 50): Flow<List<TaskSession>> =
        dao.observeScratchpadsFlow(limit).map { list -> list.map { it.toModel() } }

    suspend fun listScratchpadIds(): List<Uuid> =
        dao.listScratchpadIds().mapNotNull { raw -> runCatching { Uuid.parse(raw) }.getOrNull() }

    suspend fun markStaleActiveTasksInterrupted(
        reason: String,
        createdBeforeMs: Long = System.currentTimeMillis(),
    ): Int {
        val now = System.currentTimeMillis()
        return dao.markStaleActiveTasksInterrupted(reason, now, createdBeforeMs)
    }

    suspend fun updateTitle(conversationId: Uuid, title: String) {
        dao.updateTitle(conversationId.toString(), title, System.currentTimeMillis())
        indexTaskSessionSearch(conversationId.toString())
    }

    suspend fun updateStatus(conversationId: Uuid, status: TaskSessionStatus, finishedAtMs: Long? = null) {
        dao.updateStatus(conversationId.toString(), status.wire, System.currentTimeMillis(), finishedAtMs)
    }

    suspend fun setPendingEscalation(
        conversationId: Uuid,
        status: TaskSessionStatus,
        escalation: PendingTaskEscalation?,
    ) {
        val encoded = escalation?.let { JsonInstant.encodeToString(PendingTaskEscalation.serializer(), it) }
        dao.updatePendingRequest(conversationId.toString(), status.wire, encoded, System.currentTimeMillis())
    }

    suspend fun updateGrantedPacks(conversationId: Uuid, packs: Set<CapabilityPack>) {
        val encoded = JsonInstant.encodeToString(ListSerializer(String.serializer()), packs.map { it.wire }.sorted())
        dao.updateGrantedPacks(conversationId.toString(), encoded, System.currentTimeMillis())
    }

    suspend fun updatePackGrants(
        conversationId: Uuid,
        grantedPacks: Set<CapabilityPack>,
        oneTimePacks: Set<CapabilityPack>,
    ) {
        val granted = JsonInstant.encodeToString(
            ListSerializer(String.serializer()),
            grantedPacks.map { it.wire }.sorted(),
        )
        val oneTime = JsonInstant.encodeToString(
            ListSerializer(String.serializer()),
            oneTimePacks.map { it.wire }.sorted(),
        )
        dao.updatePackGrants(conversationId.toString(), granted, oneTime, System.currentTimeMillis())
    }

    suspend fun listAwaitingTasks(): List<TaskSession> =
        dao.listAwaitingTasks().map { it.toModel() }

    suspend fun updateProgress(conversationId: Uuid, tripCount: Int, tokensIn: Long, tokensOut: Long) {
        val id = conversationId.toString()
        val now = System.currentTimeMillis()
        dao.updateProgress(id, tripCount, tokensIn, tokensOut, now)
        // Mirror task progress into the linked agent_runs ledger heartbeat so boot recovery
        // uses a single liveness source across both ledgers. Prefer the serialised repository so
        // this cannot race setStatus/markTerminal read-modify-write updates.
        val runRepo = agentRunRepository
        if (runRepo != null) {
            runCatching {
                dao.getById(id)?.agentRunId?.let { runId -> runRepo.heartbeat(runId) }
            }
        } else {
            val runDao = agentRunDao
            if (runDao != null) {
                runCatching {
                    dao.getById(id)?.agentRunId?.let { runId -> runDao.touchHeartbeat(runId, now) }
                }
            }
        }
    }

    suspend fun markFinished(conversationId: Uuid, status: TaskSessionStatus, summary: String?) {
        val now = System.currentTimeMillis()
        dao.markFinished(conversationId.toString(), status.wire, summary, now, now)
        indexTaskSessionSearch(conversationId.toString())
    }

    suspend fun delete(conversationId: Uuid) {
        deleteRowsOnly(conversationId)
        deleteTaskSearchRowsSearch(conversationId.toString())
    }

    /** Transaction-safe row deletion used when a surrounding Room transaction owns FTS cleanup. */
    suspend fun deleteRowsOnly(conversationId: Uuid) {
        dao.deleteById(conversationId.toString())
    }

    private fun TaskSession.toEntity(): TaskSessionEntity = TaskSessionEntity(
        conversationId = conversationId.toString(),
        parentConversationId = parentConversationId?.toString(),
        agentRunId = agentRunId,
        sessionKind = sessionKind.wire,
        triggerSource = triggerSource.wire,
        title = title,
        modelTier = modelTier.wire,
        resolvedModelId = resolvedModelId?.toString(),
        grantedPacksJson = JsonInstant.encodeToString(
            ListSerializer(String.serializer()),
            grantedPacks.map { it.wire }.sorted(),
        ),
        oneTimePacksJson = JsonInstant.encodeToString(
            ListSerializer(String.serializer()),
            oneTimeExceptionPacks.map { it.wire }.sorted(),
        ),
        presentationMode = presentationMode.wire,
        status = status.wire,
        pendingRequestJson = pendingEscalation?.let {
            JsonInstant.encodeToString(PendingTaskEscalation.serializer(), it)
        },
        summary = summary,
        workspaceCwd = workspaceCwd,
        tripCount = tripCount,
        maxTrips = maxTrips,
        tokensIn = tokensIn,
        tokensOut = tokensOut,
        createdAtMs = createdAtMs,
        updatedAtMs = updatedAtMs,
        finishedAtMs = finishedAtMs,
    )

    private fun TaskSessionEntity.toModel(): TaskSession {
        val packs = runCatching {
            JsonInstant.decodeFromString(ListSerializer(String.serializer()), grantedPacksJson)
                .mapNotNull(CapabilityPack::fromWire)
                .toSet()
        }.getOrDefault(emptySet())
        val oneTimePacks = runCatching {
            JsonInstant.decodeFromString(ListSerializer(String.serializer()), oneTimePacksJson)
                .mapNotNull(CapabilityPack::fromWire)
                .toSet()
        }.getOrDefault(emptySet())
        val pending = pendingRequestJson?.takeIf { it.isNotBlank() }?.let { raw ->
            runCatching { JsonInstant.decodeFromString(PendingTaskEscalation.serializer(), raw) }.getOrNull()
        }
        return TaskSession(
            conversationId = Uuid.parse(conversationId),
            parentConversationId = parentConversationId?.let { runCatching { Uuid.parse(it) }.getOrNull() },
            agentRunId = agentRunId,
            sessionKind = SessionKind.fromWire(sessionKind),
            triggerSource = TaskTriggerSource.fromWire(triggerSource),
            title = title,
            modelTier = ModelTier.fromWire(modelTier),
            resolvedModelId = resolvedModelId?.let { runCatching { Uuid.parse(it) }.getOrNull() },
            grantedPacks = packs,
            oneTimeExceptionPacks = oneTimePacks,
            presentationMode = TaskPresentationMode.fromWire(presentationMode),
            status = TaskSessionStatus.fromWire(status),
            pendingEscalation = pending,
            summary = summary,
            workspaceCwd = workspaceCwd,
            tripCount = tripCount,
            maxTrips = maxTrips,
            tokensIn = tokensIn,
            tokensOut = tokensOut,
            createdAtMs = createdAtMs,
            updatedAtMs = updatedAtMs,
            finishedAtMs = finishedAtMs,
        )
    }
}
