package me.rerere.rikkahub.ui.pages.setting.components

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.credential.CredentialFailure
import me.rerere.rikkahub.data.credential.CredentialStatus

@Composable
internal fun credentialFailureReason(failure: CredentialFailure): String = stringResource(
    when (failure) {
        CredentialFailure.CORRUPT -> R.string.provider_credentials_failure_corrupt
        CredentialFailure.KEY_UNAVAILABLE -> R.string.provider_credentials_failure_key_unavailable
        CredentialFailure.IO -> R.string.provider_credentials_failure_io
        CredentialFailure.UNSUPPORTED_FORMAT -> R.string.provider_credentials_failure_unsupported_format
    }
)

@Composable
internal fun ProviderCredentialStatusCard(
    status: CredentialStatus,
    noAccountsText: String,
) {
    val unreadable = status as? CredentialStatus.Unreadable
    val loading = status is CredentialStatus.Loading
    val isError = unreadable != null
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (isError) {
                MaterialTheme.colorScheme.errorContainer
            } else {
                MaterialTheme.colorScheme.surfaceContainer
            },
        ),
    ) {
        Text(
            text = when {
                loading -> stringResource(R.string.provider_credentials_loading)
                unreadable != null -> stringResource(
                    R.string.provider_credentials_unreadable,
                    credentialFailureReason(unreadable.failure),
                )
                else -> noAccountsText
            },
            modifier = Modifier.padding(16.dp),
            color = if (isError) {
                MaterialTheme.colorScheme.onErrorContainer
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
    }
}

@Composable
internal fun ProviderCredentialPersistencePendingCard() {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
        ),
    ) {
        Text(
            text = stringResource(R.string.provider_credentials_save_pending),
            modifier = Modifier.padding(16.dp),
            color = MaterialTheme.colorScheme.onErrorContainer,
        )
    }
}
