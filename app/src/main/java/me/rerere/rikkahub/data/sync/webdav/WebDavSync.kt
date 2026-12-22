package me.rerere.rikkahub.data.sync.webdav

import android.content.Context
import android.util.Log
import io.ktor.client.HttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.sync.BackupManager
import me.rerere.rikkahub.data.datastore.WebDavConfig
import me.rerere.rikkahub.utils.fileSizeToString
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.time.Instant

private const val TAG = "WebDavSync"

internal fun webDavResourcePathFromHref(href: String, collectionUrl: String): String? {
    val base = parseWebDavUri(collectionUrl.trimEnd('/') + "/") ?: return null
    val target = parseWebDavUri(href) ?: return null
    val resolved = runCatching { base.resolve(target) }.getOrNull() ?: return null
    val collectionSegments = decodeWebDavPathSegments(base.rawPath.orEmpty()) ?: return null
    val targetSegments = decodeWebDavPathSegments(resolved.rawPath.orEmpty()) ?: return null
    if (targetSegments.size <= collectionSegments.size) return null
    if (targetSegments.subList(0, collectionSegments.size) != collectionSegments) return null
    return targetSegments.drop(collectionSegments.size).joinToString("/")
}

private fun parseWebDavUri(raw: String): URI? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    val escaped = buildString {
        for (ch in trimmed) {
            if (ch == ' ') append("%20") else append(ch)
        }
    }
    return runCatching { URI(escaped) }.getOrNull()
}

private fun decodeWebDavPathSegments(rawPath: String): List<String>? {
    val trimmed = rawPath.trimEnd('/')
    if (trimmed.isEmpty() || trimmed == "/") return emptyList()
    if (!trimmed.startsWith("/")) return null
    val rawSegments = trimmed.substring(1).split('/')
    if (rawSegments.any { it.isEmpty() }) return null
    return rawSegments.map { segment ->
        val decoded = runCatching {
            URLDecoder.decode(segment.replace("+", "%2B"), "UTF-8")
        }.getOrNull() ?: return null
        if (
            decoded.isEmpty() ||
            decoded == "." ||
            decoded == ".." ||
            '/' in decoded ||
            '\\' in decoded ||
            '\u0000' in decoded
        ) {
            return null
        }
        decoded
    }
}

class WebDavSync(
    private val backupManager: BackupManager,
    private val context: Context,
    private val httpClient: HttpClient,
) {
    private fun getClient(config: WebDavConfig): WebDavClient {
        return WebDavClient(config, httpClient)
    }

    suspend fun testConnection(config: WebDavConfig) = withContext(Dispatchers.IO) {
        val client = getClient(config)
        // Test by listing the root directory
        client.propfind(depth = 0).getOrThrow()
        Log.i(TAG, "testConnection: Connection successful")
    }

    suspend fun backup(config: WebDavConfig) = withContext(Dispatchers.IO) {
        val file = prepareBackupFile(config)
        try {
            val client = getClient(config)

            // Ensure the backup directory exists
            client.ensureCollectionExists().getOrThrow()

            // Upload the backup file
            client.put(
                path = file.name,
                file = file,
                contentType = "application/zip"
            ).getOrThrow()

            Log.i(TAG, "backup: Uploaded ${file.name} (${file.length().fileSizeToString()})")
        } finally {
            file.delete()
        }
    }

    suspend fun listBackupFiles(config: WebDavConfig): List<WebDavBackupItem> = withContext(Dispatchers.IO) {
        val client = getClient(config)

        // Ensure the backup directory exists
        client.ensureCollectionExists().getOrThrow()

        val resources = client.list().getOrThrow()
        val collectionUrl = client.collectionUrl()

        resources
            .mapNotNull { resource ->
                if (resource.isCollection) return@mapNotNull null
                val relativePath = webDavResourcePathFromHref(resource.href, collectionUrl)
                    ?: return@mapNotNull null
                val fileName = relativePath.substringAfterLast('/')
                if (!fileName.startsWith("backup_") || !fileName.endsWith(".zip")) {
                    return@mapNotNull null
                }
                WebDavBackupItem(
                    href = resource.href,
                    displayName = resource.displayName.ifBlank { fileName },
                    path = relativePath,
                    size = resource.contentLength,
                    lastModified = resource.lastModified ?: Instant.EPOCH
                )
            }
            .sortedByDescending { it.lastModified }
    }

    suspend fun restore(config: WebDavConfig, item: WebDavBackupItem) = withContext(Dispatchers.IO) {
        val client = getClient(config)
        val backupFile = File.createTempFile("restore-", ".zip", context.cacheDir)

        try {
            // Download backup file directly to file to avoid OOM
            Log.i(TAG, "restore: Downloading ${item.displayName}")
            client.downloadToFile(resolveItemPath(client, item), backupFile).getOrThrow()

            Log.i(TAG, "restore: Downloaded ${backupFile.length().fileSizeToString()}")

            // Restore from backup file
            restoreFromBackupFile(backupFile, config)
        } finally {
            // Clean up temp file
            if (backupFile.exists()) {
                backupFile.delete()
                Log.i(TAG, "restore: Cleaned up temporary backup file")
            }
        }
    }

    suspend fun deleteBackupFile(config: WebDavConfig, item: WebDavBackupItem) = withContext(Dispatchers.IO) {
        val client = getClient(config)
        client.delete(resolveItemPath(client, item)).getOrThrow()
        Log.i(TAG, "deleteBackupFile: Deleted ${item.displayName}")
    }

    private fun resolveItemPath(client: WebDavClient, item: WebDavBackupItem): String {
        if (item.path.isNotBlank()) return item.path
        return webDavResourcePathFromHref(item.href, client.collectionUrl())
            ?: throw IllegalStateException("Invalid WebDAV resource href: ${item.href}")
    }

    suspend fun restoreFromLocalFile(file: File, config: WebDavConfig) {
        restoreFromBackupFile(file, config)
    }

    suspend fun prepareBackupFile(config: WebDavConfig): File = backupManager.createBackup(
        includeDatabase = WebDavConfig.BackupItem.DATABASE in config.items,
        includeFiles = WebDavConfig.BackupItem.FILES in config.items,
        includeSettings = WebDavConfig.BackupItem.SETTINGS in config.items,
    )

    private suspend fun restoreFromBackupFile(backupFile: File, config: WebDavConfig) = backupManager.stageRestore(
        archive = backupFile,
        includeDatabase = WebDavConfig.BackupItem.DATABASE in config.items,
        includeFiles = WebDavConfig.BackupItem.FILES in config.items,
        includeSettings = WebDavConfig.BackupItem.SETTINGS in config.items,
    )

}

data class WebDavBackupItem(
    val href: String,
    val displayName: String,
    val size: Long,
    val lastModified: Instant,
    val path: String = "",
)
