package me.rerere.rikkahub.web.routes

import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.web.BadRequestException
import me.rerere.rikkahub.web.ConflictException
import me.rerere.rikkahub.web.dto.UpdateFavoriteModelsResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class SettingsRoutesFavoriteModelsTest {
    private val m1 = Model(id = Uuid.parse("11111111-1111-1111-1111-111111111111"), modelId = "m1", displayName = "M1")
    private val m2 = Model(id = Uuid.parse("22222222-2222-2222-2222-222222222222"), modelId = "m2", displayName = "M2")
    private val missing = Uuid.parse("99999999-9999-9999-9999-999999999999")

    private val loadedSettings = Settings(
        providers = listOf(
            ProviderSetting.OpenAI(
                id = Uuid.parse("33333333-3333-3333-3333-333333333333"),
                name = "Provider",
                models = listOf(m1, m2),
            ),
        ),
    )

    @Test
    fun `web favorite list deduplicates preserving order`() {
        val resolved = resolveFavoriteModelIds(
            requestedIds = listOf(m2.id, m1.id, m2.id, m1.id),
            settings = loadedSettings,
        )

        assertEquals(listOf(m2.id, m1.id), resolved)
    }

    @Test
    fun `web favorite list rejects unknown model ids`() {
        assertThrows(BadRequestException::class.java) {
            resolveFavoriteModelIds(listOf(m1.id, missing), loadedSettings)
        }
    }

    @Test
    fun `web favorite list rejects unloaded dummy settings`() {
        assertThrows(ConflictException::class.java) {
            resolveFavoriteModelIds(listOf(m1.id), Settings.dummy())
        }
    }

    @Test
    fun `favorite response returns the canonical saved list`() {
        val encoded = JsonInstant.encodeToString(
            UpdateFavoriteModelsResponse(favoriteModels = listOf(m1.id.toString(), m2.id.toString())),
        )
        assertTrue(encoded.contains("\"status\":\"ok\""))
        assertTrue(encoded.contains("\"favoriteModels\":[\"${m1.id}\",\"${m2.id}\"]"))
    }
}
