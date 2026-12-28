package me.rerere.rikkahub.ui.activity

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.R
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.data.datastore.SettingsLoadState
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.sync.BackupDatabaseUnavailableException
import me.rerere.rikkahub.data.sync.BackupManager
import me.rerere.rikkahub.data.sync.BackupZipLimits
import me.rerere.rikkahub.data.sync.RecoveryCodeException
import me.rerere.rikkahub.data.sync.RecoveryErrors
import me.rerere.rikkahub.data.sync.SafeModeRecovery
import me.rerere.rikkahub.ui.pages.backup.components.BackupDialog
import me.rerere.rikkahub.ui.theme.RikkahubTheme
import me.rerere.rikkahub.utils.CrashHandler
import org.koin.android.ext.android.inject
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

private const val TAG = "SafeModeActivity"
private val TIMESTAMP_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")

class SafeModeActivity : ComponentActivity() {
    private val settingsStore by inject<SettingsStore>()
    private val backupManager by inject<BackupManager>()

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val stackTrace = CrashHandler.getStackTrace(this)
        CrashHandler.clearCrashed(this)
        enableEdgeToEdge()
        setContent {
            RikkahubTheme {
                val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
                val loadState by settingsStore.settingsLoadState.collectAsStateWithLifecycle()
                val largeFields by remember {
                    settingsStore.largeStoredFieldsFlow(SettingsStore.LARGE_SETTINGS_FIELD_MIN_CHARS)
                }.collectAsStateWithLifecycle(initialValue = emptyList<Pair<String, Int>>())
                val scope = rememberCoroutineScope()
                val context = LocalContext.current
                var statusMessage by rememberSaveable { mutableStateOf<String?>(null) }
                var pendingClearKey by remember { mutableStateOf<String?>(null) }
                var clearing by remember { mutableStateOf(false) }
                var resettingSettings by remember { mutableStateOf(false) }
                var disablingPacks by remember { mutableStateOf(false) }
                var exporting by remember { mutableStateOf(false) }
                var importing by remember { mutableStateOf(false) }
                var showImportConfirm by remember { mutableStateOf(false) }
                var showResetSettingsConfirm by remember { mutableStateOf(false) }
                var restoreStaged by rememberSaveable {
                    mutableStateOf(BackupManager.hasPendingRestore(context))
                }
                val busy = exporting || importing || clearing || resettingSettings || disablingPacks
                val corruptedSettings = (loadState as? SettingsLoadState.Failed)?.corrupted == true

                val exportLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.CreateDocument("application/zip")
                ) { uri ->
                    if (uri == null) return@rememberLauncherForActivityResult
                    exporting = true
                    statusMessage = context.getString(R.string.backup_page_exporting)
                    scope.launch {
                        try {
                            val (databaseIncluded, includedSettings) = withContext(Dispatchers.IO) {
                                val loaded = settingsStore.settingsLoadState.value is SettingsLoadState.Loaded
                                val oversized = loaded && settingsStore
                                    .largeStoredFieldsFlow(SettingsStore.LARGE_SETTINGS_FIELD_MIN_CHARS)
                                    .first()
                                    .isNotEmpty()
                                val includeSettings = loaded && !oversized
                                var databaseIncluded = true
                                val archive = try {
                                    backupManager.createBackup(
                                        includeDatabase = true,
                                        includeFiles = true,
                                        includeSettings = includeSettings,
                                    )
                                } catch (_: BackupDatabaseUnavailableException) {
                                    databaseIncluded = false
                                    backupManager.createBackup(
                                        includeDatabase = false,
                                        includeFiles = true,
                                        includeSettings = includeSettings,
                                    )
                                }
                                try {
                                    SafeModeRecovery.copyFileToUri(context, archive, uri)
                                } finally {
                                    archive.delete()
                                }
                                databaseIncluded to includeSettings
                            }
                            statusMessage = context.getString(
                                when {
                                    databaseIncluded && includedSettings -> R.string.safe_mode_export_success
                                    databaseIncluded -> R.string.safe_mode_export_without_settings
                                    includedSettings -> R.string.safe_mode_export_without_database
                                    else -> R.string.safe_mode_export_without_database_and_settings
                                }
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            RecoveryErrors.logFailure(TAG, "export_full_backup", t)
                            statusMessage = context.getString(
                                R.string.safe_mode_backup_export_failed,
                                recoveryReasonText(context, t),
                            )
                        } finally {
                            exporting = false
                        }
                    }
                }

                val exportDatabaseLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.CreateDocument("application/zip")
                ) { uri ->
                    if (uri == null) return@rememberLauncherForActivityResult
                    exporting = true
                    statusMessage = context.getString(R.string.backup_page_exporting)
                    scope.launch {
                        try {
                            val restorableByApp = withContext(Dispatchers.IO) {
                                SafeModeRecovery.exportDatabaseToUri(context, uri)
                            }
                            statusMessage = if (restorableByApp) {
                                context.getString(R.string.safe_mode_database_export_success)
                            } else {
                                context.getString(
                                    R.string.safe_mode_database_export_too_large,
                                    (BackupZipLimits.DEFAULT_MAX_ENTRY_BYTES / (1024L * 1024L)).toInt(),
                                )
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            RecoveryErrors.logFailure(TAG, "export_database", t)
                            statusMessage = context.getString(
                                R.string.safe_mode_database_export_failed,
                                recoveryReasonText(context, t),
                            )
                        } finally {
                            exporting = false
                        }
                    }
                }

                val exportSettingsLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.CreateDocument("application/octet-stream")
                ) { uri ->
                    if (uri == null) return@rememberLauncherForActivityResult
                    exporting = true
                    statusMessage = context.getString(R.string.backup_page_exporting)
                    scope.launch {
                        try {
                            SafeModeRecovery.exportRawSettingsToUri(context, uri)
                            statusMessage = context.getString(R.string.safe_mode_settings_export_success)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            RecoveryErrors.logFailure(TAG, "export_settings", t)
                            statusMessage = context.getString(
                                R.string.safe_mode_settings_export_failed,
                                recoveryReasonText(context, t),
                            )
                        } finally {
                            exporting = false
                        }
                    }
                }

                val importLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.OpenDocument()
                ) { uri ->
                    if (uri == null) return@rememberLauncherForActivityResult
                    importing = true
                    statusMessage = context.getString(R.string.backup_page_importing)
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                val input = context.contentResolver.openInputStream(uri)
                                    ?: throw RecoveryCodeException("import_open_failed")
                                var importedFile: File? = null
                                try {
                                    input.use { source ->
                                        importedFile = SafeModeRecovery.copyImportStreamToTempFile(
                                            source = source,
                                            directory = context.cacheDir,
                                        )
                                    }
                                    val file = importedFile
                                        ?: throw IllegalStateException("Import copy did not produce a file")
                                    SafeModeRecovery.stageImportedFile(backupManager, file)
                                } finally {
                                    importedFile?.delete()
                                }
                            }
                            statusMessage = context.getString(R.string.backup_page_restore_success)
                            restoreStaged = true
                        } catch (e: CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            RecoveryErrors.logFailure(TAG, "import_backup", t)
                            statusMessage = context.getString(
                                R.string.safe_mode_import_failed,
                                recoveryReasonText(context, t),
                            )
                        } finally {
                            importing = false
                        }
                    }
                }

                Scaffold(
                    modifier = Modifier.fillMaxSize(),
                    topBar = {
                        TopAppBar(title = { Text(stringResource(R.string.safe_mode_title)) })
                    }
                ) { innerPadding ->
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding)
                            .padding(16.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(text = settings.botName, style = MaterialTheme.typography.bodyLarge)
                        Button(
                            onClick = {
                                disablingPacks = true
                                statusMessage = null
                                scope.launch {
                                    try {
                                        settingsStore.update {
                                            it.copy(
                                                assistantId = me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID,
                                                enabledCapabilityPacks = emptySet(),
                                            )
                                        }
                                        startActivity(Intent(this@SafeModeActivity, RouteActivity::class.java))
                                        finish()
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (t: Throwable) {
                                        RecoveryErrors.logFailure(TAG, "disable_capability_packs", t)
                                        statusMessage = context.getString(
                                            R.string.safe_mode_disable_packs_failed,
                                            recoveryReasonText(context, t),
                                        )
                                    } finally {
                                        disablingPacks = false
                                    }
                                }
                            },
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(stringResource(R.string.safe_mode_disable_packs))
                        }

                        OutlinedButton(
                            onClick = {
                                startActivity(Intent(this@SafeModeActivity, RouteActivity::class.java))
                                finish()
                            },
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(stringResource(R.string.safe_mode_enter_app))
                        }

                        Text(
                            text = stringResource(R.string.safe_mode_data_recovery_title),
                            style = MaterialTheme.typography.titleSmall,
                        )

                        OutlinedButton(
                            onClick = {
                                val timestamp = LocalDateTime.now().format(TIMESTAMP_FORMAT)
                                exportLauncher.launch("rikkahub_backup_$timestamp.zip")
                            },
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(stringResource(R.string.safe_mode_export_backup))
                        }

                        OutlinedButton(
                            onClick = { showImportConfirm = true },
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(stringResource(R.string.safe_mode_import_backup))
                        }

                        OutlinedButton(
                            onClick = {
                                val timestamp = LocalDateTime.now().format(TIMESTAMP_FORMAT)
                                exportDatabaseLauncher.launch("rikkahub_database_$timestamp.zip")
                            },
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(stringResource(R.string.safe_mode_export_database))
                        }

                        OutlinedButton(
                            onClick = {
                                val timestamp = LocalDateTime.now().format(TIMESTAMP_FORMAT)
                                exportSettingsLauncher.launch("rikkahub_settings_$timestamp.preferences_pb")
                            },
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(stringResource(R.string.safe_mode_export_settings))
                        }

                        Text(
                            text = stringResource(R.string.safe_mode_export_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )

                        statusMessage?.let { message ->
                            Text(
                                text = message,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }

                        if (largeFields.isNotEmpty()) {
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                                ),
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.safe_mode_oversized_title),
                                        style = MaterialTheme.typography.titleSmall,
                                    )
                                    Text(
                                        text = stringResource(
                                            R.string.safe_mode_oversized_desc,
                                            SettingsStore.LARGE_SETTINGS_FIELD_MIN_CHARS,
                                        ),
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    largeFields.forEach { (key, chars) ->
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = storedFieldLabel(context, key),
                                                    style = MaterialTheme.typography.bodyMedium,
                                                )
                                                Text(
                                                    text = stringResource(R.string.safe_mode_field_chars, chars),
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }
                                            FilledTonalButton(
                                                onClick = { pendingClearKey = key },
                                                enabled = !busy,
                                            ) {
                                                Text(stringResource(R.string.safe_mode_clear))
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        if (corruptedSettings) {
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.errorContainer,
                                ),
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.safe_mode_settings_corrupted_title),
                                        style = MaterialTheme.typography.titleSmall,
                                    )
                                    Text(
                                        text = stringResource(R.string.safe_mode_settings_corrupted_desc),
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    OutlinedButton(
                                        onClick = { showResetSettingsConfirm = true },
                                        enabled = !busy,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text(stringResource(R.string.safe_mode_reset_settings))
                                    }
                                }
                            }
                        }

                        if (stackTrace != null) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = stringResource(R.string.safe_mode_crash_report),
                                    style = MaterialTheme.typography.titleSmall,
                                )
                                OutlinedButton(
                                    onClick = {
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                        cm.setPrimaryClip(ClipData.newPlainText("crash", stackTrace))
                                    }
                                ) {
                                    Text(stringResource(R.string.safe_mode_copy))
                                }
                            }
                            Text(
                                text = stringResource(R.string.safe_mode_report_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.surfaceVariant
                                )
                            ) {
                                val vScroll = rememberScrollState()
                                val hScroll = rememberScrollState()
                                Text(
                                    text = stackTrace,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = 240.dp)
                                        .verticalScroll(vScroll)
                                        .horizontalScroll(hScroll)
                                        .padding(12.dp),
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                )
                            }
                        }
                    }
                }

                if (showImportConfirm) {
                    AlertDialog(
                        onDismissRequest = { showImportConfirm = false },
                        title = { Text(stringResource(R.string.safe_mode_import_backup)) },
                        text = { Text(stringResource(R.string.safe_mode_import_confirm)) },
                        confirmButton = {
                            TextButton(
                                onClick = {
                                    showImportConfirm = false
                                    importLauncher.launch(arrayOf("*/*"))
                                }
                            ) {
                                Text(stringResource(R.string.confirm))
                            }
                        },
                        dismissButton = {
                            TextButton(onClick = { showImportConfirm = false }) {
                                Text(stringResource(R.string.cancel))
                            }
                        },
                    )
                }

                if (showResetSettingsConfirm) {
                    AlertDialog(
                        onDismissRequest = { showResetSettingsConfirm = false },
                        title = { Text(stringResource(R.string.safe_mode_reset_settings_title)) },
                        text = { Text(stringResource(R.string.safe_mode_reset_settings_confirm)) },
                        confirmButton = {
                            TextButton(
                                onClick = {
                                    showResetSettingsConfirm = false
                                    resettingSettings = true
                                    statusMessage = null
                                    scope.launch {
                                        try {
                                            settingsStore.recoverCorruptedSettings().getOrThrow()
                                            statusMessage = context.getString(R.string.safe_mode_reset_settings_success)
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (t: Throwable) {
                                            RecoveryErrors.logFailure(TAG, "reset_corrupted_settings", t)
                                            statusMessage = context.getString(
                                                R.string.safe_mode_reset_settings_failed,
                                                recoveryReasonText(context, t),
                                            )
                                        } finally {
                                            resettingSettings = false
                                        }
                                    }
                                }
                            ) {
                                Text(stringResource(R.string.safe_mode_reset_settings), color = MaterialTheme.colorScheme.error)
                            }
                        },
                        dismissButton = {
                            TextButton(onClick = { showResetSettingsConfirm = false }) {
                                Text(stringResource(R.string.cancel))
                            }
                        },
                    )
                }

                pendingClearKey?.let { key ->
                    AlertDialog(
                        onDismissRequest = { if (!clearing) pendingClearKey = null },
                        title = {
                            Text(
                                stringResource(
                                    R.string.safe_mode_clear_title,
                                    storedFieldLabel(context, key),
                                )
                            )
                        },
                        text = { Text(stringResource(R.string.safe_mode_clear_confirm)) },
                        confirmButton = {
                            TextButton(
                                onClick = {
                                    pendingClearKey = null
                                    clearing = true
                                    statusMessage = null
                                    scope.launch {
                                        try {
                                            settingsStore.resetStoredField(key)
                                            statusMessage = context.getString(
                                                R.string.safe_mode_clear_success,
                                                storedFieldLabel(context, key),
                                            )
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (t: Throwable) {
                                            RecoveryErrors.logFailure(TAG, "clear_oversized_field", t)
                                            statusMessage = context.getString(
                                                R.string.safe_mode_clear_failed,
                                                recoveryReasonText(context, t),
                                            )
                                        } finally {
                                            clearing = false
                                        }
                                    }
                                }
                            ) {
                                Text(stringResource(R.string.safe_mode_clear), color = MaterialTheme.colorScheme.error)
                            }
                        },
                        dismissButton = {
                            TextButton(
                                onClick = { pendingClearKey = null },
                                enabled = !clearing,
                            ) {
                                Text(stringResource(R.string.cancel))
                            }
                        },
                    )
                }

                if (restoreStaged) {
                    BackupDialog()
                }
            }
        }
    }
}

