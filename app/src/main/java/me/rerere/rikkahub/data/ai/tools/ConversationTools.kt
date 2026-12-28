package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.MicroCompact
import me.rerere.rikkahub.data.db.fts.MessageSearchResult
import me.rerere.rikkahub.data.db.fts.MessageSearchSort
import me.rerere.rikkahub.data.db.fts.MessageSearchSource
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationCompaction
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.utils.JsonInstantPretty
import me.rerere.rikkahub.utils.toLocalDate
import kotlin.uuid.Uuid

/**
 * Renders one `conversation_search` hit. `node_id` is only meaningful for persisted messages;
 * task/artifact/memory hits reuse the field for other identifiers, so it stays hidden there.
 */
internal fun buildConversationSearchResultJson(result: MessageSearchResult): JsonObject = buildJsonObject {
    put("conversation_id", result.conversationId)
    put("title", result.title.ifBlank { "Untitled" })
    put("snippet", result.snippet)
    put("date", result.updateAt.toLocalDate())
    if (result.source == MessageSearchSource.MESSAGE) {
        put("node_id", result.nodeId)
    }
}

/**
 * Tools that let the assistant query past conversations and inspect authoritative pre-compaction
 * or pre-microcompact records directly from Room without breaking prompt caching.
 *
 * When [includeCrossConversationTools] is false (e.g. inside an isolated SCRATCHPAD session),
 * only [createConversationHistoryTool] scoped strictly to [currentConversationId] is returned so
 * temporary chats never leak or access other conversations.
 */
fun createConversationTools(
    conversationRepo: ConversationRepository,
    assistantId: Uuid,
    currentConversationId: Uuid? = null,
    excludedConversationIdsProvider: (suspend () -> Set<Uuid>)? = null,
    includeCrossConversationTools: Boolean = true,
    parentConversationId: Uuid? = null,
    allowedCrossConversationIds: Set<Uuid> = emptySet(),
    conversationLoader: (suspend (Uuid) -> Conversation?)? = null,
): List<Tool> = buildList {
    if (includeCrossConversationTools) {
        add(
            Tool(
                name = "recent_chats",
                description = """
                    List the user's recent conversations (titles + last-activity dates, pinned
                    first). Use conversation_search or conversation_history to look up actual message content.
                """.trimIndent(),
                needsApproval = { true },
                parameters = {
                    InputSchema.Obj(
                        properties = buildJsonObject {
                            put("limit", buildJsonObject {
                                put("type", "integer")
                                put(
                                    "description",
                                    "Maximum number of recent conversations to return (default: 10, max: 30)"
                                )
                            })
                        }
                    )
                },
                execute = {
                    val limit = (it.jsonObject["limit"]?.jsonPrimitive?.intOrNull ?: 10).coerceIn(1, 30)
                    val excluded = excludedConversationIdsProvider?.invoke().orEmpty()
                    val recent = conversationRepo.getRecentConversationSummaries(
                        assistantId = assistantId,
                        limit = limit,
                        excludeIds = excluded,
                    )
                    val payload = buildJsonArray {
                        recent.forEach { conversation ->
                            add(buildJsonObject {
                                put("id", conversation.id.toString())
                                put("title", conversation.title.ifBlank { "Untitled" })
                                put("last_chat", conversation.updateAt.toLocalDate())
                            })
                        }
                    }
                    listOf(UIMessagePart.Text(JsonInstantPretty.encodeToString(payload)))
                }
            )
        )
        add(
            Tool(
                name = "conversation_search",
                description = """
                    Full-text search across the user's past conversations. Use focused keywords;
                    run multiple searches if needed. Each result has the conversation title, a
                    snippet with matches in [brackets], and the date. Message results also carry
                    `node_id`; open one in full with
                    conversation_history(conversation_id=..., record_id=<node_id>).
                """.trimIndent(),
                needsApproval = { true },
                parameters = {
                    InputSchema.Obj(
                        properties = buildJsonObject {
                            put("query", buildJsonObject {
                                put("type", "string")
                                put("description", "Keywords to search for in past conversation messages")
                            })
                            put("limit", buildJsonObject {
                                put("type", "integer")
                                put(
                                    "description",
                                    "Maximum number of results to return (default: 15, max: 50)"
                                )
                            })
                        },
                        required = listOf("query")
                    )
                },
                execute = {
                    val query = it.jsonObject["query"]?.jsonPrimitive?.contentOrNull
                        ?: error("query is required")
                    val limit = (it.jsonObject["limit"]?.jsonPrimitive?.intOrNull ?: 15).coerceIn(1, 50)
                    val excludedStrings = excludedConversationIdsProvider?.invoke()
                        .orEmpty()
                        .mapTo(HashSet()) { id -> id.toString() }
                    val results = conversationRepo
                        .searchMessages(query, MessageSearchSort.RELEVANCE, assistantId)
                        .filterNot { res -> res.conversationId in excludedStrings }
                        .take(limit)
                    val payload = buildJsonArray {
                        results.forEach { result ->
                            add(buildConversationSearchResultJson(result))
                        }
                    }
                    listOf(UIMessagePart.Text(JsonInstantPretty.encodeToString(payload)))
                }
            )
        )
    }

    add(
        createConversationHistoryTool(
            conversationRepo = conversationRepo,
            currentConversationId = currentConversationId,
            excludedConversationIdsProvider = excludedConversationIdsProvider,
            allowOtherConversations = includeCrossConversationTools,
            parentConversationId = parentConversationId,
            allowedCrossConversationIds = allowedCrossConversationIds,
            conversationLoader = conversationLoader,
        )
    )
}

