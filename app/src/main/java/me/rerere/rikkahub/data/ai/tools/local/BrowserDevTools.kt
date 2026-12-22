package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.browser.BrowserAiActionKind
import me.rerere.rikkahub.browser.BrowserController
import me.rerere.rikkahub.browser.BrowserControllerHandle
import me.rerere.rikkahub.browser.BrowserTabInfo
import me.rerere.rikkahub.browser.BrowserToolDefaults
import me.rerere.rikkahub.browser.HeadlessBrowserSession
import me.rerere.rikkahub.browser.HeadlessBrowserSessionPool
import me.rerere.rikkahub.browser.awaitReadyState
import me.rerere.rikkahub.browser.handleHeadlessBindFailure
import me.rerere.rikkahub.browser.evaluateJavascriptAsync
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext

private val SNAPSHOT_UID_REGEX = Regex("^@?(e\\d+)$")

/**
 * Resolves either a snapshot handle (`@e12` or `e12` returned by `browser_snapshot`) into its
 * `data-rikka-uid` CSS selector, or passes a normal CSS selector through unchanged.
 */
internal fun resolveBrowserSelector(rawSelector: String): String {
    val trimmed = rawSelector.trim()
    val match = SNAPSHOT_UID_REGEX.matchEntire(trimmed)
    return if (match != null) {
        """[data-rikka-uid="${match.groupValues[1]}"]"""
    } else {
        trimmed
    }
}

private fun resolveCallerConversationId(invocationContext: ToolInvocationContext?): String? =
    if (invocationContext == null) BrowserController.activeConversationId() else invocationContext.callerConversationId

private fun resolveAllowCookies(invocationContext: ToolInvocationContext?): Boolean {
    invocationContext ?: return false
    return invocationContext.isToolAuthorized?.invoke("browser_click")
        ?: invocationContext.allowBrowserInteract
}

private fun resolveSession(invocationContext: ToolInvocationContext?): Pair<String, HeadlessBrowserSession>? {
    val preferred = resolveCallerConversationId(invocationContext) ?: return null
    return HeadlessBrowserSessionPool.findForConversation(preferred)?.also {
        BrowserController.markHeadlessActivity(it.first)
    }
}

private suspend fun withToolController(
    invocationContext: ToolInvocationContext?,
    block: suspend BrowserControllerHandle.WithControllerScope.() -> JsonObject,
): JsonObject {
    if (invocationContext == null) return BrowserControllerHandle.withController(block = block)
    val convId = invocationContext.callerConversationId ?: return BrowserController.notOpenEnvelope()
    return BrowserControllerHandle.withController(callerConvId = convId, block = block)
}

private fun BrowserTabInfo.toJson(): JsonObject = buildJsonObject {
    put("id", id)
    put("index", index)
    put("url", url)
    put("title", title)
    put("active", isActive)
    userAgent?.let { put("user_agent", it) }
}

private fun textJson(obj: JsonObject): List<UIMessagePart> =
    listOf(UIMessagePart.Text(obj.toString()))

fun browserListTabsTool(invocationContext: ToolInvocationContext? = null): Tool = Tool(
    name = BrowserToolDefaults.LIST_TABS,
    description = "List all open tabs in the in-app Chromium browser ({tabs: [{id, index, url, title, active, user_agent}]}).",
    parameters = { InputSchema.Obj(properties = buildJsonObject { }) },
    execute = {
        val (_, session) = resolveSession(invocationContext)
            ?: return@Tool textJson(BrowserController.notOpenEnvelope())
        val tabs = session.listTabs()
        textJson(buildJsonObject {
            put("success", true)
            put("count", tabs.size)
            put("tabs", buildJsonArray { tabs.forEach { add(it.toJson()) } })
        })
    },
)

