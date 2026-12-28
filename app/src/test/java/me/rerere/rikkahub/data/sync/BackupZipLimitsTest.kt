package me.rerere.rikkahub.data.sync

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class BackupZipLimitsTest {
    @get:Rule val temp = TemporaryFolder()

    private fun restoreRoot() = File(temp.root, "restore")

    private fun restore() = PendingRestore(
        root = restoreRoot(),
        databaseFile = File(temp.root, "databases/rikka_hub"),
        filesDir = File(temp.root, "files"),
    )

    private fun zip(name: String, vararg entries: Pair<String, ByteArray>): File {
        val archive = File(temp.root, name)
        ZipOutputStream(archive.outputStream()).use { zip ->
            entries.forEach { (entryName, content) ->
                zip.putNextEntry(ZipEntry(entryName))
                zip.write(content)
                zip.closeEntry()
            }
        }
        return archive
    }

    private fun assertStagingCleaned() {
        val restoreDir = restoreRoot()
        assertFalse("pending restore must not be published on failure", File(restoreDir, "pending").exists())
        val leftovers = restoreDir.listFiles()?.filter { it.name.startsWith("preparing-") }.orEmpty()
        assertTrue("staging directories must be cleaned up, found $leftovers", leftovers.isEmpty())
    }

    private suspend fun expectIllegalArgument(
        archive: File,
        includeFiles: Boolean,
        includeSettings: Boolean,
        limits: BackupZipLimits = BackupZipLimits.DEFAULT,
        messagePart: String,
    ) {
        val error = runCatching {
            BackupManager.stageBackupArchive(
                restore = restore(),
                archive = archive,
                includeDatabase = false,
                includeFiles = includeFiles,
                includeSettings = includeSettings,
                databaseName = "rikka_hub",
                limits = limits,
            )
        }.exceptionOrNull()
        assertTrue("expected IllegalArgumentException, got $error", error is IllegalArgumentException)
        assertTrue(
            "error message '${error?.message}' should contain '$messagePart'",
            error?.message?.contains(messagePart) == true,
        )
        assertStagingCleaned()
    }

    @Test
    fun `valid archive is staged and published`() = runBlocking {
        val archive = zip(
            "valid.zip",
            "settings.json" to "{\"init\":false}".toByteArray(),
            "upload/a.txt" to "hello".toByteArray(),
        )
        val restore = restore()
        var stagedSettingsContent: String? = null
        BackupManager.stageBackupArchive(
            restore = restore,
            archive = archive,
            includeDatabase = false,
            includeFiles = true,
            includeSettings = true,
            databaseName = "rikka_hub",
        ) { _, settingsFile, _ ->
            assertTrue(settingsFile.isFile)
            stagedSettingsContent = settingsFile.readText()
        }
        assertEquals("{\"init\":false}", stagedSettingsContent)
        assertTrue(restore.hasPending())
        assertEquals(
            "hello",
            File(restoreRoot(), "pending/payload/files/upload/a.txt").readText(),
        )
    }

    @Test
    fun `path traversal entry is rejected and staging is cleaned`() = runBlocking {
        val archive = zip("traversal.zip", "../evil.txt" to "x".toByteArray())
        expectIllegalArgument(
            archive = archive,
            includeFiles = true,
            includeSettings = true,
            messagePart = "Invalid backup entry path",
        )
        assertFalse(File(temp.root, "evil.txt").exists())
    }

    @Test
    fun `entry count limit rejects archive and cleans staging`() = runBlocking {
        val archive = zip(
            "too-many.zip",
            "upload/a" to "a".toByteArray(),
            "upload/b" to "b".toByteArray(),
            "upload/c" to "c".toByteArray(),
        )
        expectIllegalArgument(
            archive = archive,
            includeFiles = true,
            includeSettings = false,
            limits = BackupZipLimits(maxEntries = 2),
            messagePart = "too many entries",
        )
    }

    @Test
    fun `single entry limit rejects oversized file and cleans staging`() = runBlocking {
        val archive = zip("big-file.zip", "upload/big" to ByteArray(64) { 'x'.code.toByte() })
        expectIllegalArgument(
            archive = archive,
            includeFiles = true,
            includeSettings = false,
            limits = BackupZipLimits(maxEntryBytes = 16),
            messagePart = "exceeds size limit",
        )
    }

    @Test
    fun `total extracted size limit rejects archive spanning multiple entries`() = runBlocking {
        val archive = zip(
            "too-large-total.zip",
            "upload/a" to ByteArray(8) { 'a'.code.toByte() },
            "upload/b" to ByteArray(8) { 'b'.code.toByte() },
        )
        expectIllegalArgument(
            archive = archive,
            includeFiles = true,
            includeSettings = false,
            limits = BackupZipLimits(maxEntryBytes = 100, maxTotalBytes = 10),
            messagePart = "size limit",
        )
    }

    @Test
    fun `settings json has its own size limit`() = runBlocking {
        val archive = zip("big-settings.zip", "settings.json" to ByteArray(32) { 'x'.code.toByte() })
        expectIllegalArgument(
            archive = archive,
            includeFiles = false,
            includeSettings = true,
            limits = BackupZipLimits(maxEntryBytes = 1024, maxSettingsBytes = 16),
            messagePart = "exceeds size limit",
        )
    }

    @Test
    fun `default settings limit rejects production-oversized settings json`() = runBlocking {
        val oversized = ByteArray((BackupZipLimits.DEFAULT_MAX_SETTINGS_BYTES + 1).toInt()) { 'x'.code.toByte() }
        val archive = zip("big-settings-default.zip", "settings.json" to oversized)
        expectIllegalArgument(
            archive = archive,
            includeFiles = false,
            includeSettings = true,
            messagePart = "exceeds size limit",
        )
    }

    @Test
    fun `staged settings validation uses the provided limits instead of the default`() = runBlocking {
        val settingsFile = File(temp.root, "settings.json").apply {
            writeText("{\"not\":\"a valid settings document but long enough\"}")
        }
        val oversized = runCatching {
            BackupManager.normalizeStagedSettings(
                settingsFile = settingsFile,
                json = Json { },
                limits = BackupZipLimits(maxSettingsBytes = 8),
            )
        }.exceptionOrNull()
        assertTrue(
            "small custom maxSettingsBytes must reject with the size error, got $oversized",
            oversized is IllegalArgumentException &&
                oversized.message?.contains("Backup settings.json exceeds size limit") == true,
        )

        val withinLimit = runCatching {
            BackupManager.normalizeStagedSettings(
                settingsFile = settingsFile,
                json = Json { },
                limits = BackupZipLimits(maxSettingsBytes = 1024),
            )
        }.exceptionOrNull()
        assertFalse(
            "larger custom maxSettingsBytes must not hit the hardcoded default size error",
            withinLimit?.message?.contains("Backup settings.json exceeds size limit") == true,
        )
    }

    @Test
    fun `validation hook failure removes staging and never publishes`() = runBlocking {
        val archive = zip("hook-fail.zip", "settings.json" to "{}".toByteArray())
        val error = runCatching {
            BackupManager.stageBackupArchive(
                restore = restore(),
                archive = archive,
                includeDatabase = false,
                includeFiles = false,
                includeSettings = true,
                databaseName = "rikka_hub",
            ) { _, _, _ -> error("invalid staged database/settings") }
        }.exceptionOrNull()
        assertTrue("expected hook failure, got $error", error is IllegalStateException)
        assertStagingCleaned()
    }

    @Test
    fun `archive writer at exact limits produces archive accepted by restore`() = runBlocking {
        val limits = BackupZipLimits(
            maxEntries = 3,
            maxEntryBytes = 8L,
            maxTotalBytes = 16L,
            maxSettingsBytes = 8L,
        )
        val archive = File(temp.root, "writer-exact.zip")
        ZipOutputStream(archive.outputStream()).use { zip ->
            val writer = BackupArchiveWriter(zip, limits)
            writer.writeBytes("settings.json", ByteArray(4) { 's'.code.toByte() }, limits.maxSettingsBytes)
            writer.writeBytes("upload/a", ByteArray(8) { 'a'.code.toByte() })
            writer.writeBytes("upload/b", ByteArray(4) { 'b'.code.toByte() })
        }

        val restore = restore()
        BackupManager.stageBackupArchive(
            restore = restore,
            archive = archive,
            includeDatabase = false,
            includeFiles = true,
            includeSettings = true,
            databaseName = "rikka_hub",
            limits = limits,
        ) { _, settingsFile, _ ->
            assertTrue(settingsFile.isFile)
        }
        assertTrue("exact-limit archive must be restorable", restore.hasPending())
        assertEquals(
            "aaaaaaaa",
            File(restoreRoot(), "pending/payload/files/upload/a").readText(),
        )
        assertEquals(
            "bbbb",
            File(restoreRoot(), "pending/payload/files/upload/b").readText(),
        )
    }

    @Test
    fun `archive writer rejects too many entries with restore-equivalent limit`() {
        val limits = BackupZipLimits(maxEntries = 2, maxTotalBytes = 1024L)
        val archive = File(temp.root, "writer-too-many.zip")
        val error = runCatching {
            ZipOutputStream(archive.outputStream()).use { zip ->
                val writer = BackupArchiveWriter(zip, limits)
                repeat(3) { index ->
                    writer.writeBytes("upload/$index", "x".toByteArray())
                }
            }
        }.exceptionOrNull()
        assertTrue("expected IllegalArgumentException, got $error", error is IllegalArgumentException)
        assertTrue(error?.message?.contains("too many entries") == true)
    }

    @Test
    fun `archive writer rejects oversized attachment and oversized settings separately`() {
        val attachmentArchive = File(temp.root, "writer-big-attachment.zip")
        val attachmentError = runCatching {
            ZipOutputStream(attachmentArchive.outputStream()).use { zip ->
                val writer = BackupArchiveWriter(
                    zip,
                    BackupZipLimits(maxEntryBytes = 8L, maxTotalBytes = 1024L),
                )
                writer.writeBytes("upload/big", ByteArray(9))
            }
        }.exceptionOrNull()
        assertTrue(attachmentError is IllegalArgumentException)
        assertTrue(
            "attachment error should name the entry and limit: ${attachmentError?.message}",
            attachmentError?.message?.contains("upload/big") == true &&
                attachmentError.message?.contains("exceeds size limit") == true &&
                attachmentError.message?.contains("8") == true,
        )

        val settingsArchive = File(temp.root, "writer-big-settings.zip")
        val settingsError = runCatching {
            ZipOutputStream(settingsArchive.outputStream()).use { zip ->
                val writer = BackupArchiveWriter(
                    zip,
                    BackupZipLimits(maxEntryBytes = 1024L, maxSettingsBytes = 4L, maxTotalBytes = 1024L),
                )
                writer.writeBytes(
                    "settings.json",
                    ByteArray(5),
                    maxEntryBytes = BackupZipLimits(maxSettingsBytes = 4L).maxSettingsBytes,
                )
            }
        }.exceptionOrNull()
        assertTrue(settingsError is IllegalArgumentException)
        assertTrue(
            "settings error should name settings.json: ${settingsError?.message}",
            settingsError?.message?.contains("settings.json") == true &&
                settingsError.message?.contains("exceeds size limit") == true,
        )
    }

    @Test
    fun `archive writer rejects total size overflow across entries`() {
        val limits = BackupZipLimits(maxEntryBytes = 100L, maxTotalBytes = 10L)
        val archive = File(temp.root, "writer-too-big-total.zip")
        val error = runCatching {
            ZipOutputStream(archive.outputStream()).use { zip ->
                val writer = BackupArchiveWriter(zip, limits)
                writer.writeBytes("upload/a", ByteArray(6))
                writer.writeBytes("upload/b", ByteArray(5))
            }
        }.exceptionOrNull()
        assertTrue("expected IllegalArgumentException, got $error", error is IllegalArgumentException)
        assertTrue(
            "total error should mention total size limit: ${error?.message}",
            error?.message?.contains("total size limit") == true,
        )
    }

    @Test
    fun `archive writer matches restore when total budget is exhausted before a zero-byte entry`() {
        val limits = BackupZipLimits(maxEntryBytes = 4L, maxTotalBytes = 4L)
        val archive = File(temp.root, "writer-zero-after-full.zip")
        val error = runCatching {
            ZipOutputStream(archive.outputStream()).use { zip ->
                val writer = BackupArchiveWriter(zip, limits)
                writer.writeBytes("upload/full", ByteArray(4))
                writer.writeBytes("upload/empty", ByteArray(0))
            }
        }.exceptionOrNull()
        assertTrue("expected IllegalArgumentException, got $error", error is IllegalArgumentException)
        assertTrue(error?.message?.contains("total size limit") == true)
    }
}