/**
 * Unified history inspection tool covering BOTH:
 * 1. Recalling the exact original unmodified tool output or message pruned by MicroCompact
 *    (`record_id = "mc:<nodeId>:<toolCallId>"` or `<nodeId>`).
 * 2. Inspecting original messages compressed prior to full context compaction
 *    (`mode = "compacted"`, `before_node_id`, optional `query`, `offset`, `limit`)
 *    or recent messages (`mode = "recent"`), including read-only parent conversation lookup
 *    via `conversation_id = "parent"` inside delegated Task Sessions.
 */
fun createConversationHistoryTool(
    conversationRepo: ConversationRepository,
    currentConversationId: Uuid? = null,
    excludedConversationIdsProvider: (suspend () -> Set<Uuid>)? = null,
    allowOtherConversations: Boolean = true,
    parentConversationId: Uuid? = null,
    allowedCrossConversationIds: Set<Uuid> = emptySet(),
    conversationLoader: (suspend (Uuid) -> Conversation?)? = null,
): Tool = createConversationHistoryToolWithLoader(
    loadConversation = conversationLoader ?: { id -> conversationRepo.getConversationById(id) },
    loadCompaction = { id -> conversationRepo.getCompaction(id) },
    currentConversationId = currentConversationId,
    excludedConversationIdsProvider = excludedConversationIdsProvider,
    allowOtherConversations = allowOtherConversations,
    parentConversationId = parentConversationId,
    allowedCrossConversationIds = allowedCrossConversationIds,
)

