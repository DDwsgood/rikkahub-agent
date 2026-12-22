package me.rerere.rikkahub.data.ai.mcp.control

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import java.io.File
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.mcp.McpCommonOptions
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.mcp.McpStatus
import me.rerere.rikkahub.data.ai.mcp.McpTool
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class McpControlToolsRollbackTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeConnection : McpControlConnection {
        val statuses = MutableStateFlow<Map<Uuid, McpStatus>>(emptyMap())
        override val syncingStatus: StateFlow<Map<Uuid, McpStatus>> = statuses
        val markPendingCalls = mutableListOf<Pair<Uuid, Boolean>>()
        val addCalls = mutableListOf<Pair<McpServerConfig, Boolean>>()
        val removeCalls = mutableListOf<McpServerConfig>()
        var onAdd: (McpServerConfig, Boolean) -> Unit = { _, _ -> }

        override fun markNextConnectionHeadless(serverId: Uuid, headless: Boolean) {
            markPendingCalls += serverId to headless
        }

        override suspend fun addClient(config: McpServerConfig, headless: Boolean) {
            addCalls += config to headless
            onAdd(config, headless)
        }

        override suspend fun removeClient(config: McpServerConfig) {
            removeCalls += config
            statuses.value = statuses.value - config.id
        }

        override suspend fun forceResync(serverId: Uuid, headless: Boolean) = Unit
    }

    private fun newStore(scope: CoroutineScope): SettingsStore {
        val dsFile = File(tempFolder.newFolder("ds_${System.nanoTime()}"), "settings.preferences_pb")
        val dataStore = PreferenceDataStoreFactory.create(scope = scope) { dsFile }
        return SettingsStore(
            dataStore = dataStore,
            scope = scope,
            settingsFlowRawOverride = null,
        ).apply { onSettingsEmitted = {} }
    }

    private suspend fun awaitSettings(
        store: SettingsStore,
        predicate: (Settings) -> Boolean,
    ): Settings = withTimeout(2_000L) {
        store.settingsFlow.first { !it.init && predicate(it) }
    }

    @Test
    fun `mcp_add rollback envelope redacts url and error secrets`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = newStore(scope)
            awaitSettings(store) { it.mcpServers.isEmpty() }
            val fake = FakeConnection()
            fake.onAdd = { config, _ ->
                fake.statuses.value = fake.statuses.value + (
                    config.id to McpStatus.Error(
                        "Failed to connect to https://erruser:ERR_PW_SECRET@bad.example/mcp" +
                            "?token=ERR_QUERY_SECRET Bearer ERR_BEARER_SECRET",
                    )
                )
            }
            val tool = buildMcpAddTool(store, fake, callerId = null, isHeadless = { false })
            val result = tool.execute(
                buildJsonObject {
                    put("transport", "streamable_http")
                    put("name", "badserver")
                    put("url", "https://urluser:URL_PW_SECRET@bad.example/mcp?token=URL_QUERY_SECRET")
                },
            )
            val text = (result.single() as UIMessagePart.Text).text
            for (secret in listOf(
                "urluser",
                "URL_PW_SECRET",
                "URL_QUERY_SECRET",
                "erruser",
                "ERR_PW_SECRET",
                "ERR_QUERY_SECRET",
                "ERR_BEARER_SECRET",
            )) {
                assertFalse("secret leaked in add rollback: $secret -> $text", text.contains(secret))
            }
            val payload = Json.parseToJsonElement(text).jsonObject
            assertEquals("connect_failed", payload["error"]?.jsonPrimitive?.content)
            assertTrue(payload["detail"]?.jsonPrimitive?.content.orEmpty().contains("rolled back"))
            val newId = fake.addCalls.single().first.id
            assertTrue(fake.removeCalls.any { it.id == newId })
            awaitSettings(store) { s -> s.mcpServers.none { it.id == newId } }
            assertTrue(store.settingsFlowRaw.first().mcpServers.none { it.id == newId })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `mcp_update connection failure restores previous config and reconnects old client`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = newStore(scope)
            val id = Uuid.random()
            val oldUrl = "https://old.example.com/mcp"
            val old = McpServerConfig.StreamableHTTPServer(
                id = id,
                commonOptions = McpCommonOptions(
                    name = "oldserver",
                    enable = true,
                    tools = listOf(McpTool(name = "ping", enable = true)),
                ),
                url = oldUrl,
            )
            store.update { it.copy(mcpServers = listOf(old)) }
            awaitSettings(store) { s -> s.mcpServers.any { it.id == id && (it as? McpServerConfig.StreamableHTTPServer)?.url == oldUrl } }

            val fake = FakeConnection()
            fake.statuses.value = mapOf(id to McpStatus.Connected)
            val newUrl = "https://user:NEW_URL_SECRET@new.example.com/mcp?token=NEW_QUERY_SECRET"
            fake.onAdd = { config, _ ->
                val status = if ((config as McpServerConfig.StreamableHTTPServer).url == oldUrl) {
                    McpStatus.Connected
                } else {
                    McpStatus.Error(
                        "Failed to connect to https://erruser:UPDATE_ERR_SECRET@new.example.com/mcp" +
                            "?token=UPDATE_ERR_TOKEN",
                    )
                }
                fake.statuses.value = fake.statuses.value + (id to status)
            }
            val tool = buildMcpUpdateTool(store, fake, callerId = null, isHeadless = { false })
            val result = tool.execute(
                buildJsonObject {
                    put("id", id.toString())
                    put("transport", "streamable_http")
                    put("name", "newserver")
                    put("url", newUrl)
                },
            )
            val text = (result.single() as UIMessagePart.Text).text
            for (secret in listOf("NEW_URL_SECRET", "NEW_QUERY_SECRET", "UPDATE_ERR_SECRET", "UPDATE_ERR_TOKEN")) {
                assertFalse("secret leaked in update rollback: $secret -> $text", text.contains(secret))
            }
            val payload = Json.parseToJsonElement(text).jsonObject
            assertEquals("connect_failed", payload["error"]?.jsonPrimitive?.content)
            assertTrue(payload["detail"]?.jsonPrimitive?.content.orEmpty().contains("restored"))

            val persistedRaw = store.settingsFlowRaw.first()
            val restored = persistedRaw.mcpServers.single()
            assertEquals(id, restored.id)
            assertEquals("oldserver", restored.commonOptions.name)
            assertEquals(oldUrl, (restored as McpServerConfig.StreamableHTTPServer).url)
            assertEquals(old.commonOptions.tools, restored.commonOptions.tools)

            assertTrue(fake.removeCalls.any { it.id == id && it.commonOptions.name == "newserver" })
            val firstAdd = fake.addCalls.first()
            assertEquals(newUrl, (firstAdd.first as McpServerConfig.StreamableHTTPServer).url)
            val restoredAdd = fake.addCalls.last()
            assertEquals(oldUrl, (restoredAdd.first as McpServerConfig.StreamableHTTPServer).url)
            assertFalse(restoredAdd.second)
            assertTrue("rollback must re-arm headless context", fake.markPendingCalls.size >= 2)
            assertEquals(id to false, fake.markPendingCalls.last())
            assertEquals(McpStatus.Connected, fake.statuses.value[id])
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `mcp_update rollback reconnects old client with headless context`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = newStore(scope)
            val id = Uuid.random()
            val oldUrl = "https://old.example.com/mcp"
            val old = McpServerConfig.StreamableHTTPServer(
                id = id,
                commonOptions = McpCommonOptions(name = "oldserver", enable = true),
                url = oldUrl,
            )
            store.update { it.copy(mcpServers = listOf(old)) }
            awaitSettings(store) { s -> s.mcpServers.any { it.id == id } }

            val fake = FakeConnection()
            fake.onAdd = { config, _ ->
                val status = if ((config as McpServerConfig.StreamableHTTPServer).url == oldUrl) {
                    McpStatus.Connected
                } else {
                    McpStatus.Error("Failed to connect to https://new.example.com/mcp")
                }
                fake.statuses.value = fake.statuses.value + (id to status)
            }
            val tool = buildMcpUpdateTool(store, fake, callerId = null, isHeadless = { true })
            tool.execute(
                buildJsonObject {
                    put("id", id.toString())
                    put("transport", "streamable_http")
                    put("name", "newserver")
                    put("url", "https://new.example.com/mcp")
                },
            )
            assertTrue("new connection and rollback both run headless", fake.markPendingCalls.isNotEmpty())
            assertTrue(fake.markPendingCalls.all { it.first == id && it.second })
            val restoredAdd = fake.addCalls.last()
            assertEquals(oldUrl, (restoredAdd.first as McpServerConfig.StreamableHTTPServer).url)
            assertTrue("restored old client must keep headless context", restoredAdd.second)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `mcp_update headless rollback reconnects old stdio server interactively`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = newStore(scope)
            val id = Uuid.random()
            val old = McpServerConfig.StdioTransportServer(
                id = id,
                commonOptions = McpCommonOptions(name = "oldstdio", enable = true),
                workspaceId = "ws-1",
                command = "/usr/bin/mcp-server",
                args = listOf("--stdio"),
            )
            store.update { it.copy(mcpServers = listOf(old)) }
            awaitSettings(store) { s -> s.mcpServers.any { it.id == id } }

            val fake = FakeConnection()
            fake.onAdd = { config, _ ->
                val status = if (config is McpServerConfig.StdioTransportServer) {
                    McpStatus.Connected
                } else {
                    McpStatus.Error("Failed to connect to https://new.example.com/mcp")
                }
                fake.statuses.value = fake.statuses.value + (id to status)
            }
            val tool = buildMcpUpdateTool(store, fake, callerId = null, isHeadless = { true })
            val result = tool.execute(
                buildJsonObject {
                    put("id", id.toString())
                    put("transport", "streamable_http")
                    put("name", "newserver")
                    put("url", "https://new.example.com/mcp")
                },
            )
            val payload = Json.parseToJsonElement((result.single() as UIMessagePart.Text).text).jsonObject
            assertTrue(payload["detail"]?.jsonPrimitive?.content.orEmpty().contains("restored"))
            val restored = store.settingsFlowRaw.first().mcpServers.single()
            assertTrue(restored is McpServerConfig.StdioTransportServer)
            val restoredAdd = fake.addCalls.last()
            assertTrue(restoredAdd.first is McpServerConfig.StdioTransportServer)
            assertFalse("restored stdio server must reconnect interactively", restoredAdd.second)
            assertEquals(id to false, fake.markPendingCalls.last())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `mcp_update headless rollback reconnects old loopback server interactively`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = newStore(scope)
            val id = Uuid.random()
            val oldUrl = "http://127.0.0.1:9090/mcp"
            val old = McpServerConfig.StreamableHTTPServer(
                id = id,
                commonOptions = McpCommonOptions(name = "oldloopback", enable = true),
                url = oldUrl,
            )
            store.update { it.copy(mcpServers = listOf(old)) }
            awaitSettings(store) { s -> s.mcpServers.any { it.id == id } }

            val fake = FakeConnection()
            fake.onAdd = { config, _ ->
                val status = if ((config as McpServerConfig.StreamableHTTPServer).url == oldUrl) {
                    McpStatus.Connected
                } else {
                    McpStatus.Error("Failed to connect to https://new.example.com/mcp")
                }
                fake.statuses.value = fake.statuses.value + (id to status)
            }
            val tool = buildMcpUpdateTool(store, fake, callerId = null, isHeadless = { true })
            val result = tool.execute(
                buildJsonObject {
                    put("id", id.toString())
                    put("transport", "streamable_http")
                    put("name", "newserver")
                    put("url", "https://new.example.com/mcp")
                },
            )
            val payload = Json.parseToJsonElement((result.single() as UIMessagePart.Text).text).jsonObject
            assertTrue(payload["detail"]?.jsonPrimitive?.content.orEmpty().contains("restored"))
            val restored = store.settingsFlowRaw.first().mcpServers.single() as McpServerConfig.StreamableHTTPServer
            assertEquals(oldUrl, restored.url)
            val restoredAdd = fake.addCalls.last()
            assertEquals(oldUrl, (restoredAdd.first as McpServerConfig.StreamableHTTPServer).url)
            assertFalse("restored loopback server must reconnect interactively", restoredAdd.second)
            assertEquals(id to false, fake.markPendingCalls.last())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `mcp_update keeps new config when connection succeeds`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = newStore(scope)
            val id = Uuid.random()
            val oldUrl = "https://old.example.com/mcp"
            val newUrl = "https://new.example.com/mcp"
            val old = McpServerConfig.StreamableHTTPServer(
                id = id,
                commonOptions = McpCommonOptions(name = "oldserver", enable = true),
                url = oldUrl,
            )
            store.update { it.copy(mcpServers = listOf(old)) }
            awaitSettings(store) { s -> s.mcpServers.any { it.id == id } }

            val fake = FakeConnection()
            fake.onAdd = { _, _ ->
                fake.statuses.value = fake.statuses.value + (id to McpStatus.Connected)
            }
            val tool = buildMcpUpdateTool(store, fake, callerId = null, isHeadless = { false })
            val result = tool.execute(
                buildJsonObject {
                    put("id", id.toString())
                    put("transport", "streamable_http")
                    put("name", "newserver")
                    put("url", newUrl)
                },
            )
            val text = (result.single() as UIMessagePart.Text).text
            val payload = Json.parseToJsonElement(text).jsonObject
            assertEquals("CONNECTED", payload["status"]?.jsonPrimitive?.content)
            assertEquals("newserver", payload["name"]?.jsonPrimitive?.content)
            assertEquals(newUrl, payload["url"]?.jsonPrimitive?.content)
            val persistedRaw = store.settingsFlowRaw.first()
            val current = persistedRaw.mcpServers.single() as McpServerConfig.StreamableHTTPServer
            assertEquals(newUrl, current.url)
            assertEquals("newserver", current.commonOptions.name)
            assertEquals(1, fake.addCalls.size)
            assertEquals(newUrl, (fake.addCalls.single().first as McpServerConfig.StreamableHTTPServer).url)
        } finally {
            scope.cancel()
        }
    }
}
