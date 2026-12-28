package me.rerere.rikkahub.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.put
import me.rerere.rikkahub.AppStartupGate
import me.rerere.rikkahub.BuildConfig

/**
 * Debug-build-only ADB bridge. Declared exclusively in app/src/debug/AndroidManifest.xml and
 * protected by android.permission.DUMP (held by the adb shell UID). Supports a fixed, narrow
 * set of actions; there is intentionally no arbitrary shell or arbitrary file read/write.
 */
class DebugBridgeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!BuildConfig.DEBUG) return
        val action = intent.action ?: return
        if (action !in SUPPORTED_ACTIONS) {
            Log.w(TAG, "Ignoring unsupported debug action")
            return
        }
        val appContext = context.applicationContext
        val requestId = intent.getStringExtra("requestId")

        // Long-running network/probe work is detached so a BroadcastReceiver ANR timeout can
        // never kill the process mid-probe; callers poll the result JSON for their requestId.
        if (action == ACTION_SHELL_PROBE || action == ACTION_MODEL_SEARCH_SMOKE) {
            DebugBridgeSupport.scope.launch {
                runSafely(appContext, action, intent, requestId)
            }
            Log.i(TAG, "Scheduled debug action=$action")
            return
        }

        val pendingResult = goAsync()
        DebugBridgeSupport.scope.launch {
            try {
                runSafely(appContext, action, intent, requestId)
            } finally {
                pendingResult.finish()
            }
        }
    }

    private suspend fun runSafely(
        context: Context,
        action: String,
        intent: Intent,
        requestId: String?,
    ) {
        DebugBridgeSupport.actionMutex(action).withLock {
            val startedAt = System.currentTimeMillis()
            try {
                AppStartupGate.awaitCriticalReady()
                val report = when (action) {
                    ACTION_PING -> DebugBridgeSupport.report(action, requestId, startedAt) {
                        put("pong", true)
                        put("packageName", context.packageName)
                    }

                    ACTION_IMPORT_CONFIG -> DebugConfigImporter.importConfig(context, intent)
                    ACTION_STATUS -> DebugStatusCollector.collect(context, intent)
                    ACTION_SHELL_PROBE -> DebugShellProbe.run(context, intent)
                    ACTION_MODEL_SEARCH_SMOKE -> DebugModelSearchSmoke.run(context, intent)
                    else -> throw DebugBridgeException("unsupported_action")
                }
                val file = DebugBridgeSupport.writeReport(context, action, report)
                Log.i(TAG, "Debug action=$action ok=${report["ok"]} report=${file?.name ?: "none"}")
            } catch (t: Throwable) {
                val errorReport = DebugBridgeSupport.errorReport(action, requestId, startedAt, t)
                runCatching { DebugBridgeSupport.writeReport(context, action, errorReport) }
                Log.w(TAG, "Debug action=$action failed type=${t::class.java.simpleName}")
            }
        }
    }

    companion object {
        private const val TAG = DebugBridgeSupport.TAG

        const val ACTION_PING = "me.rerere.rikkahub.debug.action.PING"
        const val ACTION_IMPORT_CONFIG = "me.rerere.rikkahub.debug.action.IMPORT_CONFIG"
        const val ACTION_STATUS = "me.rerere.rikkahub.debug.action.STATUS"
        const val ACTION_SHELL_PROBE = "me.rerere.rikkahub.debug.action.SHELL_PROBE"
        const val ACTION_MODEL_SEARCH_SMOKE = "me.rerere.rikkahub.debug.action.MODEL_SEARCH_SMOKE"

        private val SUPPORTED_ACTIONS = setOf(
            ACTION_PING,
            ACTION_IMPORT_CONFIG,
            ACTION_STATUS,
            ACTION_SHELL_PROBE,
            ACTION_MODEL_SEARCH_SMOKE,
        )
    }
}
