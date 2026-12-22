package me.rerere.rikkahub.ui.pages.setting

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.runtime.DisposableEffect
import com.dokar.sonner.ToastType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.tools.local.AccessibilityServiceHandle
import me.rerere.rikkahub.data.ai.tools.local.PermissionHelper
import me.rerere.rikkahub.service.ActionLogEntry
import me.rerere.rikkahub.service.RikkaAccessibilityService
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.ImagePreviewDialog
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.launchSystemIntentSafely
import me.rerere.rikkahub.ui.theme.CustomColors
import java.io.File
import java.io.FileOutputStream

/**
 * Settings page for the screen-automation AccessibilityService.
 * Shows live running status, last 50 actions, deep-link to system settings, and a
 * diagnostic-screenshot button so the user can verify capture works without going through
 * the LLM.
 */
@Composable
internal fun SettingAccessibilityContent(
    contentPadding: androidx.compose.foundation.layout.PaddingValues = androidx.compose.foundation.layout.PaddingValues(0.dp),
) {
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()

    // Poll the live service singleton so connect/disconnect in system settings is reflected
    // without a manual page reload (the service has no instanceFlow).
    val svc by produceState<RikkaAccessibilityService?>(
        initialValue = RikkaAccessibilityService.instance,
    ) {
        while (true) {
            value = RikkaAccessibilityService.instance
            delay(500)
        }
    }
    val emptyRunningFlow = remember { MutableStateFlow(false) }
    val emptyActionsFlow = remember { MutableStateFlow<List<ActionLogEntry>>(emptyList()) }
    val runningFlow: StateFlow<Boolean> = remember(svc) { svc?.running ?: emptyRunningFlow }
    val running by runningFlow.collectAsStateWithLifecycle()

    val actionsFlow: StateFlow<List<ActionLogEntry>> = remember(svc) { svc?.lastActions ?: emptyActionsFlow }
    val actions by actionsFlow.collectAsStateWithLifecycle()
    var previewScreenshotPath by remember { mutableStateOf<String?>(null) }

    val captureOkFmt = stringResource(R.string.setting_page_accessibility_capture_ok_toast)
    val captureFailFmt = stringResource(R.string.setting_page_accessibility_capture_fail_toast)
    val serviceInactiveReason = stringResource(R.string.setting_page_accessibility_service_inactive)

    // Re-check overlay permission on resume so the row updates immediately after the user
    // returns from the system settings deep-link.
    var overlayGranted by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                overlayGranted = Settings.canDrawOverlays(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Column(
        modifier = Modifier
            .padding(contentPadding)
            .padding(16.dp)
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
            // Status card
            Text(
                text = stringResource(R.string.setting_page_accessibility_status_section),
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(start = 16.dp)
            )
            CardGroup {
                if (running) {
                    item(
                        headlineContent = {
                            Text(stringResource(R.string.setting_page_accessibility_status_running))
                        }
                    )
                } else {
                    item(
                        headlineContent = {
                            Text(stringResource(R.string.setting_page_accessibility_status_not_running))
                        },
                        supportingContent = {
                            Text(stringResource(R.string.setting_page_accessibility_status_help))
                        }
                    )
                }
                item(
                    onClick = {
                        if (!launchSystemIntentSafely(context, PermissionHelper.accessibilitySettingsIntent())) {
                            toaster.show(
                                context.getString(R.string.setting_intent_unavailable),
                                type = ToastType.Error,
                            )
                        }
                    },
                    headlineContent = {
                        Text(stringResource(R.string.setting_page_accessibility_open_settings))
                    },
                )
            }

            // Activity overlay card
            Text(
                text = stringResource(R.string.setting_page_accessibility_overlay_section),
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(start = 16.dp, top = 8.dp)
            )
            CardGroup {
                if (overlayGranted) {
                    item(
                        headlineContent = {
                            Text(stringResource(R.string.setting_page_accessibility_overlay_granted))
                        }
                    )
                } else {
                    item(
                        headlineContent = {
                            Text(stringResource(R.string.setting_page_accessibility_overlay_not_granted))
                        },
                        supportingContent = {
                            Text(stringResource(R.string.setting_page_accessibility_overlay_help))
                        }
                    )
                    item(
                        onClick = {
                            val intent = Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:${context.packageName}")
                            )
                            if (!launchSystemIntentSafely(context, intent)) {
                                toaster.show(
                                    context.getString(R.string.setting_intent_unavailable),
                                    type = ToastType.Error,
                                )
                            }
                        },
                        headlineContent = {
                            Text(stringResource(R.string.setting_page_accessibility_overlay_open_settings))
                        },
                    )
                }
            }

            // Diagnostics card
            Text(
                text = stringResource(R.string.setting_page_accessibility_diagnostics_section),
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(start = 16.dp, top = 8.dp)
            )
            CardGroup {
                item(
                    onClick = {
                        scope.launch {
                            val live = RikkaAccessibilityService.instance
                            if (live == null) {
                                toaster.show(
                                    String.format(captureFailFmt, serviceInactiveReason),
                                    type = ToastType.Error,
                                )
                                return@launch
                            }
                            val result = runCatching { live.captureScreenshot(0) }
                                .getOrElse {
                                    RikkaAccessibilityService.ScreenshotOutcome.Failure(
                                        it.message ?: "exception"
                                    )
                                }
                            when (result) {
                                is RikkaAccessibilityService.ScreenshotOutcome.Success -> {
                                    val bitmap = result.bitmap
                                    val savedFile = try {
                                        withContext(Dispatchers.IO) {
                                            val cacheDir = File(context.cacheDir, "screenshots")
                                                .apply { mkdirs() }
                                            val ts = System.currentTimeMillis()
                                            val file = File(cacheDir, "diag-$ts.png")
                                            FileOutputStream(file).use { os ->
                                                check(bitmap.compress(
                                                    android.graphics.Bitmap.CompressFormat.PNG, 100, os
                                                )) { "compress_failed" }
                                            }
                                            // Keep the newest few diagnostic captures and prune older ones.
                                            cacheDir.listFiles { f ->
                                                f.isFile && f.name.startsWith("diag-") && f.name.endsWith(".png")
                                            }?.sortedByDescending { it.lastModified() }
                                                ?.drop(3)
                                                ?.forEach { it.delete() }
                                            file
                                        }
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (_: Throwable) {
                                        null
                                    } finally {
                                        bitmap.recycle()
                                    }
                                    if (savedFile == null) {
                                        toaster.show(
                                            String.format(captureFailFmt, context.getString(R.string.setting_page_accessibility_capture_write_failed)),
                                            type = ToastType.Error,
                                        )
                                    } else {
                                        previewScreenshotPath = savedFile.absolutePath
                                        toaster.show(String.format(captureOkFmt, savedFile.name))
                                    }
                                }
                                is RikkaAccessibilityService.ScreenshotOutcome.Failure -> {
                                    toaster.show(
                                        String.format(captureFailFmt, result.reason),
                                        type = ToastType.Error,
                                    )
                                }
                            }
                        }
                    },
                    headlineContent = {
                        Text(stringResource(R.string.setting_page_accessibility_capture_diag))
                    },
                )
            }

            // Recent actions card
            Text(
                text = stringResource(R.string.setting_page_accessibility_recent_section),
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(start = 16.dp, top = 8.dp)
            )
            if (actions.isEmpty()) {
                CardGroup {
                    item(
                        headlineContent = {
                            Text(stringResource(R.string.setting_page_accessibility_no_actions))
                        }
                    )
                }
            } else {
                CardGroup {
                    actions.asReversed().forEach { entry ->
                        item(
                            headlineContent = { Text("${entry.type}: ${entry.paramsSummary}") },
                            supportingContent = {
                                Text(formatRelativeTime(System.currentTimeMillis() - entry.timestampMs))
                            },
                            trailingContent = {
                                Text(
                                    text = if (entry.success) "OK" else "FAIL",
                                    color = if (entry.success)
                                        MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.error
                                )
                            }
                        )
                    }
                }
            }
        }

    previewScreenshotPath?.let { path ->
        ImagePreviewDialog(
            images = listOf(path),
            onDismissRequest = { previewScreenshotPath = null },
        )
    }
}

@Composable
private fun formatRelativeTime(deltaMs: Long): String {
    val s = deltaMs / 1000
    return when {
        s < 60 -> stringResource(R.string.setting_page_accessibility_action_ago_seconds, s.toInt().coerceAtLeast(0))
        s < 3600 -> stringResource(R.string.setting_page_accessibility_action_ago_minutes, (s / 60).toInt())
        else -> stringResource(R.string.setting_page_accessibility_action_ago_hours, (s / 3600).toInt())
    }
}
