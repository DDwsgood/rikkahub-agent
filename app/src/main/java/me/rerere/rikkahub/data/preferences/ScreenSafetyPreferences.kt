package me.rerere.rikkahub.data.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import me.rerere.rikkahub.data.ai.tools.local.ScreenSafetyConfig
import me.rerere.rikkahub.data.ai.tools.local.ScreenSafetyGuard

private val Context.screenSafetyDataStore by preferencesDataStore(name = "screen_safety")

internal val SCREEN_SAFETY_ENABLED_KEY = booleanPreferencesKey("protection_enabled")
internal val SCREEN_SAFETY_CUSTOM_PACKAGES_KEY = stringSetPreferencesKey("custom_protected_packages")

/**
 * DataStore-backed screen-safety preferences. Defaults to protection ON with the built-in
 * protected-app list; no database migration is needed. The task/model cannot mutate these
 * settings through a tool; only the user can toggle protection or manage custom packages.
 */
class ScreenSafetyPreferences private constructor(
    private val store: DataStore<Preferences>,
) {
    constructor(context: Context) : this(context.screenSafetyDataStore)

    val configFlow: Flow<ScreenSafetyConfig> = store.data.map { configFrom(it) }

    suspend fun current(): ScreenSafetyConfig = configFrom(store.data.first())

    suspend fun setProtectionEnabled(enabled: Boolean) {
        store.edit { prefs -> prefs[SCREEN_SAFETY_ENABLED_KEY] = enabled }
    }

    /** Adds a normalized custom protected package. Returns false when [raw] is not a valid package id. */
    suspend fun addCustomProtectedPackage(raw: String): Boolean {
        val packageName = ScreenSafetyGuard.normalizePackageName(raw) ?: return false
        store.edit { prefs ->
            val existing = prefs[SCREEN_SAFETY_CUSTOM_PACKAGES_KEY].orEmpty()
            prefs[SCREEN_SAFETY_CUSTOM_PACKAGES_KEY] =
                (existing.mapNotNull { ScreenSafetyGuard.normalizePackageName(it) }.toSet() + packageName)
        }
        return true
    }

    suspend fun removeCustomProtectedPackage(raw: String) {
        val packageName = ScreenSafetyGuard.normalizePackageName(raw) ?: raw.trim().lowercase()
        store.edit { prefs ->
            val existing = prefs[SCREEN_SAFETY_CUSTOM_PACKAGES_KEY].orEmpty()
            prefs[SCREEN_SAFETY_CUSTOM_PACKAGES_KEY] =
                existing.filterNot { it.equals(packageName, ignoreCase = true) }.toSet()
        }
    }

    private fun configFrom(prefs: Preferences): ScreenSafetyConfig = ScreenSafetyConfig(
        enabled = prefs[SCREEN_SAFETY_ENABLED_KEY] ?: true,
        customProtectedPackages = prefs[SCREEN_SAFETY_CUSTOM_PACKAGES_KEY].orEmpty()
            .mapNotNull { ScreenSafetyGuard.normalizePackageName(it) }
            .toSet(),
    )
}
