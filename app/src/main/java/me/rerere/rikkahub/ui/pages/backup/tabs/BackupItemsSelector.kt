package me.rerere.rikkahub.ui.pages.backup.tabs

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MultiChoiceSegmentedButtonRow
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.WebDavConfig
import me.rerere.rikkahub.data.sync.s3.S3Config

internal enum class BackupItemSlot {
    CHAT_RECORDS,
    FILES,
    SETTINGS,
}

internal fun WebDavConfig.BackupItem.toSlot(): BackupItemSlot = when (this) {
    WebDavConfig.BackupItem.DATABASE -> BackupItemSlot.CHAT_RECORDS
    WebDavConfig.BackupItem.FILES -> BackupItemSlot.FILES
    WebDavConfig.BackupItem.SETTINGS -> BackupItemSlot.SETTINGS
}

internal fun BackupItemSlot.toWebDavItem(): WebDavConfig.BackupItem = when (this) {
    BackupItemSlot.CHAT_RECORDS -> WebDavConfig.BackupItem.DATABASE
    BackupItemSlot.FILES -> WebDavConfig.BackupItem.FILES
    BackupItemSlot.SETTINGS -> WebDavConfig.BackupItem.SETTINGS
}

internal fun S3Config.BackupItem.toSlot(): BackupItemSlot = when (this) {
    S3Config.BackupItem.DATABASE -> BackupItemSlot.CHAT_RECORDS
    S3Config.BackupItem.FILES -> BackupItemSlot.FILES
    S3Config.BackupItem.SETTINGS -> BackupItemSlot.SETTINGS
}

internal fun BackupItemSlot.toS3Item(): S3Config.BackupItem = when (this) {
    BackupItemSlot.CHAT_RECORDS -> S3Config.BackupItem.DATABASE
    BackupItemSlot.FILES -> S3Config.BackupItem.FILES
    BackupItemSlot.SETTINGS -> S3Config.BackupItem.SETTINGS
}

@Composable
private fun BackupItemSlot.shortLabel(): String = when (this) {
    BackupItemSlot.CHAT_RECORDS -> stringResource(R.string.backup_page_chats)
    BackupItemSlot.FILES -> stringResource(R.string.backup_page_files)
    BackupItemSlot.SETTINGS -> stringResource(R.string.settings)
}

@Composable
private fun BackupItemSlot.accessibilityLabel(): String = when (this) {
    BackupItemSlot.CHAT_RECORDS -> stringResource(R.string.backup_page_chat_records)
    BackupItemSlot.FILES -> stringResource(R.string.backup_page_files)
    BackupItemSlot.SETTINGS -> stringResource(R.string.backup_page_settings_secrets)
}

/**
 * Shared Backup Items selector for local/WebDAV/S3 backup tabs. Visible segment labels stay
 * short so three segments fit a 1080px-wide phone without wrapping/overflow; the longer
 * "includes API keys and passwords" explanation is shown below as supporting text and kept in
 * each button's accessibility description.
 */
@Composable
internal fun BackupItemsSelector(
    selected: Set<BackupItemSlot>,
    onCheckedChange: (BackupItemSlot, Boolean) -> Unit,
) {
    val slots = BackupItemSlot.entries
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        MultiChoiceSegmentedButtonRow(
            modifier = Modifier.fillMaxWidth(),
        ) {
            slots.forEachIndexed { index, slot ->
                val label = slot.shortLabel()
                val accessibilityLabel = slot.accessibilityLabel()
                SegmentedButton(
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = slots.size),
                    modifier = Modifier.semantics { contentDescription = accessibilityLabel },
                    onCheckedChange = { checked -> onCheckedChange(slot, checked) },
                    checked = slot in selected,
                ) {
                    Text(
                        text = label,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        Text(
            text = stringResource(R.string.backup_page_settings_secrets),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