fun browserNewTabTool(context: Context, invocationContext: ToolInvocationContext? = null): Tool = Tool(
    name = BrowserToolDefaults.NEW_TAB,
    description = "Open a new tab in the in-app Chromium browser. Supports optional url (http/https/about), select (default true), and user_agent (preset desktop/mobile/iphone/default or custom UA).",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("url", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional http(s) or about: URL to load in the new tab")
                })
                put("select", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Whether to switch focus to the new tab (default true)")
                })
                put("user_agent", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional User-Agent string or preset: desktop, mobile, iphone, default")
                })
            },
        )
    },
    execute = { input ->
        val obj = input.jsonObject
        val rawUrl = obj["url"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }
        val url = rawUrl?.let { u ->
            if (!u.contains("://") && !u.startsWith("about:", ignoreCase = true)) "https://$u" else u
        }
        val select = obj["select"]?.jsonPrimitive?.booleanOrNull ?: true
        val ua = obj["user_agent"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val callerConvId = resolveCallerConversationId(invocationContext)
            ?: return@Tool textJson(buildJsonObject {
                put("error", "missing_conversation_context")
                put("detail", "browser_new_tab requires a calling conversation id.")
            })
        val scheme = url?.let { Uri.parse(it).scheme?.lowercase() }
        if (scheme != null && scheme !in setOf("http", "https", "about")) {
            return@Tool textJson(buildJsonObject {
                put("error", "scheme_not_allowed")
                put("detail", "browser_new_tab only accepts http(s) and about: URLs; got '$scheme'")
            })
        }
        if (!BrowserController.canBindHeadless(callerConvId)) {
            return@Tool textJson(BrowserController.bindBusyEnvelope())
        }
        val allowCookies = resolveAllowCookies(invocationContext)
        val lease = HeadlessBrowserSessionPool.getOrCreateWithLease(context, callerConvId)
        if (!BrowserController.canBindHeadless(callerConvId)) {
            if (lease.created) HeadlessBrowserSessionPool.release(callerConvId)
            return@Tool textJson(BrowserController.bindBusyEnvelope())
        }
        val session = lease.session
        val (wasEmpty, firstWebView) = try {
            withContext(Dispatchers.Main) {
                val empty = session.listTabs().isEmpty() || session.willResetTabsForCookies(allowCookies)
                empty to session.start(
                    callerConvId,
                    initialUrl = url.takeIf { empty },
                    userAgent = ua.takeIf { empty },
                    allowCookies = allowCookies,
                )
            }
        } catch (t: Throwable) {
            if (lease.created) HeadlessBrowserSessionPool.release(callerConvId)
            throw t
        }
        if (!BrowserController.bindHeadless(callerConvId, firstWebView)) {
            handleHeadlessBindFailure(lease.created) {
                HeadlessBrowserSessionPool.release(callerConvId)
            }
            return@Tool textJson(BrowserController.bindBusyEnvelope())
        }
        BrowserController.startTaskWindow()
        val created = if (wasEmpty) {
            withContext(Dispatchers.Main) { session.listTabs().firstOrNull() }
        } else {
            withContext(Dispatchers.Main) {
                session.newTab(url = url, select = select, userAgent = ua)
            }
        } ?: return@Tool textJson(buildJsonObject {
            put("error", "tab_limit_reached")
            put("detail", "Maximum number of concurrent tabs reached. Close an unused tab first.")
        })
        if (!url.isNullOrBlank() && select) {
            withTimeoutOrNull(8_000L) {
                BrowserControllerHandle.withController(callerConvId) {
                    webView.awaitReadyState(8_000L)
                    buildJsonObject { put("ok", true) }
                }
            }
        }
        val tabs = withContext(Dispatchers.Main) { session.listTabs() }
        val updated = tabs.firstOrNull { it.id == created.id } ?: created
        textJson(buildJsonObject {
            put("success", true)
            put("tab", updated.toJson())
            put("tab_count", tabs.size)
        })
    },
)

