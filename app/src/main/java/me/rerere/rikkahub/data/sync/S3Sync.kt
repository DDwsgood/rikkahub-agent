package me.rerere.rikkahub.data.sync

import android.content.Context
import android.util.Log
import io.ktor.client.HttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.sync.s3.S3Client
import me.rerere.rikkahub.data.sync.s3.S3Config
import me.rerere.rikkahub.data.sync.s3.S3ListResult
import me.rerere.rikkahub.data.sync.s3.S3Object
import me.rerere.rikkahub.data.sync.s3.requireValidEndpoint
import me.rerere.rikkahub.utils.fileSizeToString
import java.io.File
import java.time.Instant

private const val TAG = "S3Sync"
internal const val S3_MAX_LIST_PAGES = 100

/**
 * Collects every page from a paginated S3 ListObjectsV2 listing while enforcing a hard page
 * bound and rejecting truncated responses without a usable token or repeated tokens (which
 * would otherwise loop forever or silently drop history).
 */
internal suspend fun collectS3BackupObjects(
    maxPages: Int = S3_MAX_LIST_PAGES,
    maxKeys: Int = 1000,
    listPage: suspend (continuationToken: String?, maxKeys: Int) -> S3ListResult,
): List<S3Object> {
    require(maxPages > 0) { "maxPages must be positive" }
    val objects = mutableListOf<S3Object>()
    val seenTokens = mutableSetOf<String>()
    var continuationToken: String? = null
    var pageCount = 0
    while (true) {
        if (pageCount >= maxPages) {
            throw IllegalStateException("S3 backup listing exceeded the $maxPages page limit")
        }
        val result = listPage(continuationToken, maxKeys)
        pageCount++
        objects += result.objects
        if (!result.isTruncated) break
        val nextToken = result.nextContinuationToken?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("S3 backup listing was truncated without a continuation token")
        if (!seenTokens.add(nextToken)) {
            throw IllegalStateException("S3 backup listing repeated continuation token")
        }
        continuationToken = nextToken
    }
    return objects
}

class S3Sync(
    private val backupManager: BackupManager,
    private val context: Context,
    private val httpClient: HttpClient,
) {
    private fun getS3Client(config: S3Config): S3Client {
        return S3Client(config, httpClient)
    }

    suspend fun testS3(config: S3Config) = withContext(Dispatchers.IO) {
        config.requireValidEndpoint()
        val client = getS3Client(config)
        // Test by listing objects with max 1 result
        client.listObjects(maxKeys = 1).getOrThrow()
        Log.i(TAG, "testS3: Connection successful")
    }

    suspend fun backupToS3(config: S3Config) = withContext(Dispatchers.IO) {
        config.requireValidEndpoint()
        val file = prepareBackupFile(config)
        try {
            val client = getS3Client(config)
            val key = "rikkahub_backups/${file.name}"

            client.putObject(
                key = key,
                file = file,
                contentType = "application/zip"
            ).getOrThrow()

            Log.i(TAG, "backupToS3: Uploaded ${file.name} (${file.length().fileSizeToString()})")
        } finally {
            file.delete()
        }
    }

    suspend fun listBackupFiles(config: S3Config): List<S3BackupItem> = withContext(Dispatchers.IO) {
        config.requireValidEndpoint()
        val client = getS3Client(config)
        val objects = collectS3BackupObjects { continuationToken, maxKeys ->
            client.listObjects(
                prefix = "rikkahub_backups/",
                maxKeys = maxKeys,
                continuationToken = continuationToken,
            ).getOrThrow()
        }

        objects
            .filter { it.key.startsWith("rikkahub_backups/backup_") && it.key.endsWith(".zip") }
            .map { obj ->
                S3BackupItem(
                    key = obj.key,
                    displayName = obj.key.substringAfterLast("/"),
                    size = obj.size,
                    lastModified = obj.lastModified ?: Instant.EPOCH
                )
            }
            .sortedByDescending { it.lastModified }
    }

    suspend fun restoreFromS3(config: S3Config, item: S3BackupItem) = withContext(Dispatchers.IO) {
        config.requireValidEndpoint()
        val client = getS3Client(config)
        val backupFile = File.createTempFile("restore-", ".zip", context.cacheDir)

        try {
            // Download backup file directly to file to avoid OOM
            Log.i(TAG, "restoreFromS3: Downloading ${item.displayName}")
            client.downloadObjectToFile(item.key, backupFile).getOrThrow()

            Log.i(TAG, "restoreFromS3: Downloaded ${backupFile.length().fileSizeToString()}")

            // Restore from backup file
            restoreFromBackupFile(backupFile, config)
        } finally {
            // Clean up temp file
            if (backupFile.exists()) {
                backupFile.delete()
                Log.i(TAG, "restoreFromS3: Cleaned up temporary backup file")
            }
        }
    }

    suspend fun deleteS3BackupFile(config: S3Config, item: S3BackupItem) = withContext(Dispatchers.IO) {
        config.requireValidEndpoint()
        val client = getS3Client(config)
        client.deleteObject(item.key).getOrThrow()
        Log.i(TAG, "deleteS3BackupFile: Deleted ${item.key}")
    }

    suspend fun prepareBackupFile(config: S3Config): File = backupManager.createBackup(
        includeDatabase = S3Config.BackupItem.DATABASE in config.items,
        includeFiles = S3Config.BackupItem.FILES in config.items,
        includeSettings = S3Config.BackupItem.SETTINGS in config.items,
    )

    private suspend fun restoreFromBackupFile(backupFile: File, config: S3Config) = backupManager.stageRestore(
        archive = backupFile,
        includeDatabase = S3Config.BackupItem.DATABASE in config.items,
        includeFiles = S3Config.BackupItem.FILES in config.items,
        includeSettings = S3Config.BackupItem.SETTINGS in config.items,
    )

}

data class S3BackupItem(
    val key: String,
    val displayName: String,
    val size: Long,
    val lastModified: Instant,
)
