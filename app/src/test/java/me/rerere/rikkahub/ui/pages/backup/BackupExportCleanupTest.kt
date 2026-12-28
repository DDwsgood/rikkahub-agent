package me.rerere.rikkahub.ui.pages.backup

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class BackupExportCleanupTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun newExportFile(name: String): File =
        File(temp.root, name).apply { writeText("backup-bytes") }

    @Test
    fun `export cleanup deletes archive when recordBackupTime throws cancellation`() = runBlocking {
        val file = newExportFile("backup_cancel.zip")
        val error = runCatching {
            BackupVM.exportBackupFileWithCleanup(
                prepare = { file },
                recordBackupTime = { throw CancellationException("cancelled") },
            )
        }.exceptionOrNull()
        assertTrue("expected CancellationException, got $error", error is CancellationException)
        assertFalse("failed export must delete temp archive", file.exists())
    }

    @Test
    fun `export cleanup deletes archive when recordBackupTime fails and propagates failure`() = runBlocking {
        val file = newExportFile("backup_io.zip")
        val error = runCatching {
            BackupVM.exportBackupFileWithCleanup(
                prepare = { file },
                recordBackupTime = { throw IOException("write failed") },
            )
        }.exceptionOrNull()
        assertTrue("expected IOException, got $error", error is IOException)
        assertFalse("failed export must delete temp archive", file.exists())
    }

    @Test
    fun `export cleanup deletes archive when coroutine is cancelled while recording time`() = runBlocking {
        val file = newExportFile("backup_late_cancel.zip")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val errorDeferred = CompletableDeferred<Throwable?>()
        try {
            val job = scope.launch {
                val error = runCatching {
                    BackupVM.exportBackupFileWithCleanup(
                        prepare = { file },
                        recordBackupTime = {
                            started.complete(Unit)
                            gate.await()
                        },
                    )
                }.exceptionOrNull()
                errorDeferred.complete(error)
            }
            started.await()
            job.cancel()
            job.join()
            val error = errorDeferred.await()
            assertTrue("expected CancellationException, got $error", error is CancellationException)
            assertFalse("cancelled export must delete temp archive", file.exists())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `export cleanup keeps archive on success`() = runBlocking {
        val file = newExportFile("backup_ok.zip")
        try {
            val returned = BackupVM.exportBackupFileWithCleanup(
                prepare = { file },
                recordBackupTime = {},
            )
            assertTrue(returned === file)
            assertTrue(returned.isFile)
            assertTrue(returned.readText() == "backup-bytes")
        } finally {
            file.delete()
        }
    }
}
