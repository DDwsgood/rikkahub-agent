package me.rerere.rikkahub.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings

/**
 * Starts a system settings / permission intent without crashing on OEM devices that have no
 * matching Activity. Falls back to the app's details page; returns false only if both fail.
 */
internal fun launchSystemIntentSafely(context: Context, intent: Intent): Boolean {
    if (runCatching { context.startActivity(intent) }.isSuccess) return true
    val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
        .setData(Uri.parse("package:${context.packageName}"))
        .apply { if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
    return runCatching { context.startActivity(fallback) }.isSuccess
}
