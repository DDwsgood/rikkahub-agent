package me.rerere.rikkahub.data.datastore

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.uuid.Uuid

class FavoriteModelsTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val m1 = Model(id = Uuid.parse("11111111-1111-1111-1111-111111111111"), modelId = "m1", displayName = "M1")
    private val m2 = Model(id = Uuid.parse("22222222-2222-2222-2222-222222222222"), modelId = "m2", displayName = "M2")

    private fun provider() = ProviderSetting.OpenAI(
        id = Uuid.parse("33333333-3333-3333-3333-333333333333"),
        name = "Provider",
        models = listOf(m1, m2),
    )

    private fun newStore(scope: CoroutineScope, file: File): SettingsStore =
        SettingsStore(
            dataStore = PreferenceDataStoreFactory.create(scope = scope) { file },
            scope = scope,
            settingsFlowRawOverride = null,
        ).apply { onSettingsEmitted = {} }

    @Test
    fun `normalization removes duplicate and missing favorite ids while preserving first-seen order`() {
        val missing = Uuid.parse("99999999-9999-9999-9999-999999999999")

        val normalized = normalizeFavoriteModels(
            favoriteModels = listOf(m2.id, missing, m1.id, m2.id, m1.id),
            providers = listOf(provider()),
        )

        assertEquals(listOf(m2.id, m1.id), normalized)
    }

    @Test
    fun `toggle uses current favorites and never appends duplicates`() {
        val missingId = Uuid.random()
        val withDuplicates = Settings(favoriteModels = listOf(m1.id, m1.id, m2.id))

        assertEquals(listOf(m2.id), withDuplicates.toggleFavoriteModel(m1.id).favoriteModels)
        assertEquals(
            listOf(m1.id, m2.id, missingId),
            withDuplicates.toggleFavoriteModel(missingId).favoriteModels,
        )
        assertEquals(listOf(m1.id, m2.id), Settings(favoriteModels = listOf(m1.id)).toggleFavoriteModel(m2.id).favoriteModels)
    }

    @Test
    fun `persisted duplicate favorites are normalized on decode and write`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val file = File(tempFolder.newFolder("legacy"), "settings.preferences_pb")
            val dataStore = PreferenceDataStoreFactory.create(scope = scope) { file }
            val legacyModel = DEFAULT_PROVIDERS.flatMap { it.models }.first()
            val invalid = Uuid.parse("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
            dataStore.edit { prefs ->
                prefs[SettingsStore.FAVORITE_MODELS] = JsonInstant.encodeToString(
                    listOf(legacyModel.id, legacyModel.id, invalid)
                )
            }
            val store = SettingsStore(
                dataStore = dataStore,
                scope = scope,
                settingsFlowRawOverride = null,
            ).apply { onSettingsEmitted = {} }

            val loaded = withTimeout(5_000L) { store.settingsFlowRaw.first() }
            assertEquals(listOf(legacyModel.id), loaded.favoriteModels)

            store.update { it.copy(favoriteModels = listOf(legacyModel.id, legacyModel.id)) }
            val written = withTimeout(5_000L) { store.settingsFlowRaw.first() }
            assertEquals(listOf(legacyModel.id), written.favoriteModels)
            assertTrue(written.favoriteModels.distinct().size == written.favoriteModels.size)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `reorder moves visible favorite by id while preserving invisible slots and deduplicating`() {
        val chatA = Uuid.parse("11111111-1111-1111-1111-111111111111")
        val imageB = Uuid.parse("22222222-2222-2222-2222-222222222222")
        val chatC = Uuid.parse("33333333-3333-3333-3333-333333333333")
        val chatD = Uuid.parse("44444444-4444-4444-4444-444444444444")
        val missing = Uuid.parse("99999999-9999-9999-9999-999999999999")

        assertEquals(
            listOf(chatC, imageB, chatA),
            reorderFavoriteModels(
                favoriteModels = listOf(chatA, imageB, chatC),
                visibleIds = listOf(chatA, chatC),
                fromId = chatA,
                toId = chatC,
            ),
        )
        assertEquals(
            listOf(chatC, imageB, chatA),
            reorderFavoriteModels(
                favoriteModels = listOf(chatA, imageB, chatC),
                visibleIds = listOf(chatA, chatC),
                fromId = chatC,
                toId = chatA,
            ),
        )
        // Duplicate defenses: duplicates collapse, invisible entries stay at their original slots.
        assertEquals(
            listOf(chatD, imageB, chatA, missing),
            reorderFavoriteModels(
                favoriteModels = listOf(chatA, imageB, chatA, chatD, missing),
                visibleIds = listOf(chatA, chatD),
                fromId = chatA,
                toId = chatD,
            ),
        )
        // Stale drag after a concurrent removal is a no-op on normalized data.
        assertEquals(
            listOf(chatD, imageB),
            reorderFavoriteModels(
                favoriteModels = listOf(chatD, imageB),
                visibleIds = listOf(chatA, chatD),
                fromId = chatA,
                toId = chatD,
            ),
        )
        // Unknown target keeps the normalized list without moving anything.
        assertEquals(
            listOf(chatA, imageB, chatC),
            reorderFavoriteModels(
                favoriteModels = listOf(chatA, imageB, chatC),
                visibleIds = listOf(chatA, chatC),
                fromId = chatA,
                toId = missing,
            ),
        )
    }

    @Test
    fun `rapid toggle transactions consult latest settings and stay deduplicated`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val file = File(tempFolder.newFolder("toggle"), "settings.preferences_pb")
            val store = newStore(scope, file)
            val customProvider = provider()
            store.update {
                it.copy(
                    providers = it.providers + customProvider,
                    favoriteModels = emptyList(),
                )
            }

            // Simulates a rapid double tap where both callbacks were composed while the model
            // was not yet a favorite. The second transaction must see the first transaction's
            // write, toggle it off, and never leave a duplicate entry behind.
            store.update { it.toggleFavoriteModel(m1.id) }
            store.update { it.toggleFavoriteModel(m1.id) }
            val afterDoubleTap = withTimeout(5_000L) { store.settingsFlowRaw.first() }
            assertEquals(emptyList<Uuid>(), afterDoubleTap.favoriteModels)

            // A stale composition saying "not favorite" must not append again when the latest
            // settings already contain the model; it toggles the latest entry off.
            store.update { it.toggleFavoriteModel(m1.id) }
            store.update { it.toggleFavoriteModel(m1.id) }
            val afterSecondDoubleTap = withTimeout(5_000L) { store.settingsFlowRaw.first() }
            assertEquals(emptyList<Uuid>(), afterSecondDoubleTap.favoriteModels)

            store.update { it.toggleFavoriteModel(m1.id) }
            val afterSingleTap = withTimeout(5_000L) { store.settingsFlowRaw.first() }
            assertEquals(listOf(m1.id), afterSingleTap.favoriteModels)
        } finally {
            scope.cancel()
        }
    }
}
