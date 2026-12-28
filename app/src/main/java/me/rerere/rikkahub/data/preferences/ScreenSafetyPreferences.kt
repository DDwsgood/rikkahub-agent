package me.rerere.rikkahub.data.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import me.rerere.rikkahub.data.ai.tools.local.ScreenSafetyConfig
import me.rerere.rikkahub.data.ai.tools.local.ScreenSafetyGuard

private val Context.screenSafetyDataStore by preferencesDataStore(name = "screen_safety")

internal val SCREEN_SAFETY_ENABLED_KEY = booleanPreferencesKey("protection_enabled")
internal val SCREEN_SAFETY_CUSTOM_PACKAGES_KEY = stringSetPreferencesKey("custom_protected_packages")

/** Observable config plus whether the backing DataStore read failed (UI can show a warning). */
data class ScreenSafetyConfigState(
    val config: ScreenSafetyConfig = ScreenSafetyConfig(),
    val loadFailed: Boolean = false,
)

/**
 * DataStore-backed screen-safety preferences. Defaults to protection ON with the built-in
 * protected-app list; no database migration is needed. The task/model cannot mutate these
 * settings through a tool; only the user can toggle protection or manage custom packages.
 */
class ScreenSafetyPreferences private constructor(
    private val store: DataStore<Preferences>,
) {
    constructor(context: Context) : this(context.screenSafetyDataStore)

    companion object {
        /**
         * Test/JVM seam for constructing from a caller-owned DataStore. Kept as a factory
         * (not a constructor) so DI sees only the public Context constructor and cannot
         * accidentally inject a DataStore<Preferences>.
         */
        internal fun fromDataStore(store: DataStore<Preferences>): ScreenSafetyPreferences =
            ScreenSafetyPreferences(store)
    }

    /**
     * Emits the persisted config, or a fail-closed default (enabled=true) marked
     * loadFailed=true when DataStore read/parsing throws. Never crashes collectors on
     * IOException / CorruptionException; cancellation still propagates.
     */
    val configStateFlow: Flow<ScreenSafetyConfigState> = store.data
        .map { ScreenSafetyConfigState(configFrom(it), loadFailed = false) }
        .catch { error ->
            if (error is CancellationException) throw error
            emit(ScreenSafetyConfigState(ScreenSafetyConfig(enabled = true), loadFailed = true))
        }

    val configFlow: Flow<ScreenSafetyConfig> = configStateFlow.map { it.config }

    /**
     * One-shot read. Throws when DataStore cannot be read; tool callers wrap this with
     * [ScreenSafetyGuard.loadConfig] (fail-closed default enabled=true) and the screenshot
     * streamer treats a read failure as a block.
     */
    suspend fun current(): ScreenSafetyConfig = configFrom(store.data.first())

    suspend fun setProtectionEnabled(enabled: Boolean): Boolean = try {
        store.edit { prefs -> prefs[SCREEN_SAFETY_ENABLED_KEY] = enabled }
        true
    } catch (c: CancellationException) {
        throw c
    } catch (_: Throwable) {
        false
    }

    /** Adds a normalized custom protected package. Returns false when [raw] is not a valid package id. */
    suspend fun addCustomProtectedPackage(raw: String): Boolean {
        val packageName = ScreenSafetyGuard.normalizePackageName(raw) ?: return false
        return try {
            store.edit { prefs ->
                val existing = prefs[SCREEN_SAFETY_CUSTOM_PACKAGES_KEY].orEmpty()
                prefs[SCREEN_SAFETY_CUSTOM_PACKAGES_KEY] =
                    (existing.mapNotNull { ScreenSafetyGuard.normalizePackageName(it) }.toSet() + packageName)
            }
            true
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            false
        }
    }

    suspend fun removeCustomProtectedPackage(raw: String): Boolean {
        val packageName = ScreenSafetyGuard.normalizePackageName(raw) ?: raw.trim().lowercase()
        return try {
            store.edit { prefs ->
                val existing = prefs[SCREEN_SAFETY_CUSTOM_PACKAGES_KEY].orEmpty()
                prefs[SCREEN_SAFETY_CUSTOM_PACKAGES_KEY] =
                    existing.filterNot { it.equals(packageName, ignoreCase = true) }.toSet()
            }
            true
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            false
        }
    }

    private fun configFrom(prefs: Preferences): ScreenSafetyConfig = ScreenSafetyConfig(
        enabled = prefs[SCREEN_SAFETY_ENABLED_KEY] ?: true,
        customProtectedPackages = prefs[SCREEN_SAFETY_CUSTOM_PACKAGES_KEY].orEmpty()
            .mapNotNull { ScreenSafetyGuard.normalizePackageName(it) }
            .toSet(),
    )
}
