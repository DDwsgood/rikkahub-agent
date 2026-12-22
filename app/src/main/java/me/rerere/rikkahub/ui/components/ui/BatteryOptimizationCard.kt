package me.rerere.rikkahub.ui.components.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.dokar.sonner.ToastType
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.tools.local.PermissionHelper
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.launchSystemIntentSafely

/**
 * Shared battery-optimization whitelist card used by Settings → Notifications, Reliability
 * and Telegram, so the three surfaces cannot drift or duplicate the launcher state logic.
 */
@Composable
fun BatteryOptimizationCard(modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val toaster = LocalToaster.current
    var resumeTick by remember { mutableIntStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) resumeTick++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val whitelisted = remember(resumeTick) {
        PermissionHelper.ignoresBatteryOptimizations(ctx)
    }
    val launcher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { /* re-checked via ON_RESUME */ }

    CardGroup(
        modifier = modifier.fillMaxWidth(),
    ) {
        item(
            onClick = {
                if (whitelisted) {
                    toaster.show(ctx.getString(R.string.setting_page_reliability_battery_already_ok))
                    return@item
                }
                val requestIntent = PermissionHelper.requestIgnoreBatteryOptimizationsIntent(ctx)
                val requestLaunched = runCatching { launcher.launch(requestIntent) }.isSuccess
                if (!requestLaunched) {
                    val listIntent = PermissionHelper.batteryOptimizationsListIntent()
                    val listLaunched = runCatching { launcher.launch(listIntent) }.isSuccess ||
                        launchSystemIntentSafely(ctx, listIntent)
                    if (!listLaunched) {
                        toaster.show(
                            ctx.getString(R.string.setting_page_reliability_battery_open_failed),
                            type = ToastType.Error,
                        )
                    }
                }
            },
            headlineContent = {
                Text(
                    text = if (whitelisted)
                        stringResource(R.string.setting_page_reliability_battery_ok)
                    else
                        stringResource(R.string.setting_page_reliability_battery_needed),
                    color = if (whitelisted)
                        MaterialTheme.colorScheme.primary
                    else
                        MaterialTheme.colorScheme.error,
                )
            },
            supportingContent = {
                Text(stringResource(R.string.setting_page_reliability_battery_desc))
            },
        )
    }
}
