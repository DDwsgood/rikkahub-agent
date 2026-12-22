package me.rerere.rikkahub.browser

/**
 * Authoritative list of the browser tools the LLM can drive, plus their default
 * enabled/disabled state. Read tools (cheap, don't touch the page) default ON;
 * write tools (mutate state, can be misused) default OFF; the loop-control tool
 * defaults ON because the AI can't escape the browser loop without it.
 *
 * [me.rerere.rikkahub.data.ai.tools.LocalTools] registration block gates per-tool
 * registration on these defaults via [BrowserPreferences.isToolEnabled].
 */
object BrowserToolDefaults {

    // --- Read & CDP-style Inspection / Tab tools (default ON) ---------------------------------
    const val OPEN = "browser_open"
    const val CURRENT_URL = "browser_current_url"
    const val GET_TEXT = "browser_get_text"
    const val GET_DOM = "browser_get_dom"
    const val GET_LINKS = "browser_get_links"
    const val GET_COOKIES = "browser_get_cookies"
    const val BACK = "browser_back"
    const val FORWARD = "browser_forward"
    const val WAIT_FOR = "browser_wait_for"
    const val LIST_TABS = "browser_list_tabs"
    const val NEW_TAB = "browser_new_tab"
    const val SELECT_TAB = "browser_select_tab"
    const val CLOSE_TAB = "browser_close_tab"
    const val SET_USER_AGENT = "browser_set_user_agent"
    const val SCREENSHOT = "browser_screenshot"
    const val SNAPSHOT = "browser_snapshot"
    const val CONSOLE_MESSAGES = "browser_console_messages"
    const val NETWORK_REQUESTS = "browser_network_requests"

    // --- Write tools (default OFF) -----------------------------------------------------------
    const val CLICK = "browser_click"
    const val TYPE = "browser_type"
    const val SCROLL = "browser_scroll"
    const val SUBMIT = "browser_submit"
    const val SELECT = "browser_select"
    const val PRESS_KEY = "browser_press_key"
    const val EVAL_JS = "browser_eval_js"
    const val HANDLE_DIALOG = "browser_handle_dialog"
    const val SET_VIEWPORT = "browser_set_viewport"
    /**
     * Token-cost optimisation pass — composite "click + read" tool. One round trip
     * instead of click → wait → get_text. Default OFF: it's still a write tool, the
     * click side carries the same trust footprint as plain browser_click.
     */
    const val CLICK_AND_READ = "browser_click_and_read"

    // --- Loop control (default ON) -----------------------------------------------------------
    const val DONE = "browser_done"

    val READ_TOOLS: Set<String> = setOf(
        OPEN, CURRENT_URL, GET_TEXT, GET_DOM, GET_LINKS, BACK, FORWARD, WAIT_FOR, SCROLL,
        LIST_TABS, NEW_TAB, SELECT_TAB, CLOSE_TAB, SET_USER_AGENT, SCREENSHOT, SNAPSHOT,
        CONSOLE_MESSAGES, NETWORK_REQUESTS,
    )

    val WRITE_TOOLS: Set<String> = setOf(
        CLICK, TYPE, SUBMIT, SELECT, PRESS_KEY, EVAL_JS, HANDLE_DIALOG, SET_VIEWPORT, CLICK_AND_READ,
    )

    /** High-sensitivity auth-state exfiltration surface — intentionally excluded from READ_TOOLS and disabled by default. */
    val SENSITIVE_TOOLS: Set<String> = setOf(GET_COOKIES)

    val LOOP_CONTROL_TOOLS: Set<String> = setOf(DONE)

    /** Stable display order for the Settings page. Read first, then write, then loop-control. */
    val ALL_TOOLS: List<String> = listOf(
        OPEN, LIST_TABS, NEW_TAB, SELECT_TAB, CLOSE_TAB, SET_USER_AGENT, SCREENSHOT, SNAPSHOT,
        CONSOLE_MESSAGES, NETWORK_REQUESTS,
        CURRENT_URL, GET_TEXT, GET_DOM, GET_LINKS, GET_COOKIES, BACK, FORWARD, WAIT_FOR,
        CLICK, TYPE, SCROLL, SUBMIT, SELECT, PRESS_KEY, EVAL_JS, HANDLE_DIALOG, SET_VIEWPORT, CLICK_AND_READ,
        DONE,
    )

    /**
     * Defaults baked in. Read tools + the loop-control tool default ON; write tools
     * default OFF — matches the spec's "highest-trust surface — user must explicitly
     * grant write access" rule.
     */
    val DEFAULT_ENABLED: Map<String, Boolean> = buildMap {
        READ_TOOLS.forEach { put(it, true) }
        LOOP_CONTROL_TOOLS.forEach { put(it, true) }
        WRITE_TOOLS.forEach { put(it, false) }
        SENSITIVE_TOOLS.forEach { put(it, false) }
    }

    enum class Category { READ, WRITE, LOOP_CONTROL }

    fun category(toolName: String): Category = when {
        toolName in WRITE_TOOLS -> Category.WRITE
        toolName in LOOP_CONTROL_TOOLS -> Category.LOOP_CONTROL
        else -> Category.READ
    }

    // --- Timeout settings (GitHub issue #4: user-configurable) -------------------------------
    //
    // The issue asked for "unlimited", but a truly unbounded task can wedge the Telegram bot
    // (it blocks on generation completing) and burn battery silently — see CLAUDE.md's "every
    // tool MUST have a hard timeout" rule. So instead of unlimited we expose a generous
    // configurable range with a hard ceiling. Input from the Settings UI is clamped to these
    // bounds via [clampPerToolTimeoutMs] / [clampSingleTaskTimeoutMs].

    /** Per-tool timeout (`withTimeoutOrNull` around each browser tool dispatch). */
    const val DEFAULT_PER_TOOL_TIMEOUT_MS = 30_000L
    const val MIN_PER_TOOL_TIMEOUT_MS = 10_000L          // 10 s
    const val MAX_PER_TOOL_TIMEOUT_MS = 600_000L         // 10 min

    /**
     * Idle timeout for an AI-driven headless browser task / pooled session. A task itself has
     * no total duration cap while active; after this much inactivity another conversation may
     * take over the browser and the idle session is released.
     */
    const val DEFAULT_SINGLE_TASK_TIMEOUT_MS = 300_000L  // 5 min
    const val MIN_SINGLE_TASK_TIMEOUT_MS = 60_000L       // 1 min
    const val MAX_SINGLE_TASK_TIMEOUT_MS = 3_600_000L    // 60 min

    /** Clamp a per-tool timeout (ms) into the supported range. */
    fun clampPerToolTimeoutMs(ms: Long): Long =
        ms.coerceIn(MIN_PER_TOOL_TIMEOUT_MS, MAX_PER_TOOL_TIMEOUT_MS)

    /** Clamp the task idle timeout (ms) into the supported range. */
    fun clampSingleTaskTimeoutMs(ms: Long): Long =
        ms.coerceIn(MIN_SINGLE_TASK_TIMEOUT_MS, MAX_SINGLE_TASK_TIMEOUT_MS)
}
