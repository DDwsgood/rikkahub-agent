package me.rerere.rikkahub.ui.pages.backup

import android.util.Log
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.datastore.BackupReminderConfig
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.WebDavConfig
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.saveUploadFromBytes
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.sync.importer.ChatboxImporter
import me.rerere.rikkahub.data.sync.importer.CherryStudioProviderImporter
import me.rerere.rikkahub.data.sync.s3.S3Config
import me.rerere.rikkahub.data.sync.webdav.WebDavBackupItem
import me.rerere.rikkahub.data.sync.webdav.WebDavSync
import me.rerere.rikkahub.data.sync.S3BackupItem
import me.rerere.rikkahub.data.sync.S3Sync
import me.rerere.rikkahub.utils.UiState
import me.rerere.rikkahub.utils.runSuspendCatching
import java.io.File

private const val TAG = "BackupVM"

class BackupVM(
    private val settingsStore: SettingsStore,
    private val webDavSync: WebDavSync,
    private val s3Sync: S3Sync,
    private val conversationRepository: ConversationRepository,
    private val filesManager: FilesManager,
) : ViewModel() {
    val settings = settingsStore.settingsFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = Settings.dummy()
    )

    val webDavBackupItems = MutableStateFlow<UiState<List<WebDavBackupItem>>>(UiState.Idle)
    val s3BackupItems = MutableStateFlow<UiState<List<S3BackupItem>>>(UiState.Idle)
    val localBackupItems = MutableStateFlow(WebDavConfig.BackupItem.entries.toList())
    val settingsLoadError = MutableStateFlow<String?>(null)

    init {
        viewModelScope.launch {
            val current = settingsStore.awaitLoadedSettingsResult().getOrElse { t ->
                settingsLoadError.value = "${t::class.simpleName}: ${t.message.orEmpty()}"
                return@launch
            }
            settingsLoadError.value = null
            if (current.webDavConfig.url.isNotBlank()) loadBackupFileItems()
            if (current.s3Config.endpoint.isNotBlank()) loadS3BackupFileItems()
        }
    }

    fun updateSettings(transform: (Settings) -> Settings): Job =
        viewModelScope.launch {
            settingsStore.update(transform)
        }

    fun updateWebDavConfig(newConfig: WebDavConfig): Job =
        viewModelScope.launch { applyWebDavConfig(settingsStore, newConfig) }

    fun updateWebDavConfig(transform: (WebDavConfig) -> WebDavConfig): Job =
        viewModelScope.launch {
            settingsStore.update { latest -> latest.copy(webDavConfig = transform(latest.webDavConfig)) }
        }

    fun updateS3Config(newConfig: S3Config): Job =
        viewModelScope.launch { applyS3Config(settingsStore, newConfig) }

    fun updateS3Config(transform: (S3Config) -> S3Config): Job =
        viewModelScope.launch {
            settingsStore.update { latest -> latest.copy(s3Config = transform(latest.s3Config)) }
        }

    fun updateBackupReminderConfig(transform: (BackupReminderConfig) -> BackupReminderConfig): Job =
        viewModelScope.launch {
            settingsStore.update { latest ->
                latest.copy(backupReminderConfig = transform(latest.backupReminderConfig))
            }
        }

    fun updateLocalBackupItems(items: List<WebDavConfig.BackupItem>) {
        localBackupItems.value = items
    }

    fun loadBackupFileItems() {
        viewModelScope.launch {
            val current = settingsStore.awaitLoadedSettingsResult().getOrElse { t ->
                settingsLoadError.value = "${t::class.simpleName}: ${t.message.orEmpty()}"
                webDavBackupItems.emit(UiState.Error(t))
                return@launch
            }
            settingsLoadError.value = null
            if (current.webDavConfig.url.isBlank()) {
                webDavBackupItems.emit(UiState.Idle)
                return@launch
            }
            runSuspendCatching {
                webDavBackupItems.emit(UiState.Loading)
                webDavBackupItems.emit(
                    value = UiState.Success(
                        data = webDavSync.listBackupFiles(
                            config = settings.value.webDavConfig
                        ).sortedByDescending { it.lastModified }
                    )
                )
            }.onFailure {
                webDavBackupItems.emit(UiState.Error(it))
            }
        }
    }

    suspend fun testWebDav() {
        webDavSync.testConnection(settings.value.webDavConfig)
    }

    suspend fun backup() {
        webDavSync.backup(settings.value.webDavConfig)
        recordBackupTime()
    }

    suspend fun restore(item: WebDavBackupItem) {
        webDavSync.restore(config = settings.value.webDavConfig, item = item)
    }

    suspend fun deleteWebDavBackupFile(item: WebDavBackupItem) {
        webDavSync.deleteBackupFile(settings.value.webDavConfig, item)
    }

    suspend fun exportToFile(): File = exportBackupFileWithCleanup(
        prepare = {
            webDavSync.prepareBackupFile(
                settings.value.webDavConfig.copy(items = localBackupItems.value)
            )
        },
        recordBackupTime = { recordBackupTime() },
    )

    suspend fun restoreFromLocalFile(file: File) {
        webDavSync.restoreFromLocalFile(
            file,
            settings.value.webDavConfig.copy(items = localBackupItems.value),
        )
    }

    suspend fun restoreFromChatBox(file: File): ChatboxRestoreResult = withContext(Dispatchers.IO) {
        val currentSettings = settings.value
        var importedConversations = 0
        var skippedExistingConversations = 0
        val result = ChatboxImporter.importStreaming(
            file = file,
            assistantId = me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID,
            providers = currentSettings.providers,
            shouldImportConversation = { conversationId ->
                val exists = conversationRepository.existsConversationById(conversationId)
                if (exists) skippedExistingConversations++
                !exists
            },
            saveImage = { resource ->
                val entity = filesManager.saveUploadFromBytes(
                    bytes = resource.bytes,
                    displayName = resource.fileName,
                    mimeType = resource.mimeType,
                )
                filesManager.getFile(entity).toUri().toString()
            },
            onConversation = { conversation ->
                conversationRepository.insertConversation(conversation)
                importedConversations++
            }
        )

        settingsStore.update { latestSettings ->
            latestSettings.copy(
                providers = result.providers + latestSettings.providers.filterNot { existing ->
                    result.providers.any { imported -> imported.id == existing.id }
                },
            )
        }

        Log.i(
            TAG,
            "restoreFromChatBox: import ${result.providers.size} providers, " +
                "$importedConversations conversations, skip $skippedExistingConversations existing, " +
                "import ${result.importedImageParts} images, drop ${result.skippedImageParts} images, " +
                "skip ${result.skippedForkMessages} fork messages and ${result.skippedSessions} sessions"
        )
        ChatboxRestoreResult(
            importedProviders = result.providers.size,
            importedConversations = importedConversations,
            skippedExistingConversations = skippedExistingConversations,
            importedImageParts = result.importedImageParts,
            skippedImageParts = result.skippedImageParts,
            skippedEmptyMessages = result.skippedEmptyMessages,
            skippedForkMessages = result.skippedForkMessages,
            skippedSessions = result.skippedSessions,
        )
    }

    suspend fun restoreFromCherryStudio(file: File) = withContext(Dispatchers.IO) {
        val importProviders = CherryStudioProviderImporter.importProviders(file)

        if (importProviders.isEmpty()) {
            throw IllegalArgumentException("No importable providers found in Cherry Studio backup")
        }

        settingsStore.update { latest ->
            val existingIds = latest.providers.mapTo(HashSet()) { it.id }
            val newProviders = importProviders.filterNot { it.id in existingIds }
            latest.copy(
                providers = newProviders + latest.providers,
            )
        }
    }

    // S3 Backup methods
    fun loadS3BackupFileItems() {
        viewModelScope.launch {
            val current = settingsStore.awaitLoadedSettingsResult().getOrElse { t ->
                settingsLoadError.value = "${t::class.simpleName}: ${t.message.orEmpty()}"
                s3BackupItems.emit(UiState.Error(t))
                return@launch
            }
            settingsLoadError.value = null
            if (current.s3Config.endpoint.isBlank()) {
                s3BackupItems.emit(UiState.Idle)
                return@launch
            }
            runSuspendCatching {
                s3BackupItems.emit(UiState.Loading)
                s3BackupItems.emit(
                    value = UiState.Success(
                        data = s3Sync.listBackupFiles(
                            config = settings.value.s3Config
                        )
                    )
                )
            }.onFailure {
                s3BackupItems.emit(UiState.Error(it))
            }
        }
    }

    suspend fun testS3() {
        s3Sync.testS3(settings.value.s3Config)
    }

    suspend fun backupToS3() {
        s3Sync.backupToS3(settings.value.s3Config)
        recordBackupTime()
    }

    suspend fun restoreFromS3(item: S3BackupItem) {
        s3Sync.restoreFromS3(config = settings.value.s3Config, item = item)
    }

    suspend fun deleteS3BackupFile(item: S3BackupItem) {
        s3Sync.deleteS3BackupFile(settings.value.s3Config, item)
    }

    private suspend fun recordBackupTime() {
        settingsStore.update { settings ->
            settings.copy(
                backupReminderConfig = settings.backupReminderConfig.copy(
                    lastBackupTime = System.currentTimeMillis()
                )
            )
        }
    }

    companion object {
        /**
         * Creates the export archive, updates the reminder timestamp, and removes the archive if
         * timestamp recording fails or is cancelled before the caller can take ownership.
         */
        internal suspend fun exportBackupFileWithCleanup(
            prepare: suspend () -> File,
            recordBackupTime: suspend () -> Unit,
        ): File {
            val file = prepare()
            try {
                recordBackupTime()
            } catch (t: Throwable) {
                withContext(NonCancellable) {
                    withContext(Dispatchers.IO) {
                        runCatching { file.delete() }
                    }
                }
                throw t
            }
            return file
        }

        internal suspend fun applyWebDavConfig(
            settingsStore: SettingsStore,
            newConfig: WebDavConfig,
        ) {
            settingsStore.update { latest -> latest.copy(webDavConfig = newConfig) }
        }

        internal suspend fun applyS3Config(
            settingsStore: SettingsStore,
            newConfig: S3Config,
        ) {
            settingsStore.update { latest -> latest.copy(s3Config = newConfig) }
        }

        internal suspend fun applyBackupReminderConfig(
            settingsStore: SettingsStore,
            newConfig: BackupReminderConfig,
        ) {
            settingsStore.update { latest -> latest.copy(backupReminderConfig = newConfig) }
        }
    }
}

data class ChatboxRestoreResult(
    val importedProviders: Int,
    val importedConversations: Int,
    val skippedExistingConversations: Int,
    val importedImageParts: Int,
    val skippedImageParts: Int,
    val skippedEmptyMessages: Int,
    val skippedForkMessages: Int,
    val skippedSessions: Int,
)
