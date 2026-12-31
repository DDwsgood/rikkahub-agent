package me.rerere.rikkahub.data.bot

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.SCRATCH_SHELL_DESCRIPTION
import me.rerere.rikkahub.data.ai.tools.createConversationHistoryToolWithLoader
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.uuid.Uuid

class TaskShellContextAndArtifactEnhancementsTest {
    @Test
    fun `each dispatched turn survives huge replies, oversized triggers and attachment only followups`() {
        val file = UIMessagePart.Document("content://private", "notes.md")
        val history = listOf(
            UIMessage.user("excluded"),
            UIMessage.user("offline only"),
            UIMessage.assistant("").copy(parts = listOf(
                UIMessagePart.Tool("1", "ask_user", "{}", listOf(UIMessagePart.Text("choice B"))),
                UIMessagePart.Text("y".repeat(20_000)),
            )),
            UIMessage.user("[Task Completed]\ntask_id: noise"),
            UIMessage.assistant("irrelevant"),
            UIMessage.user("preserve formatting"),
            UIMessage.assistant("x".repeat(20_000)),
        )
        for (trigger in listOf(UIMessage.user("z".repeat(20_000)), UIMessage.user("").copy(parts = listOf(file)))) {
            val req = TaskSessionEngine.extractParentVerbatimContext(history + trigger, turns = 3)!!
            val prompt = BotPrompts.buildTaskWorkerDynamicContext(grantedPacks = emptySet(), userContextVerbatim = req.text)
            assertEquals(3, req.includedTurns)
            assertTrue(prompt.contains("offline only"))
            assertTrue(prompt.contains("choice B"))
            assertTrue(prompt.contains("preserve formatting"))
            assertTrue(prompt.contains("truncated"))
            assertFalse(prompt.contains("excluded") || prompt.contains("noise") || prompt.contains("irrelevant"))
            if (file in trigger.parts) assertEquals(listOf(file), req.attachments)
            else assertTrue(prompt.contains("z".repeat(20_000)))
        }
    }

    @Test
    fun `parent defaults to clean recent dialogue and resumes anchored history after append`() = runBlocking {
        val parent = Uuid.random()
        val answer = "a".repeat(10_000) + "late-match"
        val event = "[Task Completed]\ntask_id: sample"
        var conv = Conversation.ofId(parent, Uuid.random()).copy(messageNodes = listOf(
            MessageNode.of(UIMessage.user("oldest")),
            MessageNode.of(UIMessage.user(event).copy(turnOrigin = "APP")),
            MessageNode.of(UIMessage.assistant("").copy(parts = listOf(
                UIMessagePart.Reasoning("private"),
                UIMessagePart.Tool("1", "shell", "private", listOf(UIMessagePart.Text("t".repeat(8_000)))),
                UIMessagePart.Tool("2", "ask_user", "{}", listOf(UIMessagePart.Text("choice C"))),
            ))),
            MessageNode.of(UIMessage.user("keep offline")),
            MessageNode.of(UIMessage.assistant("").copy(parts = listOf(
                UIMessagePart.Reasoning("private"), UIMessagePart.Text(answer),
            ))),
            MessageNode.of(UIMessage.user("hidden").copy(turnOrigin = "TASK")),
            MessageNode.of(UIMessage.user("[Task Completed]\ntask_id: hidden")),
        ))
        val tool = createConversationHistoryToolWithLoader(
            loadConversation = { conv }, loadCompaction = { null }, currentConversationId = Uuid.random(),
            excludedConversationIdsProvider = { emptySet() }, allowOtherConversations = false,
            parentConversationId = parent, allowedCrossConversationIds = setOf(parent),
        )
        suspend fun read(input: kotlinx.serialization.json.JsonObject) = Json.parseToJsonElement(
            (tool.execute(input).single() as UIMessagePart.Text).text,
        ).jsonObject
        val first = read(buildJsonObject { put("conversation_id", "parent") })
        val msgs = first.getValue("messages").jsonArray
        assertEquals(2, msgs.size)
        assertTrue(msgs.first().toString().contains("keep offline"))
        assertFalse(msgs.toString().contains("hidden") || msgs.toString().contains("private"))
        val last = msgs.last().jsonObject
        val continuation = read(last.getValue("continuation").jsonObject)
        assertEquals(answer, last.getValue("content").jsonPrimitive.content + continuation.getValue("content").jsonPrimitive.content)
        val search = read(buildJsonObject {
            put("conversation_id", parent.toString())
            put("query", "late-match")
            put("max_chars", 256)
        })
        assertTrue(search.getValue("messages").toString().contains("late-match"))
        conv = conv.copy(messageNodes = conv.messageNodes + MessageNode.of(UIMessage.user("newest")))
        val older = read(buildJsonObject {
            put("conversation_id", "parent")
            put("cursor", first.getValue("next_cursor"))
        }).getValue("messages").jsonArray
        assertEquals(3, older.size)
        assertTrue(older.toString().contains("choice C") && older.toString().contains("sample"))
        assertFalse(older.toString().contains("private") || older.toString().contains("tttt") || older.toString().contains("newest"))
    }

