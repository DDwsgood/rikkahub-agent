package me.rerere.rikkahub.data.bot

import me.rerere.rikkahub.browser.BrowserToolDefaults
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.ai.tools.SCRATCH_SHELL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards the capability-pack catalog against drifting away from the local tool options it
 * mounts. Every tool mounted by `localToolOptionsFor(pack)` must be authorized by
 * `isToolAllowedForPacks(tool, setOf(pack))`, otherwise ChatService/automation/GenerationLoop
 * silently filter it out (the `write_text_file` PHONE_DAILY regression).
 */
class CapabilityPackDirectoryConsistencyTest {

    /** Concrete tool names mounted by LocalTools.getTools for each option used by workers. */
    private val toolsByOption: Map<LocalToolOption, List<String>> = mapOf(
        LocalToolOption.TimeInfo to listOf("get_time_info"),
        LocalToolOption.Browser to (BrowserToolDefaults.READ_TOOLS + BrowserToolDefaults.LOOP_CONTROL_TOOLS).toList(),
        LocalToolOption.JsSkills to listOf("run_js"),
        LocalToolOption.Clipboard to listOf("clipboard_tool"),
        LocalToolOption.Tts to listOf("text_to_speech"),
        LocalToolOption.Battery to listOf("get_battery_status"),
        LocalToolOption.WifiInfo to listOf("get_wifi_info"),
        LocalToolOption.StorageInfo to listOf("get_storage_info"),
        LocalToolOption.Notification to listOf("post_notification"),
        LocalToolOption.Share to listOf("share", "share_file"),
        LocalToolOption.Brightness to listOf("get_brightness", "set_brightness"),
        LocalToolOption.Volume to listOf("get_volume", "set_volume", "get_audio_info"),
        LocalToolOption.MediaPlayer to listOf(
            "play_media", "stop_media", "pause_media", "resume_media", "seek_media", "get_media_status",
        ),
        LocalToolOption.Location to listOf("get_location"),
        LocalToolOption.Contacts to listOf("search_contacts", "list_contacts"),
        LocalToolOption.CallLog to listOf("list_call_log"),
        LocalToolOption.SmsInbox to listOf("list_sms_inbox", "search_sms"),
        LocalToolOption.SmsSend to listOf("send_sms"),
        LocalToolOption.CameraPhoto to listOf("take_photo"),
        LocalToolOption.MicRecorder to listOf("record_audio"),
        LocalToolOption.SpeechToText to listOf("speech_to_text"),
        LocalToolOption.TelegramBot to listOf(
            "telegram_set_token", "telegram_status", "telegram_enable", "telegram_disable",
            "telegram_add_whitelist", "telegram_remove_whitelist", "telegram_set_default_chat",
            "telegram_set_assistant", "telegram_send_message", "telegram_send_photo",
            "telegram_send_document", "telegram_set_commands", "telegram_get_commands",
            "telegram_delete_commands",
        ),
        LocalToolOption.ScreenAutomation to listOf(
            "tap", "long_press", "swipe", "read_window_tree", "find_node", "click_node",
            "set_text", "scroll", "global_action", "wake_screen",
        ),
        LocalToolOption.KeyboardControl to listOf(
            "keyboard_type", "keyboard_read_field", "keyboard_press_key", "keyboard_delete",
            "keyboard_clear", "keyboard_editor_info", "keyboard_set_cursor", "keyboard_select_range",
        ),
        LocalToolOption.AppLauncher to listOf(
            "launch_app", "list_installed_apps", "list_app_activities", "launch_activity", "open_url",
        ),
        LocalToolOption.Termux to listOf("termux_run_command", "transcribe_audio_file", "whisper_status"),
        LocalToolOption.NotificationListener to listOf(
            "list_recent_notifications", "list_active_notifications", "dismiss_notification",
            "notification_action_click", "notification_reply", "notification_status",
        ),
        LocalToolOption.Files to listOf(
            "sdcard_list_files", "sdcard_read_file", "write_text_file", "sdcard_write_binary_file",
            "sdcard_delete_file", "sdcard_move_file", "sdcard_copy_file", "sdcard_create_directory",
            "sdcard_file_info", "sdcard_find_files", "show_image", "open_file",
            "sdcard_batch_copy", "sdcard_batch_move", "sdcard_batch_delete",
        ),
        LocalToolOption.SystemIntents to listOf(
            "create_calendar_event", "create_contact", "send_email_intent", "send_sms_intent",
            "open_wifi_settings", "show_location_on_map",
        ),
        LocalToolOption.Nfc to listOf("nfc_read_tag", "nfc_write_tag"),
        LocalToolOption.ExternalStorage to listOf(
            "list_storage_volumes", "list_granted_directories", "grant_directory_access",
        ),
    )

