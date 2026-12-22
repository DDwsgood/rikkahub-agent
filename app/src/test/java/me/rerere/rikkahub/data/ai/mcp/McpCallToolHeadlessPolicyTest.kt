package me.rerere.rikkahub.data.ai.mcp

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import me.rerere.oauth.OAuthAuthorizationLauncher
import me.rerere.oauth.OAuthHttpClient
import me.rerere.oauth.OAuthLoopbackCallbackServer
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.dao.WorkspaceDAO
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceShellStatus
import okhttp3.OkHttpClient
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.uuid.Uuid

/**
 * Registry-level policy split for MCP calls:
 *  - interactive Task/Telegram calls (headless = false / unattended = false) must pass the
 *    stdio + loopback validation so controlled local servers stay usable;
 *  - strict unattended calls (headless = true) reject stdio and loopback BEFORE any RPC.
 */
class McpCallToolHeadlessPolicyTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class ReadyWorkspaceDao(
        private val workspace: WorkspaceEntity,
    ) : WorkspaceDAO {
        private val state = MutableStateFlow(listOf(workspace))
        override fun listFlow(): Flow<List<WorkspaceEntity>> = state
        override suspend fun getById(id: String): WorkspaceEntity? = workspace.takeIf { it.id == id }
        override suspend fun upsert(workspace: WorkspaceEntity) = Unit
        override suspend fun getAll(): List<WorkspaceEntity> = listOf(workspace)
        override suspend fun updateName(id: String, name: String, updatedAt: Long): Int = 0
        override suspend fun updateToolApprovals(id: String, approvals: String, updatedAt: Long): Int = 0
        override suspend fun updateSdcardMode(id: String, mode: String, updatedAt: Long) = Unit
        override suspend fun updateShellStatus(id: String, shellStatus: String, updatedAt: Long): Int = 0
        override suspend fun setShellCompatibilityMode(id: String, enabled: Boolean, updatedAt: Long): Int = 0
        override suspend fun deleteById(id: String): Int = 0
    }

    private fun newStore(scope: CoroutineScope): SettingsStore {
        val dsFile = File(tempFolder.newFolder("policy_ds_${System.nanoTime()}"), "settings.preferences_pb")
        val dataStore = PreferenceDataStoreFactory.create(scope = scope) { dsFile }
        return SettingsStore(
            dataStore = dataStore,
            scope = scope,
            settingsFlowRawOverride = null,
        ).apply { onSettingsEmitted = {} }
    }

    private suspend fun awaitSettings(
        store: SettingsStore,
        predicate: (me.rerere.rikkahub.data.datastore.Settings) -> Boolean,
    ) = withTimeout(2_000L) {
        store.settingsFlow.first { !it.init && predicate(it) }
    }

    private suspend fun expectUnavailable(block: suspend () -> Unit): String {
        try {
            block()
        } catch (e: McpClientUnavailableException) {
            return e.message.orEmpty()
        }
        fail("expected McpClientUnavailableException")
        error("unreachable")
    }

    @Test
    fun `strict unattended calls reject stdio and loopback while interactive calls pass validation`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = newStore(scope)
            awaitSettings(store) { it.mcpServers.isEmpty() }
            val workspaceId = Uuid.random().toString()
            val workspace = WorkspaceEntity(
                id = workspaceId,
                name = "Test Workspace",
                root = File(tempFolder.root, "ws_root").absolutePath,
                shellStatus = WorkspaceShellStatus.READY.name,
                createdAt = 1L,
                updatedAt = 1L,
            )
            val workspaceManager = WorkspaceManager(
                baseDir = tempFolder.newFolder("ws_base_${System.nanoTime()}"),
                sdcardDir = tempFolder.newFolder("ws_sdcard_${System.nanoTime()}"),
            )
            val workspaceRepository = WorkspaceRepository(
                dao = ReadyWorkspaceDao(workspace),
                manager = workspaceManager,
                rootfsInstaller = RootfsInstaller(workspaceManager),
                settingsStore = store,
            )

            val stdio = McpServerConfig.StdioTransportServer(
                commonOptions = McpCommonOptions(name = "local-stdio", enable = true),
                workspaceId = workspaceId,
                command = "echo",
                args = listOf("hi"),
            )
            val loopback = McpServerConfig.StreamableHTTPServer(
                commonOptions = McpCommonOptions(name = "local-http", enable = true),
                url = "http://127.0.0.1:8765/mcp",
            )
            store.update { it.copy(mcpServers = listOf(stdio, loopback)) }
            awaitSettings(store) { s -> s.mcpServers.any { it.id == stdio.id } && s.mcpServers.any { it.id == loopback.id } }

            val statusStore = McpStatusStore()
            val coordinator = McpOAuthCoordinator(
                settingsStore = store,
                appScope = scope,
                oauthClient = OAuthHttpClient(OkHttpClient()),
                discoveryClient = McpOAuthDiscoveryClient(OkHttpClient()),
                callbackServer = OAuthLoopbackCallbackServer(),
                authorizationLauncher = OAuthAuthorizationLauncher { _, _ -> },
                updateStatus = statusStore::update,
                statusProvider = { statusStore.status.value[it] },
            )
            val registry = McpSessionRegistry(
                settingsStore = store,
                appScope = scope,
                httpClientProvider = { throw IllegalStateException("simulator path must not create HTTP client") },
                oauthCoordinator = coordinator,
                statusStore = statusStore,
                workspaceRepository = workspaceRepository,
                connectSimulator = McpConnectSimulator { config, _, onSynced ->
                    onSynced(config)
                    McpSimulatedConnection(config)
                },
            )
            registry.addClient(stdio, headless = false)
            registry.addClient(loopback, headless = false)
            withTimeout(2_000L) {
                statusStore.status.first { it[stdio.id] == McpStatus.Connected && it[loopback.id] == McpStatus.Connected }
            }

            val args = JsonObject(emptyMap())
            val stdioStrict = expectUnavailable {
                registry.callTool(stdio.id, "echo", args, headless = true)
            }
            assertTrue("stdio must be rejected in strict unattended mode: $stdioStrict", stdioStrict.contains("stdio_requires_interactive"))

            val loopbackStrict = expectUnavailable {
                registry.callTool(loopback.id, "echo", args, headless = true)
            }
            assertTrue(
                "loopback must be rejected in strict unattended mode: $loopbackStrict",
                loopbackStrict.contains("loopback_in_headless_context"),
            )

            // Interactive calls pass validation; the simulator has no SDK client, so the
            // expected stop is the missing client, not stdio/loopback rejection.
            val stdioInteractive = expectUnavailable {
                registry.callTool(stdio.id, "echo", args, headless = false)
            }
            assertTrue("interactive stdio call must pass headless validation: $stdioInteractive", stdioInteractive.contains("is not connected"))

            val loopbackInteractive = expectUnavailable {
                registry.callTool(loopback.id, "echo", args, headless = false)
            }
            assertTrue(
                "interactive loopback call must pass headless validation: $loopbackInteractive",
                loopbackInteractive.contains("is not connected"),
            )
        } finally {
            scope.cancel()
        }
    }
}
