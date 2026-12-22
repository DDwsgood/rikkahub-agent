package me.rerere.rikkahub.web.dto

import kotlinx.serialization.Serializable
import me.rerere.rikkahub.data.bot.TaskArtifact
import me.rerere.rikkahub.data.bot.TaskSession

@Serializable
data class WebCapabilityPackDto(
    val wire: String,
    val name: String,
    val highRisk: Boolean,
    val enabled: Boolean,
    val tools: List<String>,
)

@Serializable
data class WebCapabilityPacksResponse(
    val packs: List<WebCapabilityPackDto>,
    val enabled: List<String>,
    val baselineTools: List<String>,
)

@Serializable
data class WebTaskSessionDto(
    val conversationId: String,
    val parentConversationId: String? = null,
    val agentRunId: String? = null,
    val sessionKind: String,
    val triggerSource: String,
    val title: String,
    val modelTier: String,
    val resolvedModelId: String? = null,
    val grantedPacks: List<String>,
    val presentationMode: String,
    val status: String,
    val summary: String? = null,
    val workspaceCwd: String? = null,
    val tripCount: Int,
    val maxTrips: Int,
    val tokensIn: Long,
    val tokensOut: Long,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val finishedAtMs: Long? = null,
    val pendingEscalationKind: String? = null,
    val pendingEscalationQuestion: String? = null,
)

@Serializable
data class WebTaskArtifactDto(
    val id: String,
    val taskConversationId: String,
    val type: String,
    val title: String,
    val description: String,
    val uriOrPath: String? = null,
    val mimeType: String? = null,
    val createdAtMs: Long,
    val content: String? = null,
)

@Serializable
data class WebCoreMemoryDto(
    val content: String,
    val estimatedTokens: Int,
    val maxTokens: Int,
    val updatedAtMs: Long,
)

fun TaskSession.toWebDto(): WebTaskSessionDto = WebTaskSessionDto(
    conversationId = conversationId.toString(),
    parentConversationId = parentConversationId?.toString(),
    agentRunId = agentRunId,
    sessionKind = sessionKind.wire,
    triggerSource = triggerSource.wire,
    title = title,
    modelTier = modelTier.wire,
    resolvedModelId = resolvedModelId?.toString(),
    grantedPacks = grantedPacks.map { it.wire }.sorted(),
    presentationMode = presentationMode.wire,
    status = status.wire,
    summary = summary,
    workspaceCwd = workspaceCwd,
    tripCount = tripCount,
    maxTrips = maxTrips,
    tokensIn = tokensIn,
    tokensOut = tokensOut,
    createdAtMs = createdAtMs,
    updatedAtMs = updatedAtMs,
    finishedAtMs = finishedAtMs,
    pendingEscalationKind = pendingEscalation?.kind,
    pendingEscalationQuestion = pendingEscalation?.question,
)

fun TaskArtifact.toWebDto(includeContent: Boolean = false): WebTaskArtifactDto = WebTaskArtifactDto(
    id = id,
    taskConversationId = taskConversationId.toString(),
    type = type.wire,
    title = title,
    description = description,
    uriOrPath = uriOrPath,
    mimeType = mimeType,
    createdAtMs = createdAtMs,
    content = if (includeContent) content else null,
)