    @Test
    fun `every local tool option mounted for a capability pack is authorized for that pack`() {
        val mappedOptions = mutableSetOf<LocalToolOption>()
        for (pack in CapabilityPack.entries) {
            val options = CapabilityPackCatalog.localToolOptionsFor(setOf(pack))
            for (option in options) {
                mappedOptions += option
                val tools = toolsByOption[option]
                assertTrue(
                    "Test map is missing concrete tools for $option mounted by ${pack.wire}",
                    tools != null && tools.isNotEmpty(),
                )
                for (tool in tools.orEmpty()) {
                    if (tool == "browser_get_cookies") {
                        // Explicitly denied everywhere (auth-state exfiltration surface).
                        assertFalse(
                            "browser_get_cookies must never be authorized",
                            CapabilityPackCatalog.isToolAllowedForPacks(tool, setOf(pack)),
                        )
                        continue
                    }
                    assertTrue(
                        "Tool '$tool' is mounted by option $option for ${pack.wire} " +
                            "but isToolAllowedForPacks returned false",
                        CapabilityPackCatalog.isToolAllowedForPacks(tool, setOf(pack)),
                    )
                    assertTrue(
                        "Worker catalog for ${pack.wire} must include '$tool'",
                        tool in CapabilityPackCatalog.workerToolsForPack(pack) ||
                            tool in CapabilityPackCatalog.BASELINE_WEB_READ_TOOLS,
                    )
                    assertEqualsPackOwnership(pack, tool)
                }
            }
        }
        assertEquals(
            "Every worker-mounted option must be covered by this consistency test",
            CapabilityPack.entries.flatMap { CapabilityPackCatalog.localToolOptionsFor(setOf(it)) }.toSet(),
            mappedOptions,
        )
    }

    private fun assertEqualsPackOwnership(pack: CapabilityPack, tool: String) {
        val owner = CapabilityPackCatalog.owningPackFor(tool)
        if (tool in CapabilityPackCatalog.BASELINE_WEB_READ_TOOLS) {
            // Baseline tools are available without a pack and are not pack-owned.
            assertTrue(owner == null || owner == pack)
            return
        }
        assertTrue(
            "Tool '$tool' mounted for ${pack.wire} must be owned by that pack (owner=$owner)",
            owner == pack,
        )
    }

    @Test
    fun `write_text_file is authorized and advertised for PHONE_DAILY only`() {
        assertTrue("write_text_file" in CapabilityPackCatalog.PHONE_DAILY_EXACT_TOOLS)
        assertTrue("write_text_file" in CapabilityPackCatalog.workerToolsForPack(CapabilityPack.PHONE_DAILY))
        assertTrue(
            CapabilityPackCatalog.isToolAllowedForPacks(
                "write_text_file",
                setOf(CapabilityPack.PHONE_DAILY),
            ),
        )
        assertFalse(CapabilityPackCatalog.isToolAllowedForPacks("write_text_file", emptySet()))
        assertFalse(
            CapabilityPackCatalog.isToolAllowedForPacks(
                "write_text_file",
                setOf(CapabilityPack.WORKSPACE, CapabilityPack.BROWSER_INTERACT),
            ),
        )
        assertTrue(
            LocalToolOption.Files in CapabilityPackCatalog.localToolOptionsFor(setOf(CapabilityPack.PHONE_DAILY)),
        )
    }

