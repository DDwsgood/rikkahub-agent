package me.rerere.rikkahub.data.preferences

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Exercises the real DataStore-backed [ToolApprovalPreferences] write/read paths:
 * NO_ALWAYS_ALLOW tools must never be persisted in the global Always Allow set, legacy polluted
 * entries must stay hidden and be scrubbed on the next write, and ordinary tools still persist.
 */
class ToolApprovalPreferencesSafetyTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private suspend fun withPrefs(
        block: suspend (ToolApprovalPreferences, androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences>) -> Unit,
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val file = File(tempFolder.newFolder(), "tool_approval.preferences_pb")
        val dataStore = PreferenceDataStoreFactory.create(scope = scope) { file }
        try {
            block(ToolApprovalPreferences.createForTest(dataStore), dataStore)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `grantAlways refuses every NO_ALWAYS_ALLOW and blank tool without persisting`() = runBlocking {
        withPrefs { prefs, dataStore ->
            prefs.grantAlways("launch_activity")
            assertEquals(setOf("launch_activity"), prefs.current())

            for (tool in ToolApprovalDefaults.NO_ALWAYS_ALLOW) {
                assertFalse("$tool must not be always-allow eligible", isAlwaysAllowEligible(tool))
                prefs.grantAlways(tool)
            }
            prefs.grantAlways("")
            prefs.grantAlways("   ")

            assertEquals(
                "Only the eligible grant may remain persisted",
                setOf("launch_activity"),
                prefs.current(),
            )
            assertEquals(
                setOf("launch_activity"),
                dataStore.data.first()[TOOL_APPROVAL_ALWAYS_ALLOW_KEY].orEmpty(),
            )
        }
    }

    @Test
    fun `grantAlways on clean store persists nothing for NO_ALWAYS_ALLOW tools`() = runBlocking {
        withPrefs { prefs, dataStore ->
            for (tool in ToolApprovalDefaults.NO_ALWAYS_ALLOW) {
                prefs.grantAlways(tool)
            }
            assertTrue(prefs.current().isEmpty())
            assertTrue(prefs.alwaysAllowFlow.first().isEmpty())
            assertNull(dataStore.data.first()[TOOL_APPROVAL_ALWAYS_ALLOW_KEY])
        }
    }

    @Test
    fun `legacy forbidden entries are filtered on read and scrubbed by the next legitimate write`() = runBlocking {
        withPrefs { prefs, dataStore ->
            dataStore.edit { raw ->
                raw[TOOL_APPROVAL_ALWAYS_ALLOW_KEY] = setOf(
                    "launch_activity",
                    "code_mode",
                    "mcp_add",
                    "share_file",
                    "workspace_shell",
                    "",
                )
            }

            // Read paths never surface forbidden legacy grants.
            assertEquals(setOf("launch_activity", "workspace_shell"), prefs.current())
            assertEquals(setOf("launch_activity", "workspace_shell"), prefs.alwaysAllowFlow.first())

            // A legitimate write removes the stale forbidden entries from disk.
            prefs.grantAlways("get_time_info")
            assertEquals(
                setOf("launch_activity", "workspace_shell", "get_time_info"),
                prefs.current(),
            )
            assertEquals(
                setOf("launch_activity", "workspace_shell", "get_time_info"),
                dataStore.data.first()[TOOL_APPROVAL_ALWAYS_ALLOW_KEY].orEmpty(),
            )

            prefs.revoke("workspace_shell")
            assertEquals(setOf("launch_activity", "get_time_info"), prefs.current())
            prefs.revokeAll()
            assertTrue(prefs.current().isEmpty())
        }
    }

    @Test
    fun `permission mode preserves AUTO_REVIEW when legacy yolo shortcut is turned off`() = runBlocking {
        withPrefs { prefs, _ ->
            assertEquals(ChatPermissionMode.AUTO_REVIEW, prefs.currentPermissionMode())

            prefs.setYolo(true)
            assertEquals(ChatPermissionMode.FULL_ACCESS, prefs.currentPermissionMode())
            prefs.setYolo(false)
            assertEquals(ChatPermissionMode.AUTO_REVIEW, prefs.currentPermissionMode())

            prefs.setPermissionMode(ChatPermissionMode.MANUAL)
            assertEquals(ChatPermissionMode.MANUAL, prefs.currentPermissionMode())
        }
    }

    @Test
    fun `workspace tools remain eligible under the unified three-tier approval model`() {
        assertTrue(isAlwaysAllowEligible("workspace_read_file"))
        assertTrue(isAlwaysAllowEligible("workspace_shell"))
        assertTrue(isAlwaysAllowEligible("launch_activity"))
        assertFalse(isAlwaysAllowEligible(""))
    }

    @Test
    fun `manual built-in server tool consent defaults false and persists independently`() = runBlocking {
        withPrefs { prefs, dataStore ->
            assertFalse(prefs.currentAllowBuiltInServerToolsInManual())
            assertFalse(prefs.allowBuiltInServerToolsInManualFlow.first())
            assertNull(
                "legacy store without the new key must migrate to fail-closed false",
                dataStore.data.first()[ALLOW_BUILT_IN_SERVER_TOOLS_IN_MANUAL_KEY],
            )

            prefs.setAllowBuiltInServerToolsInManual(true)
            assertTrue(prefs.currentAllowBuiltInServerToolsInManual())
            assertEquals(
                true,
                dataStore.data.first()[ALLOW_BUILT_IN_SERVER_TOOLS_IN_MANUAL_KEY],
            )

            prefs.setPermissionMode(ChatPermissionMode.MANUAL)
            assertTrue(
                "changing permission mode must not silently flip built-in server tool consent",
                prefs.currentAllowBuiltInServerToolsInManual(),
            )

            prefs.setAllowBuiltInServerToolsInManual(false)
            assertFalse(prefs.currentAllowBuiltInServerToolsInManual())
        }
    }
}
