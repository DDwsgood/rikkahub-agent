package me.rerere.rikkahub.ui.pages.setting

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.SettingsLoadState
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.sync.RecoveryErrors
import me.rerere.rikkahub.data.sync.SafeModeRecovery
import me.rerere.rikkahub.ui.activity.SafeModeActivity
import org.koin.compose.koinInject
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * Blocking, explicit recovery entry shown only when settings terminally failed to load.
 * Normal cold start (Loading) and normal Loaded settings never reach this screen.
 */
@Composable
fun SettingsLoadFailureScreen(
    state: SettingsLoadState.Failed,
    settingsStore: SettingsStore = koinInject(),
    recoveryScope: CoroutineScope? = null,
) {
    val localScope = rememberCoroutineScope()
    val scope = recoveryScope ?: localScope
    val context = LocalContext.current
    var working by remember { mutableStateOf(false) }
    var exporting by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var infoMessage by remember { mutableStateOf<String?>(null) }
    val exportSettingsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        exporting = true
        errorMessage = null
        infoMessage = null
        scope.launch {
            try {
                SafeModeRecovery.exportRawSettingsToUri(context, uri)
                infoMessage = context.getString(R.string.safe_mode_settings_export_success)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                RecoveryErrors.logFailure("SettingsLoadFailureScreen", "export_settings", t)
                errorMessage = context.getString(
                    R.string.safe_mode_settings_export_failed,
                    RecoveryErrors.localizedReason(context, t),
                )
            } finally {
                exporting = false
            }
        }
    }
    val errorScrollState = rememberScrollState()

    Scaffold { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = stringResource(R.string.settings_load_failed_title),
                style = MaterialTheme.typography.headlineSmall,
            )
            Text(
                text = stringResource(
                    if (state.corrupted) R.string.settings_load_failed_corrupted
                    else R.string.settings_load_failed_retryable
                ),
                style = MaterialTheme.typography.bodyMedium,
            )
            infoMessage?.let { message ->
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            errorMessage?.let { message ->
                Text(
                    text = stringResource(R.string.settings_load_recovery_failed, message),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 160.dp)
                        .verticalScroll(errorScrollState),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (working) {
                CircularProgressIndicator()
                Text(
                    text = stringResource(R.string.settings_load_working),
                    style = MaterialTheme.typography.bodySmall,
                )
            } else {
                Button(
                    onClick = {
                        working = true
                        errorMessage = null
                        infoMessage = null
                        scope.launch {
                            val result = if (state.corrupted) {
                                settingsStore.recoverCorruptedSettings()
                            } else {
                                settingsStore.retryLoadingSettings()
                            }
                            result.onFailure { t ->
                                RecoveryErrors.logFailure("SettingsLoadFailureScreen", "recover_settings", t)
                                errorMessage = RecoveryErrors.localizedReason(context, t)
                            }
                            working = false
                        }
                    },
                    enabled = !exporting,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        stringResource(
                            if (state.corrupted) R.string.settings_load_recover
                            else R.string.settings_load_retry
                        )
                    )
                }
                OutlinedButton(
                    onClick = {
                        val timestamp = LocalDateTime.now()
                            .format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
                        exportSettingsLauncher.launch("rikkahub_settings_$timestamp.preferences_pb")
                    },
                    enabled = !exporting,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        stringResource(
                            if (exporting) R.string.backup_page_exporting
                            else R.string.settings_load_export_settings
                        )
                    )
                }
                OutlinedButton(
                    onClick = {
                        context.startActivity(Intent(context, SafeModeActivity::class.java))
                    },
                    enabled = !exporting,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.settings_load_open_safe_mode))
                }
            }
        }
    }
}