internal fun createConversationHistoryToolWithLoader(
    loadConversation: suspend (Uuid) -> Conversation?,
    loadCompaction: suspend (Uuid) -> ConversationCompaction?,
    currentConversationId: Uuid? = null,
    excludedConversationIdsProvider: (suspend () -> Set<Uuid>)? = null,
    allowOtherConversations: Boolean = true,
    parentConversationId: Uuid? = null,
    allowedCrossConversationIds: Set<Uuid> = emptySet(),
): Tool = Tool(
    name = "conversation_history",
    description = """
        Read original, unmodified conversation records directly from the database.
        Use this ONE unified tool for:
        1) MicroCompact recall: pass `record_id` (e.g. `mc:<nodeId>:<toolCallId>` shown in a `[MicroCompacted ...]` stub, a message node UUID, or any node id shown in a `<context_archive>` log) to retrieve the exact original tool output or message before pruning, with optional `offset_chars` and `max_chars`.
        2) Pre-compaction or recent history: pass `mode="compacted"` (with optional `before_node_id`, `query`, `offset`, `limit`) or `mode="recent"` to inspect conversation turns.
        3) Inside a delegated task session, pass `conversation_id="parent"` with `mode="recent"` (or `mode="compacted"`) to inspect the Main Bot's parent conversation context when earlier turns or details may be missing.
    """.trimIndent(),
    needsApproval = { true },
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("record_id", buildJsonObject {
                    put("type", "string")
                    put(
                        "description",
                        "MicroCompact recall ID (`mc:<nodeId>:<toolCallId>`), a MessageNode UUID, or any node id shown in a `<context_archive>` log, to retrieve the exact original record.",
                    )
                })
                put("mode", buildJsonObject {
                    put("type", "string")
                    put(
                        "enum",
                        JsonArray(listOf("record", "compacted", "recent").map { kotlinx.serialization.json.JsonPrimitive(it) }),
                    )
                    put(
                        "description",
                        "Lookup mode: `record` (default when `record_id` is provided), `compacted` (messages before compaction summary), or `recent`.",
                    )
                })
                put("conversation_id", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional conversation UUID or \"parent\" (for a task worker to read the Main Bot's parent conversation; defaults to current conversation).")
                })
                put("before_node_id", buildJsonObject {
                    put("type", "string")
                    put("description", "For `mode=compacted`, inclusive upper-bound MessageNode UUID (defaults to active compaction sourceEndNodeId).")
                })
                put("query", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional case-insensitive substring filter for `compacted`/`recent` modes.")
                })
                put("offset", buildJsonObject {
                    put("type", "integer")
                    put("description", "Message list offset (default 0) for `compacted`/`recent` modes.")
                })
                put("limit", buildJsonObject {
                    put("type", "integer")
                    put("description", "Maximum messages to return (default 10, max 30) for `compacted`/`recent` modes.")
                })
                put("offset_chars", buildJsonObject {
                    put("type", "integer")
                    put("description", "Character offset (default 0) when slicing a large micro-compacted tool output.")
                })
                put("max_chars", buildJsonObject {
                    put("type", "integer")
                    put("description", "Maximum characters to return per call (default 8000, max 24000).")
                })
            }
        )
    },
    execute = { args ->
        val obj = args.jsonObject
        val recordId = obj["record_id"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val mode = obj["mode"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
            ?: if (recordId != null) "record" else "compacted"
        val requestedConvIdStr = obj["conversation_id"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val targetConvId = if (requestedConvIdStr != null) {
            if (requestedConvIdStr.equals("parent", ignoreCase = true)) {
                parentConversationId
                    ?: return@Tool listOf(UIMessagePart.Text("""{"status":"error","error":"parent_conversation_unavailable"}"""))
            } else {
                runCatching { Uuid.parse(requestedConvIdStr) }.getOrNull()
                    ?: return@Tool listOf(UIMessagePart.Text("""{"status":"error","error":"invalid_conversation_id"}"""))
            }
        } else {
            currentConversationId
                ?: return@Tool listOf(UIMessagePart.Text("""{"status":"error","error":"conversation_id_required"}"""))
        }

        // Strict scratchpad isolation: a cross-conversation call can never read an excluded scratchpad,
        // and a restricted session can read only itself plus explicitly allowlisted parent conversations.
        val isAllowlistedCrossConv = targetConvId in allowedCrossConversationIds ||
            (parentConversationId != null && targetConvId == parentConversationId)
        if (!allowOtherConversations && !isAllowlistedCrossConv &&
            currentConversationId != null && targetConvId != currentConversationId
        ) {
            return@Tool listOf(UIMessagePart.Text("""{"status":"error","error":"access_denied_cross_conversation"}"""))
        }
        val excluded = excludedConversationIdsProvider?.invoke().orEmpty()
        if (targetConvId != currentConversationId && targetConvId in excluded) {
            return@Tool listOf(UIMessagePart.Text("""{"status":"error","error":"access_denied_scratchpad"}"""))
        }

        val conversation = loadConversation(targetConvId)
            ?: return@Tool listOf(UIMessagePart.Text("""{"status":"error","error":"conversation_not_found"}"""))

        val maxChars = (obj["max_chars"]?.jsonPrimitive?.intOrNull ?: 8_000).coerceIn(256, 24_000)
        val offsetChars = (obj["offset_chars"]?.jsonPrimitive?.intOrNull ?: 0).coerceAtLeast(0)

        if (mode == "record" || recordId != null) {
            if (recordId == null) {
                return@Tool listOf(UIMessagePart.Text("""{"status":"error","error":"record_id_required_for_record_mode"}"""))
            }
            val parsedMicro = MicroCompact.parseMicroCompactRecordId(recordId)
            if (parsedMicro != null) {
                val (nodeId, toolCallId) = parsedMicro
                val node = conversation.messageNodes.firstOrNull { it.id == nodeId }
                    ?: return@Tool listOf(UIMessagePart.Text("""{"status":"error","error":"node_not_found","record_id":"$recordId"}"""))
                val toolPart = node.messages
                    .flatMap { it.parts }
                    .filterIsInstance<UIMessagePart.Tool>()
                    .firstOrNull { it.toolCallId == toolCallId }
                    ?: return@Tool listOf(UIMessagePart.Text("""{"status":"error","error":"tool_call_not_found","record_id":"$recordId"}"""))
                val fullOutput = renderPartsToFullText(toolPart.output)
                val safeOffset = offsetChars.coerceAtMost(fullOutput.length)
                val end = (safeOffset + maxChars).coerceAtMost(fullOutput.length)
                val slice = fullOutput.substring(safeOffset, end)
                val payload = buildJsonObject {
                    put("status", "ok")
                    put("mode", "microcompact_record")
                    put("record_id", recordId)
                    put("node_id", node.id.toString())
                    put("tool_name", toolPart.toolName)
                    put("tool_call_id", toolPart.toolCallId)
                    put("input", toolPart.input)
                    put("total_chars", fullOutput.length)
                    put("offset_chars", safeOffset)
                    put("returned_chars", slice.length)
                    put("has_more", end < fullOutput.length)
                    put("output", slice)
                }
                return@Tool listOf(UIMessagePart.Text(JsonInstantPretty.encodeToString(payload)))
            }

            val nodeUuid = runCatching { Uuid.parse(recordId) }.getOrNull()
                ?: return@Tool listOf(UIMessagePart.Text("""{"status":"error","error":"invalid_record_id","record_id":"$recordId"}"""))
            val node = conversation.messageNodes.firstOrNull { it.id == nodeUuid }
                ?: return@Tool listOf(UIMessagePart.Text("""{"status":"error","error":"node_not_found","record_id":"$recordId"}"""))
            val msg = node.currentMessage
            val fullText = renderMessageNodeFullText(msg.parts)
            val safeOffset = offsetChars.coerceAtMost(fullText.length)
            val end = (safeOffset + maxChars).coerceAtMost(fullText.length)
            val slice = fullText.substring(safeOffset, end)
            val payload = buildJsonObject {
                put("status", "ok")
                put("mode", "node_record")
                put("record_id", recordId)
                put("role", msg.role.name.lowercase())
                put("total_chars", fullText.length)
                put("offset_chars", safeOffset)
                put("returned_chars", slice.length)
                put("has_more", end < fullText.length)
                put("content", slice)
            }
            return@Tool listOf(UIMessagePart.Text(JsonInstantPretty.encodeToString(payload)))
        }

        // List modes: "compacted" (original messages before full compaction) or "recent" (tail-sliced).
        val nodes = conversation.messageNodes
        val isRecentMode = mode != "compacted"
        val selectedNodes = if (!isRecentMode) {
            val beforeNodeId = obj["before_node_id"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { runCatching { Uuid.parse(it) }.getOrNull() }
                ?: loadCompaction(targetConvId)
                    ?.takeIf { it.hasActiveSummary }
                    ?.sourceEndNodeId
            if (beforeNodeId != null) {
                val endIdx = nodes.indexOfFirst { it.id == beforeNodeId }
                if (endIdx >= 0) nodes.subList(0, endIdx + 1) else emptyList()
            } else {
                emptyList()
            }
        } else {
            nodes
        }

        val query = obj["query"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val offset = (obj["offset"]?.jsonPrimitive?.intOrNull ?: 0).coerceAtLeast(0)
        val limit = (obj["limit"]?.jsonPrimitive?.intOrNull ?: 10).coerceIn(1, 30)

        // Lazy traversal avoids rendering the entire multi-thousand-node history when only a small
        // page is requested. For mode="recent", walk from the tail (newest) so offset=0, limit=1
        // returns the latest node, then present the returned page in chronological order.
        val sourceSequence = if (isRecentMode) {
            selectedNodes.asReversed().asSequence()
        } else {
            selectedNodes.asSequence()
        }
        val renderedPairs = mutableListOf<Pair<MessageNode, String>>()
        var skipped = 0
        var hasMore = false
        for (node in sourceSequence) {
            if (query != null) {
                val fullText = renderMessageNodeFullText(node.currentMessage.parts)
                if (!fullText.contains(query, ignoreCase = true)) continue
                if (skipped < offset) {
                    skipped++
                    continue
                }
                if (renderedPairs.size < limit) {
                    renderedPairs.add(node to fullText)
                } else {
                    hasMore = true
                    break
                }
            } else {
                if (skipped < offset) {
                    skipped++
                    continue
                }
                if (renderedPairs.size < limit) {
                    renderedPairs.add(node to renderMessageNodeFullText(node.currentMessage.parts))
                } else {
                    hasMore = true
                    break
                }
            }
        }
        if (isRecentMode) {
            renderedPairs.reverse()
        }
        var remainingChars = maxChars
        val itemsJson = buildJsonArray {
            for ((node, full) in renderedPairs) {
                if (remainingChars <= 0) break
                val msg = node.currentMessage
                val clipped = if (full.length > remainingChars) {
                    full.take(remainingChars) + "\n...[truncated; call conversation_history(record_id=\"${node.id}\") for full text]"
                } else {
                    full
                }
                remainingChars -= clipped.length
                add(buildJsonObject {
                    put("node_id", node.id.toString())
                    put("role", msg.role.name.lowercase())
                    put("created_at", msg.createdAt.toString())
                    put("content", clipped)
                })
            }
        }
        val payload = buildJsonObject {
            put("status", "ok")
            put("mode", mode)
            put("conversation_id", targetConvId.toString())
            put("order", "chronological")
            put("sliced_from", if (isRecentMode) "tail" else "head")
            put("offset", offset)
            put("returned_count", itemsJson.size)
            put("has_more", hasMore)
            put("messages", itemsJson)
        }
        listOf(UIMessagePart.Text(JsonInstantPretty.encodeToString(payload)))
    },
)

private fun renderPartsToFullText(parts: List<UIMessagePart>): String = buildString {
    parts.forEachIndexed { idx, part ->
        if (idx > 0) append('\n')
        when (part) {
            is UIMessagePart.Text -> append(part.text)
            is UIMessagePart.Reasoning -> append("[reasoning] ").append(part.reasoning)
            is UIMessagePart.Image -> append("[image: ").append(part.url).append(']')
            is UIMessagePart.Video -> append("[video: ").append(part.url).append(']')
            is UIMessagePart.Audio -> append("[audio: ").append(part.url).append(']')
            is UIMessagePart.Document -> append("[document: ").append(part.fileName).append(" (").append(part.url).append(")]")
            is UIMessagePart.Tool -> append("[tool ").append(part.toolName).append(" id=").append(part.toolCallId).append(']')
            else -> append(part.toString())
        }
    }
}

private fun renderMessageNodeFullText(parts: List<UIMessagePart>): String = buildString {
    parts.forEachIndexed { idx, part ->
        if (idx > 0) append('\n')
        when (part) {
            is UIMessagePart.Text -> append(part.text)
            is UIMessagePart.Reasoning -> append("<reasoning>").append(part.reasoning).append("</reasoning>")
            is UIMessagePart.Tool -> {
                append("[tool=").append(part.toolName)
                append(" call_id=").append(part.toolCallId)
                append(" input=").append(part.input).append("]\n")
                append(renderPartsToFullText(part.output))
            }
            is UIMessagePart.Image -> append("[image: ").append(part.url).append(']')
            is UIMessagePart.Video -> append("[video: ").append(part.url).append(']')
            is UIMessagePart.Audio -> append("[audio: ").append(part.url).append(']')
            is UIMessagePart.Document -> append("[document: ").append(part.fileName).append(']')
            else -> append(part.toString())
        }
    }
}
