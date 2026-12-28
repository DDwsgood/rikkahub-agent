package me.rerere.rikkahub.debug

import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** JVM tests for the injectable legacy report replacement fallback in DebugBridgeSupport. */
class DebugReportReplaceTest {
    private fun newTempDir(): File =
        Files.createTempDirectory("debug-report-replace-test").toFile()

    private fun deleteTree(dir: File) {
        dir.deleteRecursively()
    }

    private fun reportFiles(dir: File): List<File> =
        dir.listFiles().orEmpty().filter { it.name.startsWith(".bak-") }

    @Test
    fun `initial direct rename succeeds without creating backup`() {
        val dir = newTempDir()
        try {
            val target = File(dir, "result.json")
            val temp = File(dir, "new.tmp").apply { writeText("new") }
            var backupPrepared = false
            val ops = LegacyReportReplaceOps(
                rename = { from, to -> from.renameTo(to) },
                createBackupFile = { _, _ ->
                    backupPrepared = true
                    error("backup must not be created when first rename succeeds")
                },
            )
            assertTrue(DebugBridgeSupport.legacyReplaceWithBackup(temp, target, dir, ops))
            assertEquals("new", target.readText())
            assertFalse(temp.exists())
            assertFalse("first rename should avoid backup creation", backupPrepared)
            assertTrue(reportFiles(dir).isEmpty())
        } finally {
            deleteTree(dir)
        }
    }

    @Test
    fun `backup preparation exception is caught logged and preserves files`() {
        val dir = newTempDir()
        try {
            val target = File(dir, "result.json").apply { writeText("old") }
            val temp = File(dir, "new.tmp").apply { writeText("new") }
            val logs = mutableListOf<String>()
            val ops = LegacyReportReplaceOps(
                rename = { from, to -> if (from == temp) false else from.renameTo(to) },
                createBackupFile = { _, _ -> throw IOException("injected backup creation failure") },
                log = { logs += it },
            )
            assertFalse(DebugBridgeSupport.legacyReplaceWithBackup(temp, target, dir, ops))
            assertEquals("old", target.readText())
            assertEquals("new", temp.readText())
            assertTrue(
                "unexpected exception must be logged without message content: $logs",
                logs.any {
                    it.contains("Report backup replacement failed") &&
                        it.contains("type=IOException") &&
                        !it.contains("injected backup")
                },
            )
            assertTrue(reportFiles(dir).isEmpty())
        } finally {
            deleteTree(dir)
        }
    }

    @Test
    fun `successful replacement logs backup cleanup failure and leaves backup`() {
        val dir = newTempDir()
        try {
            val target = File(dir, "result.json").apply { writeText("old") }
            val temp = File(dir, "new.tmp").apply { writeText("new") }
            var renameCalls = 0
            var deleteCalls = 0
            val logs = mutableListOf<String>()
            val ops = LegacyReportReplaceOps(
                rename = { from, to ->
                    renameCalls++
                    if (renameCalls == 1) false else from.renameTo(to)
                },
                delete = { file ->
                    deleteCalls++
                    if (deleteCalls == 1) file.delete() else false
                },
                log = { logs += it },
            )

            assertTrue(DebugBridgeSupport.legacyReplaceWithBackup(temp, target, dir, ops))
            assertEquals("new", target.readText())
            assertTrue(
                "success-path backup cleanup failure must be logged: $logs",
                logs.any { it.contains("Failed to remove report backup") },
            )
            val backups = reportFiles(dir)
            assertEquals("undeleted backup remains for diagnosis", 1, backups.size)
            assertEquals("old", backups.single().readText())
        } finally {
            deleteTree(dir)
        }
    }

    @Test
    fun `successful replacement removes backup without warnings`() {
        val dir = newTempDir()
        try {
            val target = File(dir, "result.json").apply { writeText("old") }
            val temp = File(dir, "new.tmp").apply { writeText("new") }
            var renameCalls = 0
            val logs = mutableListOf<String>()
            val ops = LegacyReportReplaceOps(
                rename = { from, to ->
                    renameCalls++
                    if (renameCalls == 1) false else from.renameTo(to)
                },
                log = { logs += it },
            )

            assertTrue(DebugBridgeSupport.legacyReplaceWithBackup(temp, target, dir, ops))
            assertEquals("new", target.readText())
            assertTrue(logs.isEmpty())
            assertTrue(reportFiles(dir).isEmpty())
        } finally {
            deleteTree(dir)
        }
    }