fun browserSelectTabTool(invocationContext: ToolInvocationContext? = null): Tool = Tool(
    name = BrowserToolDefaults.SELECT_TAB,
    description = "Switch the active tab in the in-app browser by tab id (e.g. 'tab-2') or 0-based index.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("tab", buildJsonObject {
                    put("type", "string")
                    put("description", "Tab id (e.g. 'tab-1') or 0-based index (e.g. '0')")
                })
            },
            required = listOf("tab"),
        )
    },
    execute = { input ->
        val tabKey = input.jsonObject["tab"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: return@Tool textJson(buildJsonObject {
                put("error", "missing_arg")
                put("detail", "tab id or index is required")
            })
        val (_, session) = resolveSession(invocationContext)
            ?: return@Tool textJson(BrowserController.notOpenEnvelope())
        val selected = withContext(Dispatchers.Main) { session.selectTab(tabKey) }
            ?: return@Tool textJson(buildJsonObject {
                put("error", "tab_not_found")
                put("detail", "No tab matching '$tabKey'")
                put("tabs", buildJsonArray { session.listTabs().forEach { add(it.toJson()) } })
            })
        textJson(buildJsonObject {
            put("success", true)
            put("active_tab", selected.toJson())
        })
    },
)

fun browserCloseTabTool(invocationContext: ToolInvocationContext? = null): Tool = Tool(
    name = BrowserToolDefaults.CLOSE_TAB,
    description = "Close a tab by id or 0-based index. If omitted, closes the currently active tab.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("tab", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional tab id or 0-based index; defaults to active tab")
                })
            },
        )
    },
    execute = { input ->
        val (convId, session) = resolveSession(invocationContext)
            ?: return@Tool textJson(BrowserController.notOpenEnvelope())
        val tabKey = input.jsonObject["tab"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: session.activeTabId()
            ?: return@Tool textJson(BrowserController.notOpenEnvelope())
        val (closed, nextActive) = withContext(Dispatchers.Main) { session.closeTab(tabKey) }
        if (!closed) {
            return@Tool textJson(buildJsonObject {
                put("error", "tab_not_found")
                put("detail", "No tab matching '$tabKey'")
            })
        }
        if (nextActive == null) {
            HeadlessBrowserSessionPool.release(convId)
        }
        textJson(buildJsonObject {
            put("success", true)
            put("remaining_tabs", session.listTabs().size)
            nextActive?.let { put("active_tab", it.toJson()) }
        })
    },
)

fun browserSetUserAgentTool(invocationContext: ToolInvocationContext? = null): Tool = Tool(
    name = BrowserToolDefaults.SET_USER_AGENT,
    description = "Change the browser User-Agent string. Accepts preset ('desktop', 'mobile', 'iphone', 'default') or any custom UA string, with optional apply_all_tabs and reload.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("user_agent", buildJsonObject {
                    put("type", "string")
                    put("description", "Preset ('desktop', 'mobile', 'iphone', 'default') or a full custom User-Agent string")
                })
                put("apply_all_tabs", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Apply to all open tabs instead of just the active tab (default false)")
                })
                put("reload", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Reload the page immediately after changing User-Agent (default true)")
                })
            },
            required = listOf("user_agent"),
        )
    },
    execute = { input ->
        val obj = input.jsonObject
        val ua = obj["user_agent"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: return@Tool textJson(buildJsonObject {
                put("error", "missing_arg")
                put("detail", "user_agent is required")
            })
        val applyAll = obj["apply_all_tabs"]?.jsonPrimitive?.booleanOrNull ?: false
        val reload = obj["reload"]?.jsonPrimitive?.booleanOrNull ?: true
        val (_, session) = resolveSession(invocationContext)
            ?: return@Tool textJson(BrowserController.notOpenEnvelope())
        val applied = withContext(Dispatchers.Main) {
            session.setUserAgent(uaOrPreset = ua, applyToAllTabs = applyAll, reload = reload)
        } ?: return@Tool textJson(BrowserController.notOpenEnvelope())
        if (reload) {
            withTimeoutOrNull(8_000L) {
                withToolController(invocationContext) {
                    webView.awaitReadyState(8_000L)
                    buildJsonObject { put("ok", true) }
                }
            }
        }
        textJson(buildJsonObject {
            put("success", true)
            put("user_agent", applied)
            put("reloaded", reload)
        })
    },
)

