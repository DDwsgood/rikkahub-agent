package me.rerere.rikkahub.data.sync

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerializationException
import me.rerere.rikkahub.data.files.WEB_FILE_OWNERSHIP_ARCHIVE_ENTRY
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class PendingRestoreTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun restore() = PendingRestore(
        File(temporary.root, "restore"), database(), File(temporary.root, "files")
    )

    private fun database() = File(temporary.root, "databases/rikka_hub")

    private fun write(file: File, contents: String): File {
        file.parentFile!!.mkdirs()
        file.writeText(contents)
        return file
    }

    private fun stage(restore: PendingRestore): File = restore.createStagingDirectory().also {
        write(File(it, "payload/database/rikka_hub"), "new database")
        write(File(it, "payload/files/upload/photo"), "new photo")
        write(File(it, "settings.json"), "new settings")
        restore.publish(it)
    }

    @Test fun publishingDoesNotTouchLiveFiles() {
        write(database(), "old database")
        write(File(database().path + "-wal"), "old wal")
        stage(restore())
        assertEquals("old database", database().readText())
        assertEquals("old wal", File(database().path + "-wal").readText())
        assertFalse(File(temporary.root, "files/upload/photo").exists())
    }

    @Test fun installsStandaloneDatabaseAndDoesNotReplayOnLaterLaunches() = runBlocking {
        write(database(), "old database")
        listOf("-wal", "-shm", "-journal").forEach { write(File(database().path + it), "old") }
        stage(restore())
        val restored = restore().apply {
            assertEquals("new settings", it)
            assertEquals("new database", database().readText())
            assertEquals("new photo", File(temporary.root, "files/upload/photo").readText())
            listOf("-wal", "-shm", "-journal").forEach { suffix ->
                assertFalse(File(database().path + suffix).exists())
            }
        }
        assertTrue(restored)
        database().writeText("subsequent user changes")
        assertFalse(restore().apply { error("Settings must not be applied again") })
        assertEquals("subsequent user changes", database().readText())
    }

    @Test fun beforeCommitRunsOnlyAfterInstallAndNotOnRollback() = runBlocking {
        write(database(), "old database")
        write(File(database().path + "-wal"), "old wal")
        stage(restore())
        var hookCalls = 0
        try {
            restore().apply(beforeCommit = { hookCalls++ }) { throw IOException("Disk full") }
            error("Expected failure")
        } catch (_: RestoreFailedException) {
            assertEquals(0, hookCalls)
            assertEquals("old database", database().readText())
        }
        stage(restore())
        restore().apply(beforeCommit = {
            hookCalls++
            // Live files are already installed when the hook runs, before the journal commits.
            assertEquals("new database", database().readText())
        }) { }
        assertEquals(1, hookCalls)
    }

    @Test fun beforeCommitFailureKeepsPendingJournalAndRetriesDeterministically() = runBlocking {
        write(database(), "old database")
        stage(restore())
        var attempts = 0
        try {
            restore().apply(beforeCommit = {
                attempts++
                throw IllegalStateException("marker commit failed")
            }) { }
            error("Expected beforeCommit failure")
        } catch (e: IllegalStateException) {
            assertEquals("marker commit failed", e.message)
        }
        assertTrue("failed beforeCommit must keep pending journal for retry",
            File(temporary.root, "restore/pending").isDirectory)
        assertEquals("new database", database().readText())
        assertEquals(1, attempts)

        restore().apply(beforeCommit = { attempts++ }) { }
        assertEquals(2, attempts)
        assertFalse(File(temporary.root, "restore/pending").exists())
        assertEquals("new database", database().readText())
    }

    @Test fun failedSettingsWriteRestoresOriginalDatabaseAndSidecarsAndCanRetry() = runBlocking {
        write(database(), "old database")
        write(File(database().path + "-wal"), "old wal")
        write(File(temporary.root, "files/upload/photo"), "old photo")
        stage(restore())
        try {
            restore().apply { throw IOException("Disk full") }
            error("Expected failure")
        } catch (_: RestoreFailedException) {
            assertEquals("old database", database().readText())
            assertEquals("old wal", File(database().path + "-wal").readText())
            assertEquals("old photo", File(temporary.root, "files/upload/photo").readText())
        }
        stage(restore())
        restore().apply { }
        assertEquals("new database", database().readText())
        assertFalse(File(database().path + "-wal").exists())
    }

    @Test fun failedInitialJournalWriteKeepsOriginalDataAndDoesNotBlockLaterLaunches() = runBlocking {
        write(database(), "old database")
        write(File(database().path + "-wal"), "old wal")
        write(File(temporary.root, "files/upload/photo"), "old photo")
        stage(restore())
        // Force a real I/O failure without relying on disk capacity or filesystem permissions.
        assertTrue(File(temporary.root, "restore/pending/journal.json.tmp").mkdir())

        try {
            restore().apply { error("Settings must not be applied without a journal") }
            error("Expected failure")
        } catch (e: RestoreFailedException) {
            assertTrue(e.cause is IOException)
        }

        assertEquals("old database", database().readText())
        assertEquals("old wal", File(database().path + "-wal").readText())
        assertEquals("old photo", File(temporary.root, "files/upload/photo").readText())
        assertFalse(File(temporary.root, "restore/pending").exists())
        val failed = File(temporary.root, "restore").listFiles()!!.single { it.name.startsWith("failed-") }
        assertEquals("new database", File(failed, "payload/database/rikka_hub").readText())
        assertFalse(restore().apply { error("Failed restore must not be replayed") })

        stage(restore())
        assertTrue(restore().apply { })
        assertEquals("new database", database().readText())
    }

    @Test fun invalidJournalAfterInterruptionKeepsOriginalsForRecovery() = runBlocking {
        write(database(), "old database")
        stage(restore())
        try {
            restore().apply { throw SimulatedProcessDeath() }
        } catch (_: SimulatedProcessDeath) {
            // The live database has been replaced, but the original is still needed for recovery.
        }
        val pending = File(temporary.root, "restore/pending")
        File(pending, "journal.json").writeText("invalid journal")

        try {
            restore().apply { error("Settings must not be applied with an invalid journal") }
            error("Expected failure")
        } catch (e: RestoreRecoveryRequiredException) {
            // Startup must stop because the live files may already have been replaced.
            assertTrue(e.cause is SerializationException)
        }

        assertTrue(pending.isDirectory)
        assertEquals("old database", File(pending, "originals/database/rikka_hub").readText())
        assertEquals("new database", database().readText())
    }

    @Test fun failedRollbackKeepsPendingAndThrowsRecoveryRequired() = runBlocking {
        write(database(), "old database")
        write(File(temporary.root, "files/upload/photo"), "old photo")
        stage(restore())
        val pending = File(temporary.root, "restore/pending")
        try {
            restore().apply {
                // Break the payload parent path so rollback cannot move the installed file back.
                val payloadUpload = File(pending, "payload/files/upload")
                assertTrue(payloadUpload.deleteRecursively())
                payloadUpload.writeText("not a directory")
                throw IOException("Disk full while writing settings")
            }
            error("Expected failure")
        } catch (e: RestoreRecoveryRequiredException) {
            assertTrue("cause should be the original failure", e.cause is IOException)
            assertTrue("rollback error must be preserved as suppressed", !e.cause!!.suppressed.isEmpty())
        }

        // Live files are partially restored, so pending and originals must remain for recovery
        // and the caller must block startup instead of opening this database.
        assertTrue(pending.isDirectory)
        assertEquals("new database", database().readText())
        assertEquals("old database", File(pending, "originals/database/rikka_hub").readText())
        assertEquals("old photo", File(pending, "originals/files/upload/photo").readText())
        assertEquals("new photo", File(temporary.root, "files/upload/photo").readText())
    }

    @Test fun restartResumesInstallationInterruptedBeforeCommit() = runBlocking {
        write(database(), "old database")
        write(File(database().path + "-wal"), "old wal")
        stage(restore())
        try {
            // Error bypasses ordinary exception rollback, simulating process loss after file moves.
            restore().apply { throw SimulatedProcessDeath() }
        } catch (_: SimulatedProcessDeath) {
            assertTrue(File(temporary.root, "restore/pending").exists())
        }
        restore().apply { assertEquals("new settings", it) }
        assertEquals("new database", database().readText())
        assertFalse(File(database().path + "-wal").exists())
        assertFalse(File(temporary.root, "restore/pending").exists())
    }

    @Test fun filesOnlyRestoreLeavesDatabaseAndWalUntouched() = runBlocking {
        write(database(), "old database")
        write(File(database().path + "-wal"), "old wal")
        val restore = restore()
        val staging = restore.createStagingDirectory()
        write(File(staging, "payload/files/fonts/custom.ttf"), "font")
        restore.publish(staging)
        restore.apply { error("No settings in backup") }
        assertEquals("old database", database().readText())
        assertEquals("old wal", File(database().path + "-wal").readText())
        assertEquals("font", File(temporary.root, "files/fonts/custom.ttf").readText())
    }

    private fun stageFull(restore: PendingRestore, withOwnership: Boolean = true): File =
        restore.createStagingDirectory().also { staging ->
            write(File(staging, "payload/database/rikka_hub"), "new database")
            write(File(staging, "payload/files/upload/photo"), "new photo")
            write(File(staging, "settings.json"), "new settings")
            if (withOwnership) {
                PendingRestore.writeDurably(
                    File(staging, WEB_FILE_OWNERSHIP_ARCHIVE_ENTRY),
                    """{"version":1,"owners":{}}""",
                )
            }
            restore.publish(staging)
        }

    @Test fun ownershipFailureRollsBackFilesAndDatabaseAndLeavesSettingsUntouched() = runBlocking {
        write(database(), "old database")
        write(File(temporary.root, "files/upload/photo"), "old photo")
        stageFull(restore())
        var settings = "old settings"
        var owners = "old owners"
        var settingsRestored = false
        try {
            restore().applyWithOwnership(
                restoreOwnership = {
                    owners = "new owners"
                    throw IOException("prefs commit failed")
                },
                rollbackOwnership = { owners = "old owners" },
                rollbackSettings = { settings = "old settings" },
            ) { json ->
                settingsRestored = true
                settings = json
            }
            error("Expected failure")
        } catch (e: RestoreFailedException) {
            assertTrue(e.cause is IOException)
        }

        assertEquals("old database", database().readText())
        assertEquals("old photo", File(temporary.root, "files/upload/photo").readText())
        assertFalse("settings must not be applied before ownership succeeds", settingsRestored)
        assertEquals("old settings", settings)
        assertEquals("old owners", owners)
        assertFalse(File(temporary.root, "restore/pending").exists())
    }

    @Test fun beforeCommitFailureRollsBackOwnershipSettingsFilesAndDatabase() = runBlocking {
        write(database(), "old database")
        write(File(temporary.root, "files/upload/photo"), "old photo")
        stageFull(restore())
        var settings = "old settings"
        var owners = "old owners"
        try {
            restore().applyWithOwnership(
                beforeCommit = {
                    assertEquals("new database", database().readText())
                    assertEquals("new photo", File(temporary.root, "files/upload/photo").readText())
                    assertEquals("new settings", settings)
                    assertEquals("new owners", owners)
                    throw IOException("marker commit failed")
                },
                restoreOwnership = { owners = "new owners" },
                rollbackOwnership = { owners = "old owners" },
                rollbackSettings = { settings = "old settings" },
            ) { json -> settings = json }
            error("Expected failure")
        } catch (e: RestoreFailedException) {
            assertTrue(e.cause is IOException)
        }

        assertEquals("old database", database().readText())
        assertEquals("old photo", File(temporary.root, "files/upload/photo").readText())
        assertEquals("old settings", settings)
        assertEquals("old owners", owners)
        assertFalse(File(temporary.root, "restore/pending").exists())
    }

    @Test fun snapshotFailureOnResumeKeepsJournalAndBlocksStartup() = runBlocking {
        stageFull(restore(), withOwnership = true)
        val crash = runCatching {
            restore().applyWithOwnership(restoreOwnership = { throw AssertionError("process interrupted") }) {}
        }.exceptionOrNull()
        assertTrue(crash is AssertionError)
        val failure = runCatching {
            restore().applyWithOwnership(prepareInstall = { throw IOException("snapshot unavailable") }) {}
        }.exceptionOrNull()
        assertTrue(failure is RestoreRecoveryRequiredException)
        assertTrue(restore().hasPending())
        assertEquals("new database", database().readText())
    }

    @Test fun legacyBackupWithoutOwnershipRestoresSettingsFilesAndDatabase() = runBlocking {
        write(database(), "old database")
        write(File(temporary.root, "files/upload/photo"), "old photo")
        stageFull(restore(), withOwnership = false)
        var settings = "old settings"
        var owners = "old owners"
        var ownershipCalled = false
        val applied = restore().applyWithOwnership(
            restoreOwnership = { assertNull(it); ownershipCalled = true },
            rollbackOwnership = { owners = "rollback must not run" },
            rollbackSettings = { settings = "rollback must not run" },
        ) { json -> settings = json }

        assertTrue(applied)
        assertEquals("new database", database().readText())
        assertEquals("new photo", File(temporary.root, "files/upload/photo").readText())
        assertEquals("new settings", settings)
        assertEquals("old owners", owners)
        assertTrue(ownershipCalled)
        assertFalse(File(temporary.root, "restore/pending").exists())
    }

    @Test fun rollbackFailureBlocksStartupWithRecoveryRequiredAndKeepsCauseAndSuppressed() = runBlocking {
        write(database(), "old database")
        write(File(temporary.root, "files/upload/photo"), "old photo")
        stageFull(restore())
        var settings = "old settings"
        var owners = "old owners"
        val error = runCatching {
            restore().applyWithOwnership(
                beforeCommit = { throw IOException("marker failed") },
                restoreOwnership = { owners = "new owners" },
                rollbackOwnership = { owners = "old owners" },
                rollbackSettings = { throw IllegalStateException("settings rollback failed") },
            ) { json -> settings = json }
        }.exceptionOrNull()

        assertTrue("expected RestoreRecoveryRequiredException, got $error", error is RestoreRecoveryRequiredException)
        assertTrue(error!!.cause is IOException)
        assertTrue(
            "rollback failure must be suppressed on the original cause",
            error.cause!!.suppressed.any { it.message == "settings rollback failed" },
        )
        assertTrue("pending journal must remain for recovery", File(temporary.root, "restore/pending").isDirectory)
        assertEquals("old database", database().readText())
        assertEquals("old photo", File(temporary.root, "files/upload/photo").readText())
        assertEquals("old owners", owners)
        assertEquals("failed settings rollback leaves new settings while startup is blocked", "new settings", settings)
    }

    @Test fun ownershipCallbackRunsAfterFilesInstallAndRollsBackOnFailure() = runBlocking {
        write(File(temporary.root, "files/upload/photo"), "old photo")
        val restore = restore()
        val staging = restore.createStagingDirectory()
        write(File(staging, "payload/files/upload/photo"), "new photo")
        PendingRestore.writeDurably(
            File(staging, WEB_FILE_OWNERSHIP_ARCHIVE_ENTRY),
            """{"version":1,"owners":{}}""",
        )
        restore.publish(staging)
        var observedContent: String? = null
        try {
            restore().applyWithOwnership(
                restoreOwnership = { ownershipJson ->
                    observedContent = File(temporary.root, "files/upload/photo").readText()
                    assertTrue(requireNotNull(ownershipJson).contains("\"owners\""))
                    throw IOException("prefs commit failed")
                }
            ) { error("Settings must not be applied after ownership failure") }
            error("Expected failure")
        } catch (_: RestoreFailedException) {
            assertEquals("ownership callback must run after files are installed", "new photo", observedContent)
            assertEquals("failed ownership restore must roll back installed files", "old photo", File(temporary.root, "files/upload/photo").readText())
        }
    }

    @Test fun staleFailedRestoreIsolationDirsAreCleanedWhileRecentEvidenceAndPendingSurvive() = runBlocking {
        val root = File(temporary.root, "restore")
        val oldFailed = File(root, "failed-old")
        write(File(oldFailed, "payload/files/upload/secret-photo"), "sensitive payload")
        write(File(oldFailed, "originals/files/upload/secret-photo"), "sensitive original")
        val freshFailed = File(root, "failed-fresh")
        write(File(freshFailed, "payload/files/upload/recent"), "recent evidence")
        val pending = File(root, "pending")
        write(File(pending, "journal.json"), "{}")
        val now = System.currentTimeMillis()
        assertTrue(oldFailed.setLastModified(now - FAILED_RESTORE_RETENTION_MS - 60_000))
        assertTrue(pending.setLastModified(now - FAILED_RESTORE_RETENTION_MS - 60_000))

        restore().cleanupAbandoned(now)

        assertFalse("stale failed isolation dir must be purged", oldFailed.exists())
        assertTrue("fresh failed evidence must survive for diagnosis", freshFailed.isDirectory)
        assertEquals("recent evidence", File(freshFailed, "payload/files/upload/recent").readText())
        assertTrue("fail-safe pending recovery dir must never be cleaned here", pending.isDirectory)
        assertEquals("{}", File(pending, "journal.json").readText())
    }

    @Test fun abandonedPreparingAndCompletedDirsAreCleanedOnApply() = runBlocking {
        val root = File(temporary.root, "restore")
        write(File(root, "preparing-abandoned/payload/x"), "stale")
        write(File(root, "completed-finished/payload/y"), "stale")
        assertFalse(restore().apply { error("must not restore") })
        assertFalse(File(root, "preparing-abandoned").exists())
        assertFalse(File(root, "completed-finished").exists())
    }

    @Test fun cannotReplaceAlreadyPendingRestore() {
        assertFalse(restore().hasPending())
        stage(restore())
        assertTrue(restore().hasPending())
        assertThrows(IllegalStateException::class.java) { restore().createStagingDirectory() }
    }

    @Test fun rejectsArchiveTraversalPaths() {
        for (path in listOf("../database", "/absolute", "skills/../../database", "skills/..\\database")) {
            assertThrows(IllegalArgumentException::class.java) {
                PendingRestore.resolveInside(temporary.root, path)
            }
        }
    }

    private class SimulatedProcessDeath : Error()
}