    @Test
    fun `scratch shell description contract advertises full workspace toolchain and shared tmp and unmounted data volumes`() {
        assertTrue(SCRATCH_SHELL_DESCRIPTION.contains("full toolchain"))
        assertTrue(SCRATCH_SHELL_DESCRIPTION.contains("/workspace"))
        assertTrue(SCRATCH_SHELL_DESCRIPTION.contains("/sdcard"))
        assertTrue(SCRATCH_SHELL_DESCRIPTION.contains("shared /tmp"))
        assertTrue(SCRATCH_SHELL_DESCRIPTION.contains("not mounted"))
        assertTrue(SCRATCH_SHELL_DESCRIPTION.contains("persistent configuration"))
        assertFalse(SCRATCH_SHELL_DESCRIPTION.contains("task-private"))
        listOf("bash", "python3", "pip3", "node", "npm", "git", "rg", "fd", "jq", "curl", "ssh", "zip", "uv").forEach { tool ->
            assertTrue("scratch description must mention $tool", SCRATCH_SHELL_DESCRIPTION.contains(tool))
        }
        assertFalse(SCRATCH_SHELL_DESCRIPTION.contains("fresh Alpine", ignoreCase = true))
        assertFalse(SCRATCH_SHELL_DESCRIPTION.contains("minimal Alpine", ignoreCase = true))
        assertFalse(SCRATCH_SHELL_DESCRIPTION.contains("isolated temporary environment", ignoreCase = true))
    }

    @Test
    fun `stageAndSanitizeArtifactsStrict allows tmp artifacts via shared rootfs without workspace pack while blocking workspace paths`() = runBlocking {
        val taskId = Uuid.random()
        val filesDir = Files.createTempDirectory("scratch_art_files").toFile()
        try {
            val tmpEvidence = TaskArtifact(
                id = "art_tmp_ev",
                taskConversationId = taskId,
                type = ArtifactType.TEXT,
                title = "Parsed CSV Summary",
                description = "Extracted key figures",
                uriOrPath = "/tmp/summary.md",
                mimeType = "text/markdown",
                exposeToParent = true,
            )
            val wsForbidden = TaskArtifact(
                id = "art_ws_forbidden",
                taskConversationId = taskId,
                type = ArtifactType.FILE,
                title = "Secret Workspace File",
                description = "",
                uriOrPath = "/workspace/secret.txt",
                exposeToParent = true,
            )

            val result = stageAndSanitizeArtifactsStrict(
                artifacts = listOf(tmpEvidence, wsForbidden),
                taskConversationId = taskId,
                taskWorkspaceId = Uuid.random(),
                hasWorkspaceAccess = false,
                appFilesDirOverride = filesDir,
                rootfsExporter = { _, rootfsPath, out ->
                    assertEquals("/tmp/summary.md", rootfsPath)
                    out.write("## Verified Metrics\n- revenue: 120".toByteArray(Charsets.UTF_8))
                },
            )

            assertEquals(1, result.staged.size)
            val staged = result.staged.single()
            assertTrue(staged.exposeToParent)
            assertTrue(staged.content.orEmpty().contains("Verified Metrics"))
            assertTrue(File(staged.uriOrPath!!).exists())

            assertEquals(1, result.rejectedReasons.size)
            assertTrue(result.rejectedReasons.single().contains("workspace_pack_not_authorized"))
        } finally {
            filesDir.deleteRecursively()
        }
    }