    @Test
    fun `failed final rename restores previous report when restore succeeds`() {
        val dir = newTempDir()
        try {
            val target = File(dir, "result.json").apply { writeText("old") }
            val temp = File(dir, "new.tmp").apply { writeText("new") }
            var renameCalls = 0
            val logs = mutableListOf<String>()
            val ops = LegacyReportReplaceOps(
                rename = { from, to ->
                    renameCalls++
                    when (renameCalls) {
                        1 -> false
                        2 -> from.renameTo(to)
                        else -> false
                    }
                },
                log = { logs += it },
            )

            assertFalse(DebugBridgeSupport.legacyReplaceWithBackup(temp, target, dir, ops))
            assertEquals("old", target.readText())
            assertTrue(reportFiles(dir).isEmpty())
            assertTrue(logs.any { it.contains("restored previous file") })
        } finally {
            deleteTree(dir)
        }
    }

    @Test
    fun `failed final rename and failed restore keeps old report in backup and logs it`() {
        val dir = newTempDir()
        try {
            val target = File(dir, "result.json").apply { writeText("old") }
            val temp = File(dir, "new.tmp").apply { writeText("new") }
            var renameCalls = 0
            val logs = mutableListOf<String>()
            val ops = LegacyReportReplaceOps(
                rename = { from, to ->
                    renameCalls++
                    when (renameCalls) {
                        1 -> false
                        2 -> from.renameTo(to)
                        else -> false
                    }
                },
                restore = { _, _ -> false },
                log = { logs += it },
            )

            assertFalse(DebugBridgeSupport.legacyReplaceWithBackup(temp, target, dir, ops))
            assertFalse("canonical report must remain absent after failed restore", target.exists())
            val backups = reportFiles(dir)
            assertEquals(1, backups.size)
            assertEquals("old", backups.single().readText())
            assertTrue(
                "restore failure must log the backup name: $logs",
                logs.any { it.contains("Failed to restore report backup") && it.contains(backups.single().name) },
            )
        } finally {
            deleteTree(dir)
        }
    }

    @Test
    fun `unexpected exception after backup restores canonical report`() {
        val dir = newTempDir()
        try {
            val target = File(dir, "result.json").apply { writeText("old") }
            val temp = File(dir, "new.tmp").apply { writeText("new") }
            var renameCalls = 0
            val logs = mutableListOf<String>()
            val ops = LegacyReportReplaceOps(
                rename = { from, to ->
                    renameCalls++
                    when (renameCalls) {
                        1 -> false
                        2 -> from.renameTo(to)
                        else -> throw IOException("injected rename failure")
                    }
                },
                log = { logs += it },
            )

            assertFalse(DebugBridgeSupport.legacyReplaceWithBackup(temp, target, dir, ops))
            assertEquals("old", target.readText())
            assertTrue(reportFiles(dir).isEmpty())
            assertTrue(logs.any { it.contains("Report backup replacement failed") })
            assertTrue(logs.any { it.contains("Restored previous report after unexpected failure") })
        } finally {
            deleteTree(dir)
        }
    }

    @Test
    fun `backup preparation failure leaves original and temp untouched`() {
        val dir = newTempDir()
        try {
            val target = File(dir, "result.json").apply { writeText("old") }
            val temp = File(dir, "new.tmp").apply { writeText("new") }
            val logs = mutableListOf<String>()
            val ops = LegacyReportReplaceOps(
                rename = { from, to -> if (from == temp) false else from.renameTo(to) },
                delete = { false },
                log = { logs += it },
            )

            assertFalse(DebugBridgeSupport.legacyReplaceWithBackup(temp, target, dir, ops))
            assertEquals("old", target.readText())
            assertEquals("new", temp.readText())
            assertTrue(logs.any { it.contains("Failed to prepare report backup") })
        } finally {
            deleteTree(dir)
        }
    }
}
