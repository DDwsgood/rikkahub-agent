package me.rerere.rikkahub.data.ai.tools

/**
 * Tools that are NOT hosted inside `code_mode` and are therefore always exposed directly
 * to the agent on turn 1 whenever enabled (and excluded from the "Initial Exposed Tools"
 * settings page):
 * - Workspace tools (`workspace_*`)
 * - Memory tools (`memory_tool`)
 * - Termux tools (`termux_*`, `transcribe_audio_file`, `whisper_status`)
 * - Core agent / meta / search / skill tools (`ask_user`, `batch`, `code_mode`,
 *   `search_tools`, `eval_javascript`, `search_web`, `scrape_web`, `search_media`,
 *   `use_skill`, `skill_get_content`)
 */
internal val NON_CODEMODE_EXACT_TOOLS: Set<String> = setOf(
    "memory_tool",
    "memory_recall",
    "termux_run_command",
    "transcribe_audio_file",
    "whisper_status",
    "ask_user",
    "search_tools",
    CODE_MODE_TOOL_NAME,
    "search_web",
    "scrape_web",
    "search_media",
    "use_skill",
    "skill_get_content",
    // Bot task orchestration & worker lifecycle tools
    "task_dispatch",
    "task_list",
    "task_wait",
    "task_inspect",
    "task_steer",
    "task_answer",
    "task_cancel",
    "task_register_artifact",
    "task_fail",
    "task_ask_clarification",
    "task_request_capability",
    "workspace_status",
    "workspace_manage",
)

/**
 * Returns true if [toolName] belongs inside the `code_mode` restricted JS runtime
 * (MCP tools + Android-side device tools), and false if it is directly exposed to the
 * agent (workspace, memory, termux, core meta tools).
 */
internal fun isCodeModeTool(toolName: String): Boolean {
    if (toolName.startsWith("workspace_")) return false
    if (toolName.startsWith("termux_")) return false
    if (toolName in NON_CODEMODE_EXACT_TOOLS) return false
    return true
}

/**
 * Default set of codemode tool names whose full usage/schemas are exposed upfront inside
 * `code_mode` (alongside `tools.search_tools`, which is always fully exposed).
 * All other enabled Android device tools and MCP tools are listed by name only inside
 * `code_mode` and discovered via `tools.search_tools(...)`.
 */
internal val DEFAULT_INITIAL_EXPOSED_TOOLS: Set<String> = linkedSetOf(
    "get_time_info",
    "clipboard_tool",
)

/**
 * Resolves the effective initial exposed codemode tool set from Settings (`null` = defaults),
 * filtering out any non-codemode tools (workspace, memory, termux, etc.) that are always
 * exposed directly.
 */
internal fun effectiveInitialExposedTools(configured: Set<String>?): Set<String> =
    (configured ?: DEFAULT_INITIAL_EXPOSED_TOOLS).filterTo(linkedSetOf()) { isCodeModeTool(it) }

/**
 * Known built-in codemode tool names surfaced in Settings -> Initial Exposed Tools even
 * before `ToolRegistry` is populated by the first generation turn.
 *
 * Non-codemode tools (workspace, memory, termux, ask_user, batch, code_mode) are always
 * exposed directly and intentionally omitted here.
 */
internal val KNOWN_CONFIGURABLE_TOOLS: List<Pair<String, String>> = listOf(
    "get_time_info" to "misc",
    "clipboard_tool" to "misc",
    "sdcard_list_files" to "file",
    "sdcard_read_file" to "file",
    "sdcard_write_binary_file" to "file",
    "sdcard_delete_file" to "file",
    "sdcard_move_file" to "file",
    "sdcard_copy_file" to "file",
    "sdcard_create_directory" to "file",
    "sdcard_file_info" to "file",
    "sdcard_find_files" to "file",
    "sdcard_batch_copy" to "file",
    "sdcard_batch_move" to "file",
    "sdcard_batch_delete" to "file",
    "show_image" to "file",
    "open_file" to "file",
    "write_text_file" to "file",
    "launch_app" to "app",
    "list_installed_apps" to "app",
    "open_url" to "app",
    "browser_open" to "browser",
    "browser_get_text" to "browser",
    "schedule_job" to "cron",
    "list_jobs" to "cron",
    "get_battery_status" to "device",
    "get_wifi_info" to "device",
    "get_storage_info" to "storage",
    "web_fetch" to "misc",
    "web_extract" to "misc",
)
