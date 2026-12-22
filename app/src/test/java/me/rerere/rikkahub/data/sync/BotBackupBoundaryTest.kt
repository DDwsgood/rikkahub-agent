package me.rerere.rikkahub.data.sync

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BotBackupBoundaryTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun `only user trees and explicit bot stores enter file backups`() {
        val root = temp.newFolder()
        val expected = setOf(
            "datastore/core_memory.preferences_pb",
            "datastore/workflow_timecron_slot_checkpoints.preferences_pb",
            "workspace/reports/test.txt", "workspaces/main/files/src/data.txt", "chat_drafts/first.json",
        )
        for (path in expected + listOf("workspaces/main/linux/etc/hosts", "workspaces/main/tmp/a", "datastore/settings.preferences_pb")) {
            root.resolve(path).apply { parentFile!!.mkdirs(); writeText("test") }
        }
        Files.createSymbolicLink(root.resolve("workspace/link").toPath(), root.resolve("datastore").toPath())
        assertEquals(expected, BackupManager.backupAttachmentPaths(root).toSet())
        assertThrows(IllegalArgumentException::class.java) {
            PendingRestore.resolveInside(root, "workspace/link/settings.preferences_pb")
        }
    }
}
