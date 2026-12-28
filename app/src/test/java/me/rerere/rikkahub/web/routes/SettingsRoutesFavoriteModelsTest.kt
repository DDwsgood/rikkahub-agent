package me.rerere.rikkahub.web.routes

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.web.BadRequestException
import me.rerere.rikkahub.web.ConflictException
import me.rerere.rikkahub.web.dto.UpdateFavoriteModelsResponse
import me.rerere.rikkahub.web.installWebStatusPages
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import kotlin.uuid.Uuid

class SettingsRoutesFavoriteModelsTest {
    companion object {
        // Mirror FilesRoutesRouteTest: probe SLF4J's android fallback once before Ktor CIO starts.
        private val slf4jPrepared: Unit by lazy {
            runCatching { org.slf4j.LoggerFactory.getILoggerFactory() }
            Unit
        }
    }

    @Before
    fun setUp() {
        slf4jPrepared
    }

    @get:Rule
    val tempFolder = TemporaryFolder()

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

    private fun provider() = ProviderSetting.OpenAI(
        id = Uuid.parse("33333333-3333-3333-3333-333333333333"),
        name = "Provider",
        models = listOf(m1, m2),
    )

    private fun newStore(scope: CoroutineScope, folder: String): SettingsStore {
        val file = File(tempFolder.newFolder(folder), "settings.preferences_pb")
        val dataStore = PreferenceDataStoreFactory.create(scope = scope) { file }
        return SettingsStore(
            dataStore = dataStore,
            scope = scope,
            settingsFlowRawOverride = null,
        ).apply { onSettingsEmitted = {} }
    }

    @Test
    fun `route update persists canonical list and response matches persisted state`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = newStore(scope, "route_favorites")
        try {
            store.update { it.copy(providers = listOf(provider()), favoriteModels = emptyList()) }

            val response = updateWebFavoriteModels(
                settingsStore = store,
                requestedFavoriteIds = listOf(m2.id, m1.id, m2.id, m1.id),
            )
            assertEquals(listOf(m2.id.toString(), m1.id.toString()), response.favoriteModels)

            val persisted = withTimeout(5_000L) { store.settingsFlowRaw.first() }
            assertEquals(listOf(m2.id, m1.id), persisted.favoriteModels)
            assertEquals(response.favoriteModels, persisted.favoriteModels.map { it.toString() })

            val cleared = updateWebFavoriteModels(store, emptyList())
            assertEquals(emptyList<String>(), cleared.favoriteModels)
            val persistedCleared = withTimeout(5_000L) { store.settingsFlowRaw.first() }
            assertEquals(emptyList<Uuid>(), persistedCleared.favoriteModels)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `route update rejects unknown model without mutating persisted favorites`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = newStore(scope, "route_invalid")
        try {
            store.update {
                it.copy(providers = listOf(provider()), favoriteModels = listOf(m1.id))
            }

            val failure = runCatching {
                updateWebFavoriteModels(store, listOf(m1.id, missing))
            }.exceptionOrNull()
            assertTrue("expected BadRequestException, got $failure", failure is BadRequestException)

            val persisted = withTimeout(5_000L) { store.settingsFlowRaw.first() }
            assertEquals(listOf(m1.id), persisted.favoriteModels)

            assertNull("dummy transform must be refused", store.updateAndGet { Settings.dummy() })
            val afterDummy = withTimeout(5_000L) { store.settingsFlowRaw.first() }
            assertEquals(listOf(m1.id), afterDummy.favoriteModels)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `http favorite route persists duplicates and returns canonical list`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = newStore(scope, "http_route")
        val port = ServerSocket(0).use { it.localPort }
        val server = embeddedServer(CIO, host = "127.0.0.1", port = port) {
            install(ContentNegotiation) { json(JsonInstant) }
            installWebStatusPages()
            routing {
                route("/api") {
                    settingsRoutes(store)
                }
            }
        }
        try {
            store.update { it.copy(providers = listOf(provider()), favoriteModels = emptyList()) }
            server.startSuspend(wait = false)
            val client = OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .build()
            val body = """{"modelIds":["${m2.id}","${m1.id}","${m2.id}"]}"""
            val request = Request.Builder()
                .url("http://127.0.0.1:$port/api/settings/favorite-models")
                .post(body.toRequestBody("application/json".toMediaType()))
                .build()
            val responseBody = client.newCall(request).execute().use { response ->
                assertEquals(200, response.code)
                response.body.string()
            }
            assertTrue(responseBody.contains("\"favoriteModels\":[\"${m2.id}\",\"${m1.id}\"]"))
            val persisted = withTimeout(5_000L) { store.settingsFlowRaw.first() }
            assertEquals(listOf(m2.id, m1.id), persisted.favoriteModels)
        } finally {
            server.stopSuspend(100, 1000)
            scope.cancel()
        }
    }

    @Test
    fun `concurrent route updates each return their written list and match persisted final state`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = newStore(scope, "route_concurrent")
        try {
            store.update { it.copy(providers = listOf(provider()), favoriteModels = emptyList()) }
            // Warm load so both concurrent requests start from a loaded store.
            store.awaitLoadedSettings()

            val results = listOf(listOf(m1.id), listOf(m2.id)).map { ids ->
                async(Dispatchers.IO) { updateWebFavoriteModels(store, ids) }
            }.awaitAll()

            assertEquals(
                setOf(listOf(m1.id.toString()), listOf(m2.id.toString())),
                results.map { it.favoriteModels }.toSet(),
            )
            val persisted = withTimeout(5_000L) {
                store.settingsFlowRaw.first().favoriteModels.map { it.toString() }
            }
            assertTrue(
                "persisted list must match one of the canonical transaction responses",
                persisted == results[0].favoriteModels || persisted == results[1].favoriteModels,
            )
        } finally {
            scope.cancel()
        }
    }
}