    @Test
    fun `scratch shell is a conditional task tool and never owned by WORKSPACE`() {
        assertEquals("workspace_scratch_shell", SCRATCH_SHELL)
        assertTrue(CapabilityPackCatalog.isToolAllowedForPacks(SCRATCH_SHELL, emptySet()))
        assertFalse(
            "scratch must not be authorized when WORKSPACE is granted",
            CapabilityPackCatalog.isToolAllowedForPacks(SCRATCH_SHELL, setOf(CapabilityPack.WORKSPACE)),
        )
        assertNull(CapabilityPackCatalog.owningPackFor(SCRATCH_SHELL))
        assertFalse(SCRATCH_SHELL in CapabilityPackCatalog.workerToolsForPack(CapabilityPack.WORKSPACE))
        val catalog = CapabilityPackCatalog.describeWorkerTools(emptySet())
        assertTrue(catalog.contains("conditional task-only shell"))
        assertTrue(catalog.contains(SCRATCH_SHELL))
    }

    @Test
    fun `scratchShellAvailable enforces the single runtime gate matrix`() {
        val globalWorkspace = setOf(CapabilityPack.WORKSPACE)
        // Positive: active task, global WORKSPACE on, task lacks WORKSPACE, bound workspace READY.
        assertTrue(
            CapabilityPackCatalog.scratchShellAvailable(
                isActiveTask = true,
                globalEnabledPacks = globalWorkspace,
                effectiveTaskPacks = emptySet(),
                boundWorkspaceReady = true,
            ),
        )
        // Inactive rows (Cron LLM registrations, finished tasks) never report scratch.
        assertFalse(
            CapabilityPackCatalog.scratchShellAvailable(
                isActiveTask = false,
                globalEnabledPacks = globalWorkspace,
                effectiveTaskPacks = emptySet(),
                boundWorkspaceReady = true,
            ),
        )
        // Global WORKSPACE off keeps fail-closed even for active tasks.
        assertFalse(
            CapabilityPackCatalog.scratchShellAvailable(
                isActiveTask = true,
                globalEnabledPacks = emptySet(),
                effectiveTaskPacks = emptySet(),
                boundWorkspaceReady = true,
            ),
        )
        // Task granted WORKSPACE uses full workspace tools, not scratch.
        assertFalse(
            CapabilityPackCatalog.scratchShellAvailable(
                isActiveTask = true,
                globalEnabledPacks = globalWorkspace,
                effectiveTaskPacks = setOf(CapabilityPack.WORKSPACE),
                boundWorkspaceReady = true,
            ),
        )
        // Scratch depends on a bound READY workspace.
        assertFalse(
            CapabilityPackCatalog.scratchShellAvailable(
                isActiveTask = true,
                globalEnabledPacks = globalWorkspace,
                effectiveTaskPacks = emptySet(),
                boundWorkspaceReady = false,
            ),
        )
    }

    @Test
    fun `browser write tools require BROWSER_INTERACT even though browser option is baseline`() {
        for (tool in BrowserToolDefaults.WRITE_TOOLS) {
            assertTrue(
                "browser write tool $tool must be allowed with BROWSER_INTERACT",
                CapabilityPackCatalog.isToolAllowedForPacks(tool, setOf(CapabilityPack.BROWSER_INTERACT)),
            )
            assertFalse(
                "browser write tool $tool must be denied without BROWSER_INTERACT",
                CapabilityPackCatalog.isToolAllowedForPacks(tool, setOf(CapabilityPack.PHONE_DAILY)),
            )
        }
    }
}
