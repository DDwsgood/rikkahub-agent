package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.workspace.WorkspaceTreeEntry
import me.rerere.workspace.WorkspaceTreeResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Coverage for [40] G1/G2 pure helpers in WorkspaceTools.kt:
 * - [String.isOutsideWritableRoots]: the writable-root prefix check, including the ".." smuggle fix.
 * - [formatWorkspaceTree]: the workspace_read_folder model-facing text renderer.
 */
class WorkspaceToolsTest {

    @Test
    fun `clean path inside a writable root is not outside`() {
        assertFalse("/workspace/notes.txt".isOutsideWritableRoots())
        assertFalse("/tmp/scratch".isOutsideWritableRoots())
        assertFalse("/workspace".isOutsideWritableRoots())
        assertTrue("/skills/foo".isOutsideWritableRoots())
    }

    @Test
    fun `path outside every writable root is outside`() {
        assertTrue("/etc/passwd".isOutsideWritableRoots())
        assertTrue("/var/log/x".isOutsideWritableRoots())
    }

    @Test
    fun `dotdot smuggle attempt is treated as outside even with a writable prefix`() {
        assertTrue("/workspace/../etc/x".isOutsideWritableRoots())
        assertTrue("/tmp/../../etc/passwd".isOutsideWritableRoots())
    }

    @Test
    fun `formatWorkspaceTree renders empty directory`() {
        val text = formatWorkspaceTree("/workspace", WorkspaceTreeResult(entries = emptyList(), truncated = false))
        assertEquals("/workspace/ (empty)", text)
    }

    @Test
    fun `formatWorkspaceTree indents nested entries by depth`() {
        val result = WorkspaceTreeResult(
            entries = listOf(
                WorkspaceTreeEntry(path = "src", name = "src", isDirectory = true, sizeBytes = 0, depth = 1),
                WorkspaceTreeEntry(path = "src/a.txt", name = "a.txt", isDirectory = false, sizeBytes = 12, depth = 2),
                WorkspaceTreeEntry(path = "b.txt", name = "b.txt", isDirectory = false, sizeBytes = 3, depth = 1),
            ),
            truncated = false,
        )

        val text = formatWorkspaceTree("/workspace", result)

        assertEquals(
            """
            /workspace/
              src/
                a.txt (12 bytes)
              b.txt (3 bytes)
            """.trimIndent(),
            text,
        )
    }

    @Test
    fun `formatWorkspaceTree appends a truncation notice when capped`() {
        val result = WorkspaceTreeResult(
            entries = listOf(
                WorkspaceTreeEntry(path = "a.txt", name = "a.txt", isDirectory = false, sizeBytes = 1, depth = 1),
            ),
            truncated = true,
        )

        val text = formatWorkspaceTree("/workspace", result)

        assertTrue(text.contains("truncated"))
        assertTrue(text.endsWith("truncated: showing 1 entries; narrow the path for a complete listing)"))
    }

    @Test
    fun `workspace tool approval honors per-workspace overrides`() {
        assertTrue(resolveWorkspaceToolApproval("workspace_shell"))
        assertFalse(resolveWorkspaceToolApproval("workspace_shell", mapOf("workspace_shell" to false)))
        assertFalse(resolveWorkspaceToolApproval("workspace_read_file"))
        assertTrue(resolveWorkspaceToolApproval("workspace_read_file", mapOf("workspace_read_file" to true)))
        assertFalse(resolveWorkspaceToolApproval("unknown_tool"))
        assertTrue(resolveWorkspaceToolApproval("unknown_tool", mapOf("unknown_tool" to true)))
    }

    @Test
    fun `normalizeWorkspaceCwd rejects sibling prefix and traversal`() {
        assertEquals("", normalizeWorkspaceCwd(""))
        assertEquals("", normalizeWorkspaceCwd("/workspace"))
        assertEquals("sub", normalizeWorkspaceCwd("sub"))
        assertEquals("b", normalizeWorkspaceCwd("a/../b"))
        assertEquals("sub/file.txt", normalizeWorkspaceCwd("/workspace/sub/file.txt"))
        assertThrows(IllegalArgumentException::class.java) { normalizeWorkspaceCwd("/workspace2/foo") }
        assertThrows(IllegalArgumentException::class.java) { normalizeWorkspaceCwd("../etc") }
        assertThrows(IllegalArgumentException::class.java) { normalizeWorkspaceCwd("/etc/passwd") }
    }

    @Test
    fun `workers without data mounts resolve cwd under shared tmp`() {
        assertEquals("", normalizeWorkspaceCwd("/tmp", temporary = true))
        assertEquals("project", normalizeWorkspaceCwd("/tmp/project", temporary = true))
        assertEquals("project", normalizeWorkspaceCwd("project", temporary = true))
        assertThrows(IllegalArgumentException::class.java) { normalizeWorkspaceCwd("/workspace", temporary = true) }
        assertThrows(IllegalArgumentException::class.java) { normalizeWorkspaceCwd("../sdcard", temporary = true) }
    }

    @Test
    fun `resolveWorkspaceToolTargetPaths handles export single and batch and conflicts`() {
        val single = buildJsonObject { put("path", "/workspace/a.txt") }
        assertEquals(
            listOf("/workspace/a.txt"),
            resolveWorkspaceToolTargetPaths("workspace_export_to_downloads", single),
        )
        val batch = buildJsonObject {
            put("paths", buildJsonArray {
                add(JsonPrimitive("/workspace/a.txt"))
                add(JsonPrimitive("/tmp/b.txt"))
            })
        }
        assertEquals(
            listOf("/workspace/a.txt", "/tmp/b.txt"),
            resolveWorkspaceToolTargetPaths("workspace_export_to_downloads", batch),
        )
        val conflict = buildJsonObject {
            put("path", "/workspace/a.txt")
            put("paths", buildJsonArray { add(JsonPrimitive("/workspace/b.txt")) })
        }
        assertNull(resolveWorkspaceToolTargetPaths("workspace_export_to_downloads", conflict))
    }
}