fun browserScreenshotTool(
    context: Context,
    invocationContext: ToolInvocationContext? = null,
): Tool = Tool(
    name = BrowserToolDefaults.SCREENSHOT,
    description = "Capture a PNG screenshot of the active browser tab (including canvas elements). Returns the image inline for vision models plus the saved file path.",
    parameters = { InputSchema.Obj(properties = buildJsonObject { }) },
    execute = {
        val (_, session) = resolveSession(invocationContext)
            ?: return@Tool textJson(BrowserController.notOpenEnvelope())
        val actionId = BrowserController.beginAction(BrowserAiActionKind.SCREENSHOT, session.listTabs().firstOrNull { it.isActive }?.url)
        var completed = false
        try {
            val shot = withTimeoutOrNull(15_000L) {
                session.captureActiveScreenshot(context.applicationContext ?: context)
            }
            BrowserController.completeAction(actionId, shot != null)
            completed = true
            if (shot == null) {
                return@Tool textJson(buildJsonObject {
                    put("error", "screenshot_failed")
                    put("detail", "Unable to capture screenshot of the active tab.")
                })
            }
            val envelope = buildJsonObject {
                put("success", true)
                put("path", shot.file.absolutePath)
                put("width", shot.width)
                put("height", shot.height)
                put("url", shot.url)
                put("title", shot.title)
            }
            val canSee = invocationContext?.modelCanSeeImages ?: true
            if (canSee) {
                listOf(
                    UIMessagePart.Text(envelope.toString()),
                    UIMessagePart.Image(url = "file://${shot.file.absolutePath}"),
                )
            } else {
                listOf(UIMessagePart.Text(envelope.toString()))
            }
        } finally {
            // A coroutine cancellation while withTimeoutOrNull is suspended skips the line
            // above; always clear the RUNNING action so the AI stripe cannot stick forever.
            if (!completed) BrowserController.completeAction(actionId, false)
        }
    },
)

fun browserSnapshotTool(invocationContext: ToolInvocationContext? = null): Tool = Tool(
    name = BrowserToolDefaults.SNAPSHOT,
    description = "Capture a Chrome-DevTools-style interactive accessibility/DOM snapshot of the current page. Assigns short handles (@e1, @e2, ...) to interactive elements that can be passed directly as `selector` to browser_click / browser_type / browser_select.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("max_elements", buildJsonObject {
                    put("type", "integer")
                    put("description", "Max interactive elements to return (default 80, max 200)")
                })
            },
        )
    },
    execute = { input ->
        val maxElements = (input.jsonObject["max_elements"]?.jsonPrimitive?.intOrNull ?: 80).coerceIn(10, 200)
        val out = withTimeoutOrNull(15_000L) {
            withToolController(invocationContext) {
                val js = """(function(){
                    try {
                      var nodes = document.querySelectorAll('a[href],button,input,textarea,select,[role="button"],[role="link"],[role="textbox"],[role="checkbox"],[role="radio"],[role="tab"],[contenteditable="true"],summary');
                      var out = [];
                      var seq = 0;
                      for (var i = 0; i < nodes.length && out.length < $maxElements; i++) {
                        var el = nodes[i];
                        var rect = el.getBoundingClientRect();
                        var st = window.getComputedStyle(el);
                        if (st.display === 'none' || st.visibility === 'hidden' || rect.width < 2 || rect.height < 2) continue;
                        seq++;
                        var uid = 'e' + seq;
                        el.setAttribute('data-rikka-uid', uid);
                        var tag = el.tagName.toLowerCase();
                        var role = el.getAttribute('role') || '';
                        var type = String(el.type || el.getAttribute('type') || '').toLowerCase();
                        var text = (el.innerText || el.getAttribute('aria-label') || el.getAttribute('title') || '').replace(/\s+/g,' ').trim().slice(0, 80);
                        var placeholder = (el.getAttribute('placeholder') || '').slice(0, 60);
                        var value = (tag === 'input' || tag === 'textarea' || tag === 'select')
                          ? (type === 'password' ? '***' : String(el.value || '').slice(0, 60))
                          : '';
                        var href = tag === 'a' ? (el.getAttribute('href') || '').slice(0, 120) : '';
                        out.push({
                          uid: '@' + uid,
                          tag: tag,
                          role: role,
                          type: type,
                          text: text,
                          placeholder: placeholder,
                          value: value,
                          href: href,
                          rect: [Math.round(rect.left), Math.round(rect.top), Math.round(rect.width), Math.round(rect.height)]
                        });
                      }
                      return JSON.stringify({
                        success: true,
                        url: location.href,
                        title: document.title || '',
                        count: out.length,
                        elements: out
                      });
                    } catch (e) {
                      return JSON.stringify({error: 'snapshot_failed', detail: String(e)});
                    }
                })()"""
                val raw = webView.evaluateJavascriptAsync(js)
                if (raw.isNullOrBlank() || raw == "null" || raw == "undefined") {
                    buildJsonObject { put("error", "snapshot_empty") }
                } else {
                    runCatching {
                        val unquoted = kotlinx.serialization.json.Json.decodeFromString<String>(raw)
                        kotlinx.serialization.json.Json.parseToJsonElement(unquoted).jsonObject
                    }.getOrElse {
                        buildJsonObject {
                            put("error", "snapshot_parse_failed")
                            put("detail", raw.take(200))
                        }
                    }
                }
            }
        } ?: buildJsonObject { put("error", "timeout") }
        textJson(out)
    },
)

