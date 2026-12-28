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
import me.rerere.rikkahub.data.ai.tools.SCRATCH_SHELL
import me.rerere.rikkahub.data.ai.tools.SCRATCH_SHELL_DESCRIPTION
import me.rerere.rikkahub.data.ai.tools.ScratchDirLayout
import me.rerere.rikkahub.data.ai.tools.buildRestrictedScratchBindMounts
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
    fun `buildRestrictedScratchBindMounts overlays private writable dirs and denies workspace and user storage`() {
        val tmpRoot = Files.createTempDirectory("scratch_mount_test").toFile()
        try {
            val layout = ScratchDirLayout.under(File(tmpRoot, "task")).apply { ensurePrepared() }
            val linuxDir = File(tmpRoot, "linux").apply {
                mkdirs()
                listOf("sdcard", "skills", "home", "var", "shared", "upload", "tool_outputs").forEach {
                    File(this, it).mkdirs()
                }
                File(this, "root/.local/bin").mkdirs()
            }

            val mounts = buildRestrictedScratchBindMounts(layout, linuxDir)
            val byTarget = mounts.associateBy { it.target }

            // Workspace and user-storage stubs are shadowed with inaccessible denyDir.
            assertEquals(layout.denyDir, byTarget["/workspace"]?.source)
            for (target in listOf("/sdcard", "/shared", "/upload", "/tool_outputs", "/skills")) {
                assertEquals("$target must be deny-mounted", layout.denyDir, byTarget[target]?.source)
            }

            // Task-private writable overlays isolate workspace /root, /home, /var, /run, /dev/shm
            // and guest /tmp; tools writing logs/caches/lib state get writable dirs.
            assertEquals(layout.homeDir, byTarget["/root"]?.source)
            assertEquals(layout.usersHomeDir, byTarget["/home"]?.source)
            assertEquals(layout.varDir, byTarget["/var"]?.source)
            assertEquals(layout.runDir, byTarget["/run"]?.source)
            assertEquals(layout.shmDir, byTarget["/dev/shm"]?.source)
            assertEquals(layout.guestTempDir, byTarget["/tmp"]?.source)
            for (dir in listOf(
                layout.varTmpDir,
                layout.varLogDir,
                layout.varCacheDir,
                layout.varLibDir,
                File(layout.varDir, "run"),
            )) {
                assertTrue("expected writable /var subdir $dir", dir.isDirectory && Files.isWritable(dir.toPath()))
            }
            assertTrue(File(layout.runDir, "lock").isDirectory)

            // No workspace rootfs / host data directory ever becomes a bind source.
            assertTrue(mounts.all { it.source.toPath().startsWith(layout.baseDir.toPath()) })
            assertTrue(mounts.none { it.source.toPath().startsWith(linuxDir.toPath()) })
            val sentinel = File(linuxDir, "keep").apply { writeText("unchanged") }
            Files.createSymbolicLink(File(layout.guestTempDir, "external").toPath(), linuxDir.toPath())
            layout.cleanup()
            assertFalse(layout.baseDir.exists())
            assertEquals("unchanged", sentinel.readText())
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun `scratch shell description contract advertises full workspace toolchain and data isolation`() {
        assertEquals("workspace_scratch_shell", SCRATCH_SHELL)
        assertTrue(SCRATCH_SHELL_DESCRIPTION.contains("full toolchain"))
        assertTrue(SCRATCH_SHELL_DESCRIPTION.contains("/workspace"))
        assertTrue(SCRATCH_SHELL_DESCRIPTION.contains("/sdcard"))
        listOf("bash", "python3", "node", "git", "rg", "fd", "jq", "curl", "ssh", "zip", "uv").forEach { tool ->
            assertTrue("scratch description must mention $tool", SCRATCH_SHELL_DESCRIPTION.contains(tool))
        }
        assertFalse(SCRATCH_SHELL_DESCRIPTION.contains("fresh Alpine", ignoreCase = true))
        assertFalse(SCRATCH_SHELL_DESCRIPTION.contains("minimal Alpine", ignoreCase = true))
    }

    @Test
    fun `stageAndSanitizeArtifactsStrict allows tmp artifacts via scratchTmpExporter without workspace pack while blocking workspace paths`() = runBlocking {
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
                taskWorkspaceId = null,
                hasWorkspaceAccess = false,
                appFilesDirOverride = filesDir,
                scratchTmpExporter = { rootfsPath, out ->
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
    fun `stageAndSanitizeArtifactsStrict prefers active scratch tmp after workspace grant and falls back to workspace tmp`() = runBlocking {
        val taskId = Uuid.random()
        val wsId = Uuid.random()
        val filesDir = Files.createTempDirectory("scratch_dynamic_files").toFile()
        fun artifact(id: String, path: String) = TaskArtifact(
            id = id,
            taskConversationId = taskId,
            type = ArtifactType.TEXT,
            title = "Artifact $id",
            description = "",
            uriOrPath = path,
            mimeType = "text/markdown",
            exposeToParent = true,
        )
        try {
            val scratchArtifact = artifact("art_scratch", "/tmp/scratch-note.md")
            val workspaceArtifact = artifact("art_ws", "/workspace/project.md")
            var scratchCalls = 0
            var rootfsCalls = 0
            val result = stageAndSanitizeArtifactsStrict(
                artifacts = listOf(scratchArtifact, workspaceArtifact),
                taskConversationId = taskId,
                taskWorkspaceId = wsId,
                hasWorkspaceAccess = true,
                appFilesDirOverride = filesDir,
                scratchTmpExporter = { rootfsPath, out ->
                    assertEquals("/tmp/scratch-note.md", rootfsPath)
                    scratchCalls++
                    out.write("FROM_SCRATCH".toByteArray(Charsets.UTF_8))
                },
                scratchTmpActive = true,
                rootfsExporter = { _, rootfsPath, out ->
                    rootfsCalls++
                    if (rootfsPath == "/workspace/project.md") {
                        out.write("FROM_WORKSPACE".toByteArray(Charsets.UTF_8))
                    } else {
                        error("unexpected workspace path $rootfsPath")
                    }
                },
            )
            assertEquals(2, result.staged.size)
            assertTrue(result.rejectedReasons.isEmpty())
            assertEquals("FROM_SCRATCH", result.staged.first { it.id == scratchArtifact.id }.content)
            assertEquals("FROM_WORKSPACE", result.staged.first { it.id == workspaceArtifact.id }.content)
            assertEquals(1, scratchCalls)
            assertEquals(1, rootfsCalls)

            // If the active scratch shell no longer has the file, fall back safely to the
            // bound workspace rootfs /tmp rather than pretending success.
            val fallbackArtifact = artifact("art_fallback", "/tmp/from-workspace.md")
            val fallback = stageAndSanitizeArtifactsStrict(
                artifacts = listOf(fallbackArtifact),
                taskConversationId = taskId,
                taskWorkspaceId = wsId,
                hasWorkspaceAccess = true,
                appFilesDirOverride = filesDir,
                scratchTmpExporter = { _, _ -> error("not present in scratch tmp") },
                scratchTmpActive = true,
                rootfsExporter = { _, rootfsPath, out ->
                    assertEquals("/tmp/from-workspace.md", rootfsPath)
                    out.write("FROM_WORKSPACE_TMP".toByteArray(Charsets.UTF_8))
                },
            )
            assertEquals("FROM_WORKSPACE_TMP", fallback.staged.single().content)
            assertTrue(fallback.rejectedReasons.isEmpty())

            // `/workspace` remains denied without the WORKSPACE pack even with scratch active.
            val denied = stageAndSanitizeArtifactsStrict(
                artifacts = listOf(workspaceArtifact),
                taskConversationId = taskId,
                taskWorkspaceId = wsId,
                hasWorkspaceAccess = false,
                appFilesDirOverride = filesDir,
                scratchTmpExporter = { _, _ -> error("unused") },
                scratchTmpActive = true,
            )
            assertTrue(denied.staged.isEmpty())
            assertTrue(denied.rejectedReasons.single().contains("workspace_pack_not_authorized"))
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
