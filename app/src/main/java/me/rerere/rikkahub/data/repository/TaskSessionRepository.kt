package me.rerere.rikkahub.data.repository

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import me.rerere.rikkahub.data.bot.CapabilityPack
import me.rerere.rikkahub.data.bot.ModelTier
import me.rerere.rikkahub.data.bot.PendingTaskEscalation
import me.rerere.rikkahub.data.bot.SessionKind
import me.rerere.rikkahub.data.bot.TaskPresentationMode
import me.rerere.rikkahub.data.bot.TaskSession
import me.rerere.rikkahub.data.bot.TaskSessionStatus
import me.rerere.rikkahub.data.bot.TaskTriggerSource
import me.rerere.rikkahub.data.db.dao.TaskSessionDao
import me.rerere.rikkahub.data.db.entity.TaskSessionEntity
import me.rerere.rikkahub.utils.JsonInstant
import kotlin.uuid.Uuid

class TaskSessionRepository(
    private val dao: TaskSessionDao,
) {
    suspend fun upsert(session: TaskSession) {
        dao.upsert(session.toEntity())
    }

    suspend fun getById(conversationId: Uuid): TaskSession? =
        dao.getById(conversationId.toString())?.toModel()

    fun observeById(conversationId: Uuid): Flow<TaskSession?> =
        dao.observeById(conversationId.toString()).map { it?.toModel() }

    fun observeTasks(limit: Int = 200): Flow<List<TaskSession>> =
        dao.observeTasksFlow(limit).map { list -> list.map { it.toModel() } }

    suspend fun listTasks(limit: Int = 200): List<TaskSession> =
        dao.listTasks(limit).map { it.toModel() }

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

    suspend fun updateProgress(conversationId: Uuid, tripCount: Int, tokensIn: Long, tokensOut: Long) {
        dao.updateProgress(conversationId.toString(), tripCount, tokensIn, tokensOut, System.currentTimeMillis())
    }

    suspend fun markFinished(conversationId: Uuid, status: TaskSessionStatus, summary: String?) {
        val now = System.currentTimeMillis()
        dao.markFinished(conversationId.toString(), status.wire, summary, now, now)
    }

    suspend fun delete(conversationId: Uuid) {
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