    @Test
    fun `extractParentVerbatimContext distinguishes cold single turn from continuous multi-turn session by time interval`() {
        val tz = TimeZone.UTC
        val oldTurn = LocalDateTime(2026, 12, 27, 8, 0, 0)
        val oldReply = LocalDateTime(2026, 12, 27, 8, 1, 0)
        val freshTurn = LocalDateTime(2026, 12, 27, 10, 0, 0)
        val coldMessages = listOf(
            UIMessage.user("Earlier unrelated topic").copy(createdAt = oldTurn),
            UIMessage.assistant("Earlier answer").copy(createdAt = oldReply, finishedAt = oldReply),
            UIMessage.user("Brand new request").copy(createdAt = freshTurn),
        )

        val cold = TaskSessionEngine.extractParentVerbatimContext(
            messages = coldMessages,
            turns = 1,
            timeZone = tz,
        )!!
        assertEquals("Brand new request", cold.text)
        assertEquals(1, cold.continuousSessionTurns)
        assertFalse(cold.hasOmittedContinuousHistory)
        assertNull(TaskSessionEngine.buildContinuousSessionNotice(cold))

        val followUp1 = LocalDateTime(2026, 12, 27, 10, 3, 0)
        val followUp2 = LocalDateTime(2026, 12, 27, 10, 6, 0)
        val followUp3 = LocalDateTime(2026, 12, 27, 10, 9, 0)
        val warmMessages = listOf(
            UIMessage.user("Turn 1 question").copy(createdAt = freshTurn),
            UIMessage.assistant("Turn 1 answer").copy(createdAt = followUp1, finishedAt = followUp1),
            UIMessage.user("Turn 2 refinement").copy(createdAt = followUp2),
            UIMessage.assistant("Turn 2 answer").copy(createdAt = followUp2, finishedAt = followUp2),
            UIMessage.user("Turn 3 execute it").copy(createdAt = followUp3),
        )
        val warmDefault = TaskSessionEngine.extractParentVerbatimContext(
            messages = warmMessages,
            turns = 1,
            timeZone = tz,
        )!!
        assertEquals("Turn 3 execute it", warmDefault.text)
        assertEquals(1, warmDefault.includedTurns)
        assertEquals(3, warmDefault.continuousSessionTurns)
        assertTrue(warmDefault.hasOmittedContinuousHistory)
        val notice = TaskSessionEngine.buildContinuousSessionNotice(warmDefault)!!
        assertTrue(notice.contains("3 consecutive turns"))
        assertTrue(notice.contains("only the latest 1 turn(s)"))

        val warmThreeTurns = TaskSessionEngine.extractParentVerbatimContext(
            messages = warmMessages,
            turns = 3,
            timeZone = tz,
        )!!
        assertEquals(3, warmThreeTurns.includedTurns)
        assertFalse(warmThreeTurns.hasOmittedContinuousHistory)
        assertTrue(warmThreeTurns.text.contains("Turn 1 question"))
        assertTrue(warmThreeTurns.text.contains("Turn 2 refinement"))
        assertTrue(warmThreeTurns.text.contains("Turn 3 execute it"))
    }

    @Test
    fun `conversation_history allows task worker to read parent conversation via parent alias while blocking others`() = runBlocking {
        val parentId = Uuid.random()
        val workerId = Uuid.random()
        val otherId = Uuid.random()
        val scratchpadId = Uuid.random()

        val parentConv = Conversation.ofId(parentId, Uuid.random()).copy(
            messageNodes = listOf(
                MessageNode.of(UIMessage.user("Original requirement from main chat")),
                MessageNode.of(UIMessage.assistant("Got it, dispatching now")),
            ),
        )
        val otherConv = Conversation.ofId(otherId, Uuid.random()).copy(
            messageNodes = listOf(MessageNode.of(UIMessage.user("Private other chat"))),
        )
        val convs = mapOf(parentId to parentConv, otherId to otherConv)

        val tool = createConversationHistoryToolWithLoader(
            loadConversation = { id -> convs[id] },
            loadCompaction = { null },
            currentConversationId = workerId,
            excludedConversationIdsProvider = { setOf(scratchpadId) },
            allowOtherConversations = false,
            parentConversationId = parentId,
            allowedCrossConversationIds = setOf(parentId),
        )

        val parentRes = Json.parseToJsonElement(
            (tool.execute(buildJsonObject {
                put("conversation_id", "parent")
                put("mode", "recent")
                put("limit", 5)
            }).single() as UIMessagePart.Text).text,
        ).jsonObject
        assertEquals("ok", parentRes["status"]?.jsonPrimitive?.content)
        assertEquals(parentId.toString(), parentRes["conversation_id"]?.jsonPrimitive?.content)
        val msgs = parentRes["messages"]!!.jsonArray
        assertEquals(2, msgs.size)
        assertTrue(msgs[0].jsonObject["content"]!!.jsonPrimitive.content.contains("Original requirement"))
        assertFalse(msgs[0].jsonObject["created_at"]!!.jsonPrimitive.content.isBlank())

        val deniedRes = Json.parseToJsonElement(
            (tool.execute(buildJsonObject {
                put("conversation_id", otherId.toString())
                put("mode", "recent")
            }).single() as UIMessagePart.Text).text,
        ).jsonObject
        assertEquals("access_denied_cross_conversation", deniedRes["error"]?.jsonPrimitive?.content)

        val scratchRes = Json.parseToJsonElement(
            (tool.execute(buildJsonObject {
                put("conversation_id", scratchpadId.toString())
                put("mode", "recent")
            }).single() as UIMessagePart.Text).text,
        ).jsonObject
        assertEquals("access_denied_cross_conversation", scratchRes["error"]?.jsonPrimitive?.content)
    }
}
