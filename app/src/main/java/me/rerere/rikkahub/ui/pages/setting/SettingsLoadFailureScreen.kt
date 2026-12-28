package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.SettingsLoadState
import me.rerere.rikkahub.data.datastore.SettingsStore
import org.koin.compose.koinInject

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
    var working by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    Scaffold { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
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
            errorMessage?.let { message ->
                Text(
                    text = stringResource(R.string.settings_load_recovery_failed, message),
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
                        scope.launch {
                            val result = if (state.corrupted) {
                                settingsStore.recoverCorruptedSettings()
                            } else {
                                settingsStore.retryLoadingSettings()
                            }
                            result.onFailure { t ->
                                errorMessage = "${t::class.simpleName}: ${t.message.orEmpty()}"
                            }
                            working = false
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        stringResource(
                            if (state.corrupted) R.string.settings_load_recover
                            else R.string.settings_load_retry
                        )
                    )
                }
            }
        }
    }
}