fun browserConsoleMessagesTool(invocationContext: ToolInvocationContext? = null): Tool = Tool(
    name = BrowserToolDefaults.CONSOLE_MESSAGES,
    description = "Return recent JavaScript console messages (log/warning/error) captured from the active browser tab.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("level", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional filter: all, error, warning, log (default all)")
                })
                put("limit", buildJsonObject {
                    put("type", "integer")
                    put("description", "Max entries to return (default 50, max 100)")
                })
            },
        )
    },
    execute = { input ->
        val obj = input.jsonObject
        val level = obj["level"]?.jsonPrimitive?.contentOrNull
        val limit = obj["limit"]?.jsonPrimitive?.intOrNull ?: 50
        val (_, session) = resolveSession(invocationContext)
            ?: return@Tool textJson(BrowserController.notOpenEnvelope())
        val entries = session.consoleMessages(levelFilter = level, limit = limit)
        textJson(buildJsonObject {
            put("success", true)
            put("count", entries.size)
            put("messages", buildJsonArray {
                entries.forEach { e ->
                    add(buildJsonObject {
                        put("level", e.level)
                        put("message", e.message)
                        if (e.source.isNotBlank()) put("source", e.source)
                        if (e.line > 0) put("line", e.line)
                        put("timestamp_ms", e.timestampMs)
                    })
                }
            })
        })
    },
)

fun browserNetworkRequestsTool(invocationContext: ToolInvocationContext? = null): Tool = Tool(
    name = BrowserToolDefaults.NETWORK_REQUESTS,
    description = "Return recent fetch/XHR/resource network requests captured from the active browser tab.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("limit", buildJsonObject {
                    put("type", "integer")
                    put("description", "Max requests to return (default 40, max 100)")
                })
            },
        )
    },
    execute = { input ->
        val limit = input.jsonObject["limit"]?.jsonPrimitive?.intOrNull ?: 40
        val (_, session) = resolveSession(invocationContext)
            ?: return@Tool textJson(BrowserController.notOpenEnvelope())
        val out = runBoundedBrowserTool(BrowserToolDefaults.NETWORK_REQUESTS) {
            val entries = session.networkRequests(limit = limit)
            buildJsonObject {
                put("success", true)
                put("count", entries.size)
                put("requests", buildJsonArray {
                    entries.forEach { e ->
                        add(buildJsonObject {
                            put("url", e.url)
                            put("method", e.method)
                            put("status", e.status)
                            put("type", e.resourceType)
                            put("duration_ms", e.durationMs)
                        })
                    }
                })
            }
        }
        textJson(out)
    },
)
