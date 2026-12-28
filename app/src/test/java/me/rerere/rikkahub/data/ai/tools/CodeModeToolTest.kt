package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CodeModeToolTest {

    private fun dummyTool(
        name: String,
        desc: String = "desc for $name",
        approval: Boolean = false,
        paramName: String? = null,
    ) = Tool(
        name = name,
        description = desc,
        parameters = {
            if (paramName != null) {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        put(paramName, buildJsonObject { put("type", "string") })
                    },
                    required = listOf(paramName),
                )
            } else {
                InputSchema.Obj(properties = buildJsonObject {})
            }
        },
        needsApproval = { approval },
        execute = { emptyList() },
    )

    @Test
    fun `isCodeModeTool excludes workspace, memory, termux, and core meta tools`() {
        assertFalse(isCodeModeTool("workspace_shell"))
        assertFalse(isCodeModeTool("workspace_read_file"))
        assertFalse(isCodeModeTool("workspace_write_file"))
        assertFalse(isCodeModeTool("workspace_edit_file"))
        assertFalse(isCodeModeTool("workspace_export_to_downloads"))
        assertFalse(isCodeModeTool("memory_tool"))
        assertFalse(isCodeModeTool("termux_run_command"))
        assertFalse(isCodeModeTool("transcribe_audio_file"))
        assertFalse(isCodeModeTool("whisper_status"))
        assertFalse(isCodeModeTool("ask_user"))
        assertFalse(isCodeModeTool(CODE_MODE_TOOL_NAME))

        // Android device tools and MCP tools belong in code_mode.
        assertTrue(isCodeModeTool("sdcard_read_file"))
        assertTrue(isCodeModeTool("clipboard_tool"))
        assertTrue(isCodeModeTool("launch_app"))
        assertTrue(isCodeModeTool("browser_open"))
        assertTrue(isCodeModeTool("schedule_job"))
        assertTrue(isCodeModeTool("get_battery_status"))
        assertTrue(isCodeModeTool("mcp__srv1_github__list_issues"))
    }

    @Test
    fun `system prompt fully exposes search_tools and configured initial tools, lists others by name only`() {
        val timeTool = dummyTool("get_time_info", desc = "Get device time")
        val clipTool = dummyTool("clipboard_tool", desc = "Read or write clipboard", paramName = "action")
        val batteryTool = dummyTool("get_battery_status", desc = "Battery details secret-desc")
        val mcpTool = dummyTool("mcp__srv_git__list_repos", desc = "List git repos secret-desc", paramName = "org")

        val prompt = buildCodeModeSystemPrompt(
            codemodeTools = listOf(timeTool, clipTool, batteryTool, mcpTool),
            initialExposedToolNames = setOf("get_time_info", "clipboard_tool"),
        )

        // search_tools is always fully documented inside code_mode.
        assertTrue(prompt.contains("tools.search_tools(args)"))
        // Configured initial exposed tools show description + parameter schema.
        assertTrue(prompt.contains("tools.get_time_info(args)"))
        assertTrue(prompt.contains("tools.clipboard_tool(args)"))
        assertTrue(prompt.contains("\"action\""))
        // Other tools are listed by name only (no full description or parameter schema).
        assertTrue(prompt.contains("get_battery_status"))
        assertTrue(prompt.contains("mcp__srv_git__list_repos"))
        assertFalse(prompt.contains("Battery details secret-desc"))
        assertFalse(prompt.contains("List git repos secret-desc"))
        assertTrue(prompt.contains("async`/`await"))
        assertTrue(prompt.contains("`TextEncoder`/`TextDecoder`"))
        assertTrue(prompt.contains("`fetch` returns a Promise"))
        assertTrue(prompt.contains("private/loopback/link-local"))
        assertTrue(prompt.contains("No file/content URL or filesystem API exists"))
        assertFalse(prompt.contains("do NOT use `async`/`await`"))
    }

    @Test
    fun `static approval analyzer allows read-only and search scripts, gates side-effecting and dynamic calls`() {
        val tools = mapOf(
            "get_time_info" to dummyTool("get_time_info", approval = false),
            "get_battery_status" to dummyTool("get_battery_status", approval = false),
            "send_sms" to dummyTool("send_sms", approval = true),
            "sdcard_read_file" to dummyTool("sdcard_read_file", approval = true),
        )

        // Pure JS and search_tools need no approval.
        assertFalse(CodeModeApprovalAnalyzer.requiresApproval("1 + 2", tools, { false }))
        assertFalse(
            CodeModeApprovalAnalyzer.requiresApproval(
                """tools.search_tools({ query: "sdcard" })""",
                tools,
                { false },
            )
        )
        // Read-only tools need no approval.
        assertFalse(
            CodeModeApprovalAnalyzer.requiresApproval(
                """const t = tools.get_time_info(); const b = tools.get_battery_status(); return { t, b };""",
                tools,
                { false },
            )
        )
        // Approval-gated tool triggers approval unless auto-approved.
        assertTrue(
            CodeModeApprovalAnalyzer.requiresApproval(
                """tools.sdcard_read_file({ path: "/sdcard/note.txt" })""",
                tools,
                { false },
            )
        )
        assertFalse(
            CodeModeApprovalAnalyzer.requiresApproval(
                """tools.sdcard_read_file({ path: "/sdcard/note.txt" })""",
                tools,
                { it == "sdcard_read_file" },
            )
        )
        // Dynamic bracket/call dispatch requires approval when any gated tool exists.
        assertTrue(
            CodeModeApprovalAnalyzer.requiresApproval(
                """tools["send" + "_sms"]({ to: "123", body: "hi" })""",
                tools,
                { false },
            )
        )
        assertTrue(
            CodeModeApprovalAnalyzer.requiresApproval(
                """callTool("send_sms", { to: "123", body: "hi" })""",
                tools,
                { false },
            )
        )
    }

    @Test
    fun `execution wrapper preserves completion values, returns, and top-level await`() {
        val expression = buildCodeModeExecutionScript("const x = 2; x + 1")
        assertTrue(expression.contains("return eval(\"const x = 2; x + 1\")"))
        assertTrue(expression.contains("status: \"fulfilled\""))

        val functionBody = buildCodeModeExecutionScript("await sleep(1); return 42", "return outside function")
        assertTrue(functionBody.contains("await sleep(1); return 42"))
        assertFalse(functionBody.contains("return eval("))

        val awaitedExpression = buildCodeModeExecutionScript("await Promise.resolve(42)", "await outside function")
        assertTrue(awaitedExpression.contains("return (\nawait Promise.resolve(42)\n)"))

        // Multi-statement top-level await and trailing-semicolon await expression
        val multiStmtAwait = buildCodeModeExecutionScript(
            "const r = await fetch(u); return await r.text();",
            "expecting ';'",
        )
        assertFalse(multiStmtAwait.contains("return (\nconst r ="))
        assertTrue(multiStmtAwait.contains("(async function() {\nconst r = await fetch(u); return await r.text();\n})()"))

        val semiAwait = buildCodeModeExecutionScript("await sleep(10);", "expecting ';'")
        assertTrue(semiAwait.contains("return (\nawait sleep(10)\n)"))

        // Live probe-compile selector picks expression vs body cleanly
        val selectedBody = selectCodeModeUserProgram("const x = await sleep(1); return x;") { candidate ->
            candidate.startsWith("(async function() {\n")
        }
        assertEquals("(async function() {\nconst x = await sleep(1); return x;\n})()", selectedBody)
    }

    @Test
    fun `static approval analyzer gates global fetch when enabled and respects web_fetch auto-approval`() {
        val tools = mapOf(
            "get_time_info" to dummyTool("get_time_info", approval = false),
            "web_fetch" to dummyTool("web_fetch", approval = true),
        )
        assertTrue(
            CodeModeApprovalAnalyzer.requiresApproval(
                code = """const r = await fetch("https://example.com"); return await r.text();""",
                codemodeTools = tools,
                isInnerToolAutoApproved = { false },
                allowFetch = true,
            )
        )
        assertFalse(
            CodeModeApprovalAnalyzer.requiresApproval(
                code = """const r = await fetch("https://example.com"); return await r.text();""",
                codemodeTools = tools,
                isInnerToolAutoApproved = { it == "web_fetch" },
                allowFetch = true,
            )
        )
        assertFalse(
            CodeModeApprovalAnalyzer.requiresApproval(
                code = """const x = 1 + 2; x""",
                codemodeTools = tools,
                isInnerToolAutoApproved = { false },
                allowFetch = true,
            )
        )
    }

    @Test
    fun `formatCodeModeInvocationSummary formats opencode-style call line and redacts secrets`() {
        val args = buildJsonObject {
            put("method", "GET")
            put("url", "https://huggingface.co/api/models?search=facexlib&limit=8")
            put("api_key", "super-secret-value")
        }
        val redacted = redactCodeModeTraceArgs(args)
        val line = formatCodeModeInvocationSummary("web_fetch", redacted)
        assertTrue(line.startsWith("web_fetch ["))
        assertTrue(line.contains("method=GET"))
        assertTrue(line.contains("url=https://huggingface.co/api/models?search=facexlib&limit=8"))
        assertTrue(line.contains("api_key=***"))
        assertFalse(line.contains("super-secret-value"))

        assertEquals("get_battery_status", formatCodeModeInvocationSummary("get_battery_status", buildJsonObject {}))
    }

    @Test
    fun `inner tool approval allows gated tools only with an explicit grant or full access`() {
        // Manual and auto-review modes (allowCodeModeInnerTools = false): gated tool without user approval is blocked.
        assertFalse(
            isCodeModeInnerToolAllowed(
                toolName = "scan_media",
                needsApproval = true,
                approvedByUser = false,
                allowCodeModeInnerTools = false,
                isHeadless = false,
                isInnerToolAutoApproved = { false },
            )
        )
        // FULL_ACCESS (allowCodeModeInnerTools = true): passes without user prompt.
        assertTrue(
            isCodeModeInnerToolAllowed(
                toolName = "scan_media",
                needsApproval = true,
                approvedByUser = false,
                allowCodeModeInnerTools = true,
                isHeadless = false,
                isInnerToolAutoApproved = { false },
            )
        )
        for (name in listOf("web_fetch", "mcp_add", "browser_eval_js", "mcp_set_enabled")) {
            assertFalse(isCodeModeInnerToolAllowed(name, true, false, false, false) { false })
            if (name == "web_fetch") {
                assertTrue(isCodeModeInnerToolAllowed(name, true, true, false, false) { false })
            } else {
                // NO_ALWAYS_ALLOW tools require direct per-call confirmation; approving the outer
                // code_mode script or an allow-list grant must not silently approve them.
                assertFalse(isCodeModeInnerToolAllowed(name, true, true, false, false) { false })
                assertFalse(isCodeModeInnerToolAllowed(name, true, false, false, false) { true })
            }
        }
        // Even NO_ALWAYS_ALLOW tools pass under FULL_ACCESS (hardline guard runs before this).
        assertTrue(
            isCodeModeInnerToolAllowed(
                toolName = "mcp_add",
                needsApproval = true,
                approvedByUser = false,
                allowCodeModeInnerTools = true,
                isHeadless = false,
                isInnerToolAutoApproved = { false },
            )
        )
    }

    @Test
    fun `trace redaction recursively masks nested secrets env and URL tokens`() {
        val args = kotlinx.serialization.json.Json.parseToJsonElement(
            """
            {
              "outer": {"api_key": "SECRET_NESTED", "safe": "kept"},
              "items": [{"token": "SECRET_LIST"}],
              "env": {"PATH": "/bin", "GITHUB_TOKEN": "SECRET_ENV"},
              "headers": [{"name": "Authorization", "value": "Bearer SECRET_HEADER"}],
              "url": "https://example.com/a?token=SECRET_URL_TOKEN&q=kept",
              "long": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
            }
            """.trimIndent()
        ).let { it as kotlinx.serialization.json.JsonObject }
        val redacted = redactCodeModeTraceArgs(args)
        val encoded = redacted.toString()
        for (secret in listOf("SECRET_NESTED", "SECRET_LIST", "SECRET_ENV", "SECRET_HEADER", "SECRET_URL_TOKEN")) {
            assertFalse("leaked $secret", encoded.contains(secret))
        }
        assertTrue(encoded.contains("kept"))
        assertTrue(encoded.contains("PATH")) // env keys kept, values masked
        assertFalse(encoded.contains("/bin"))
        val longValue = (redacted["long"] as kotlinx.serialization.json.JsonPrimitive).content
        assertTrue(longValue.length <= 201)
    }

    @Test
    fun `static approval analyzer catches optional chaining aliases and destructuring`() {
        val tools = mapOf(
            "get_time_info" to dummyTool("get_time_info", approval = false),
            "send_sms" to dummyTool("send_sms", approval = true),
        )
        assertTrue(
            CodeModeApprovalAnalyzer.requiresApproval(
                """tools?.send_sms({ to: "1", body: "x" })""",
                tools,
                { false },
            )
        )
        assertTrue(
            CodeModeApprovalAnalyzer.requiresApproval(
                """const t = tools; t.send_sms({ to: "1", body: "x" })""",
                tools,
                { false },
            )
        )
        assertTrue(
            CodeModeApprovalAnalyzer.requiresApproval(
                """let t; t = tools; t["send" + "_sms"]({})""",
                tools,
                { false },
            )
        )
        assertTrue(
            CodeModeApprovalAnalyzer.requiresApproval(
                """const { send_sms } = tools; send_sms({})""",
                tools,
                { false },
            )
        )
        assertTrue(
            CodeModeApprovalAnalyzer.requiresApproval(
                """const { ...all } = tools; all.send_sms({})""",
                tools,
                { false },
            )
        )
        assertTrue(
            CodeModeApprovalAnalyzer.requiresApproval(
                """globalThis.tools?.send_sms({})""",
                tools,
                { false },
            )
        )
        // Read-only tools through an alias still stay approval-free.
        assertFalse(
            CodeModeApprovalAnalyzer.requiresApproval(
                """const t = tools; t?.get_time_info({})""",
                tools,
                { false },
            )
        )
    }

    @Test
    fun `interrupt gate remembers cancellation before install and aborts worker before evaluate`() {
        val gate = CodeModeInterruptGate()
        gate.cancel()
        var interrupts = 0
        assertTrue(gate.isCancelled())
        assertFalse(
            "install must report already-cancelled and interrupt immediately",
            gate.install { interrupts++ },
        )
        assertEquals(1, interrupts)
        // Repeated cancel is idempotent; install still stays false without duplicate interrupts.
        gate.cancel()
        assertFalse(gate.install { interrupts++ })
        assertEquals(1, interrupts)
    }

    @Test
    fun `interrupt gate forwards cancellation after install exactly once`() {
        val gate = CodeModeInterruptGate()
        var interrupts = 0
        assertFalse(gate.isCancelled())
        assertTrue(gate.install { interrupts++ })
        assertEquals(0, interrupts)
        gate.cancel()
        assertEquals(1, interrupts)
        assertTrue(gate.isCancelled())
    }

    @Test
    fun `runtime cancel before interrupt install is compensated immediately after install`() {
        val gate = CodeModeInterruptGate()
        val runtime = CodeModeRuntimeControl(
            deadlineMs = System.currentTimeMillis() + 5_000L,
            fetchEnabled = false,
            onCancel = { gate.cancel() },
        )
        runtime.cancel()
        assertTrue(runtime.isCancelled())
        var interrupts = 0
        assertFalse(gate.install { interrupts++ })
        assertEquals(1, interrupts)
    }
}
