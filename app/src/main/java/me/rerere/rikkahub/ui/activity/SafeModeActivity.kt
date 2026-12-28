package me.rerere.rikkahub.ui.activity

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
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
import me.rerere.rikkahub.data.sync.BackupManager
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
                var statusMessage by remember { mutableStateOf<String?>(null) }
                var pendingClearKey by remember { mutableStateOf<String?>(null) }
                var clearing by remember { mutableStateOf(false) }
                var resettingSettings by remember { mutableStateOf(false) }
                var disablingPacks by remember { mutableStateOf(false) }
                var exporting by remember { mutableStateOf(false) }
                var importing by remember { mutableStateOf(false) }
                var showImportConfirm by remember { mutableStateOf(false) }
                var showResetSettingsConfirm by remember { mutableStateOf(false) }
                var restoreStaged by remember { mutableStateOf(false) }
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
                            val includedSettings = withContext(Dispatchers.IO) {
                                val loaded = settingsStore.settingsLoadState.value is SettingsLoadState.Loaded
                                val oversized = loaded && settingsStore
                                    .largeStoredFieldsFlow(SettingsStore.LARGE_SETTINGS_FIELD_MIN_CHARS)
                                    .first()
                                    .isNotEmpty()
                                val includeSettings = loaded && !oversized
                                val archive = backupManager.createBackup(
                                    includeDatabase = true,
                                    includeFiles = true,
                                    includeSettings = includeSettings,
                                )
                                try {
                                    SafeModeRecovery.copyFileToUri(context, archive, uri)
                                } finally {
                                    archive.delete()
                                }
                                includeSettings
                            }
                            statusMessage = context.getString(
                                if (includedSettings) R.string.safe_mode_export_success
                                else R.string.safe_mode_export_without_settings
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            Log.e(TAG, "Failed to export backup", t)
                            statusMessage = context.getString(
                                R.string.safe_mode_backup_export_failed,
                                t.message ?: t::class.java.simpleName,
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
                            withContext(Dispatchers.IO) {
                                SafeModeRecovery.exportDatabaseToUri(context, uri)
                            }
                            statusMessage = context.getString(R.string.safe_mode_database_export_success)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            Log.e(TAG, "Failed to export database", t)
                            statusMessage = context.getString(
                                R.string.safe_mode_database_export_failed,
                                t.message ?: t::class.java.simpleName,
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
                            Log.e(TAG, "Failed to export settings file", t)
                            statusMessage = context.getString(
                                R.string.safe_mode_settings_export_failed,
                                t.message ?: t::class.java.simpleName,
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
                        var temp: File? = null
                        try {
                            val importedFile = withContext(Dispatchers.IO) {
                                val file = File.createTempFile("safe_mode_import_", ".tmp", context.cacheDir)
                                try {
                                    val input = context.contentResolver.openInputStream(uri)
                                        ?: error(context.getString(R.string.safe_mode_import_open_failed))
                                    input.use { source ->
                                        file.outputStream().use { output ->
                                            source.copyTo(output)
                                            output.fd.sync()
                                        }
                                    }
                                    file
                                } catch (t: Throwable) {
                                    file.delete()
                                    throw t
                                }
                            }
                            temp = importedFile
                            withContext(Dispatchers.IO) {
                                SafeModeRecovery.stageImportedFile(backupManager, importedFile)
                            }
                            statusMessage = context.getString(R.string.backup_page_restore_success)
                            restoreStaged = true
                        } catch (e: CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            Log.e(TAG, "Failed to import backup or database", t)
                            statusMessage = context.getString(
                                R.string.safe_mode_import_failed,
                                t.message ?: t::class.java.simpleName,
                            )
                        } finally {
                            temp?.delete()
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
                                        Log.e(TAG, "Failed to disable capability packs", t)
                                        statusMessage = context.getString(
                                            R.string.safe_mode_disable_packs_failed,
                                            t.message ?: t::class.java.simpleName,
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
                                            Log.e(TAG, "Failed to reset corrupted settings", t)
                                            statusMessage = context.getString(
                                                R.string.safe_mode_reset_settings_failed,
                                                t.message ?: t::class.java.simpleName,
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
                                            Log.e(TAG, "Failed to clear oversized settings field", t)
                                            statusMessage = context.getString(
                                                R.string.safe_mode_clear_failed,
                                                t.message ?: t::class.java.simpleName,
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

private fun storedFieldLabel(context: Context, key: String): String = when (key) {
    SettingsStore.LOREBOOKS.name -> context.getString(R.string.prompt_page_lorebook_tab)
    SettingsStore.ASSISTANTS.name -> context.getString(R.string.safe_mode_field_assistants)
    SettingsStore.PROVIDERS.name -> context.getString(R.string.setting_page_providers)
    else -> key
}