private fun recoveryReasonText(context: Context, t: Throwable): String =
    RecoveryErrors.localizedReason(context, t)

private fun storedFieldLabel(context: Context, key: String): String = when (key) {
    SettingsStore.LOREBOOKS.name -> context.getString(R.string.prompt_page_lorebook_tab)
    SettingsStore.ASSISTANTS.name -> context.getString(R.string.safe_mode_field_assistants)
    SettingsStore.PROVIDERS.name -> context.getString(R.string.setting_page_providers)
    SettingsStore.BOT_NAME.name -> context.getString(R.string.safe_mode_field_bot_name)
    SettingsStore.BOT_SOUL_PROMPT.name -> context.getString(R.string.safe_mode_field_bot_soul_prompt)
    SettingsStore.TITLE_PROMPT.name -> context.getString(R.string.safe_mode_field_title_prompt)
    SettingsStore.TRANSLATION_PROMPT.name -> context.getString(R.string.safe_mode_field_translation_prompt)
    SettingsStore.SUGGESTION_PROMPT.name -> context.getString(R.string.safe_mode_field_suggestion_prompt)
    SettingsStore.OCR_PROMPT.name -> context.getString(R.string.safe_mode_field_ocr_prompt)
    SettingsStore.COMPRESS_PROMPT.name -> context.getString(R.string.safe_mode_field_compress_prompt)
    SettingsStore.CONTEXT_ARCHIVE.name -> context.getString(R.string.safe_mode_field_context_archive)
    SettingsStore.MCP_SERVERS.name -> context.getString(R.string.safe_mode_field_mcp_servers)
    SettingsStore.MODE_INJECTIONS.name -> context.getString(R.string.safe_mode_field_mode_injections)
    SettingsStore.QUICK_MESSAGES.name -> context.getString(R.string.safe_mode_field_quick_messages)
    SettingsStore.SEARCH_SERVICES.name -> context.getString(R.string.safe_mode_field_search_services)
    SettingsStore.TTS_PROVIDERS.name -> context.getString(R.string.safe_mode_field_tts_providers)
    SettingsStore.ASR_PROVIDERS.name -> context.getString(R.string.safe_mode_field_asr_providers)
    SettingsStore.SUB_AGENTS.name -> context.getString(R.string.safe_mode_field_sub_agents)
    SettingsStore.CUSTOM_THEMES.name -> context.getString(R.string.safe_mode_field_custom_themes)
    SettingsStore.ENABLED_CAPABILITY_PACKS.name ->
        context.getString(R.string.safe_mode_field_enabled_capability_packs)
    SettingsStore.THEME_ID.name -> context.getString(R.string.safe_mode_field_theme_id)
    SettingsStore.DISPLAY_SETTING.name -> context.getString(R.string.safe_mode_field_display_setting)
    SettingsStore.NETWORK_SETTING.name -> context.getString(R.string.safe_mode_field_network_setting)
    SettingsStore.FAVORITE_MODELS.name -> context.getString(R.string.safe_mode_field_favorite_models)
    SettingsStore.SELECT_MODEL.name -> context.getString(R.string.safe_mode_field_chat_model)
    SettingsStore.FAST_MODEL.name -> context.getString(R.string.safe_mode_field_fast_model)
    SettingsStore.DEEP_MODEL.name -> context.getString(R.string.safe_mode_field_deep_model)
    SettingsStore.FAST_MODEL_REASONING_LEVEL.name ->
        context.getString(R.string.safe_mode_field_fast_model_reasoning_level)
    SettingsStore.DEEP_MODEL_REASONING_LEVEL.name ->
        context.getString(R.string.safe_mode_field_deep_model_reasoning_level)
    SettingsStore.DEFAULT_CHAT_REASONING.name ->
        context.getString(R.string.safe_mode_field_default_chat_reasoning)
    SettingsStore.MODEL_REASONING_LEVELS.name ->
        context.getString(R.string.safe_mode_field_model_reasoning_levels)
    SettingsStore.RECENT_CHAT_MODELS.name -> context.getString(R.string.safe_mode_field_recent_chat_models)
    SettingsStore.TRANSLATE_MODEL.name -> context.getString(R.string.safe_mode_field_translate_model)
    SettingsStore.SUGGESTION_MODEL.name -> context.getString(R.string.safe_mode_field_suggestion_model)
    SettingsStore.LEGACY_APPROVAL_DECISION_MODEL.name ->
        context.getString(R.string.safe_mode_field_approval_decision_model)
    SettingsStore.IMAGE_GENERATION_MODEL.name ->
        context.getString(R.string.safe_mode_field_image_generation_model)
    SettingsStore.OCR_MODEL.name -> context.getString(R.string.safe_mode_field_ocr_model)
    SettingsStore.COMPRESS_MODEL.name -> context.getString(R.string.safe_mode_field_compress_model)
    SettingsStore.AUTO_COMPACTION_THRESHOLD_MODE.name ->
        context.getString(R.string.safe_mode_field_auto_compaction_threshold_mode)
    SettingsStore.DELETED_BUILTIN_PROVIDER_IDS.name ->
        context.getString(R.string.safe_mode_field_deleted_builtin_provider_ids)
    SettingsStore.DELETED_BUNDLED_SKILLS.name ->
        context.getString(R.string.safe_mode_field_deleted_bundled_skills)
    SettingsStore.AUTO_ENABLED_DEFAULT_SKILLS.name ->
        context.getString(R.string.safe_mode_field_auto_enabled_default_skills)
    SettingsStore.SELECT_ASSISTANT.name -> context.getString(R.string.safe_mode_field_select_assistant)
    SettingsStore.ASSISTANT_TAGS.name -> context.getString(R.string.safe_mode_field_assistant_tags)
    SettingsStore.SEARCH_COMMON.name -> context.getString(R.string.safe_mode_field_search_common)
    SettingsStore.WEBDAV_CONFIG.name -> context.getString(R.string.safe_mode_field_webdav_config)
    SettingsStore.S3_CONFIG.name -> context.getString(R.string.safe_mode_field_s3_config)
    SettingsStore.SELECTED_TTS_PROVIDER.name ->
        context.getString(R.string.safe_mode_field_selected_tts_provider)
    SettingsStore.SELECTED_ASR_PROVIDER.name ->
        context.getString(R.string.safe_mode_field_selected_asr_provider)
    SettingsStore.WEB_SERVER_ACCESS_PASSWORD.name ->
        context.getString(R.string.safe_mode_field_web_server_access_password)
    SettingsStore.AI_LOG_LEVEL.name -> context.getString(R.string.safe_mode_field_ai_log_level)
    SettingsStore.BACKUP_REMINDER_CONFIG.name ->
        context.getString(R.string.safe_mode_field_backup_reminder_config)
    SettingsStore.INITIAL_EXPOSED_TOOLS.name ->
        context.getString(R.string.safe_mode_field_initial_exposed_tools)
    else -> key
}
