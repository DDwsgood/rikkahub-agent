package me.rerere.rikkahub.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

private val ALLOWED_SAVED_TEXT_VARS = mapOf(
    // Short, user-entered single-line fields kept across rotation; none can hold large pasted text.
    "pages/chat/ChatDrawer.kt" to setOf("drawerQuery"),
    "pages/extensions/QuickMessagesPage.kt" to setOf("quickMessageTitle"),
    "pages/extensions/skills/SkillDetailPage.kt" to setOf("fileName"),
    "pages/extensions/skills/SkillsPage.kt" to setOf("url"),
    "pages/extensions/workspace/WorkspaceDetailPage.kt" to setOf("url", "sha256"),
    "pages/extensions/workspace/WorkspacePage.kt" to setOf("name"),
)

/**
 * Static guard for R-21: large editable text must not go back into Compose saved state (the
 * Activity saved-state Bundle), which can trigger TransactionTooLargeException on rotation or
 * backgrounding. Content reloads from settings/disk instead.
 */
class LargeTextSavedStateGuardTest {
    private fun uiDirectory(): File = listOf(
        File("src/main/java/me/rerere/rikkahub/ui"),
        File("app/src/main/java/me/rerere/rikkahub/ui"),
    ).firstOrNull { it.isDirectory }
        ?: error("could not find UI source directory")

    private fun readUiSources(): Map<String, String> {
        val root = uiDirectory()
        return root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .associate { file ->
                file.relativeTo(root).path.replace(File.separatorChar, '/') to file.readText()
            }
    }

    private fun String.charAtOrNull(index: Int): Char? =
        if (index in 0 until length) this[index] else null

    private fun stripKotlinComments(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        while (i < source.length) {
            val c = source[i]
            val next = source.charAtOrNull(i + 1)
            when {
                c == '/' && next == '/' -> {
                    i += 2
                    while (i < source.length && source[i] != '\n') i++
                }

                c == '/' && next == '*' -> {
                    i += 2
                    while (i < source.length) {
                        if (source[i] == '*' && source.charAtOrNull(i + 1) == '/') {
                            i += 2
                            break
                        }
                        if (source[i] == '\n') out.append('\n')
                        i++
                    }
                }

                c == '"' && next == '"' && source.charAtOrNull(i + 2) == '"' -> {
                    out.append("\"\"\"")
                    i += 3
                    while (i < source.length) {
                        if (source[i] == '"' && source.charAtOrNull(i + 1) == '"' &&
                            source.charAtOrNull(i + 2) == '"'
                        ) {
                            out.append("\"\"\"")
                            i += 3
                            break
                        }
                        out.append(source[i])
                        i++
                    }
                }

                c == '"' -> {
                    out.append(c)
                    i++
                    while (i < source.length) {
                        val ch = source[i]
                        out.append(ch)
                        i++
                        if (ch == '\\' && i < source.length) {
                            out.append(source[i])
                            i++
                        } else if (ch == '"') {
                            break
                        }
                    }
                }

                c == '\'' -> {
                    out.append(c)
                    i++
                    while (i < source.length) {
                        val ch = source[i]
                        out.append(ch)
                        i++
                        if (ch == '\\' && i < source.length) {
                            out.append(source[i])
                            i++
                        } else if (ch == '\'') {
                            break
                        }
                    }
                }

                else -> {
                    out.append(c)
                    i++
                }
            }
        }
        return out.toString()
    }

    private fun extractCallArgument(source: String, openParenIndex: Int): String {
        var depth = 0
        var inString = false
        var escaped = false
        val start = openParenIndex + 1
        var i = openParenIndex
        while (i < source.length) {
            val ch = source[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inString = false
                }
            } else {
                when (ch) {
                    '"' -> inString = true
                    '(' -> depth++
                    ')' -> {
                        depth--
                        if (depth == 0) return source.substring(start, i)
                    }
                }
            }
            i++
        }
        return source.substring(start)
    }

    private fun looksLikeStringState(argument: String): Boolean {
        val trimmed = argument.trim()
        if (trimmed.isEmpty() || trimmed == "true" || trimmed == "false" || trimmed == "null") return false
        if (trimmed.contains('"')) return true
        // Plain identifier/call such as initialName or defaultRootfsUrl() may hold text and must
        // be explicitly allowlisted rather than silently saved in the Bundle.
        return Regex("""^[a-z][A-Za-z0-9_]*(?:\(\))?\z""").matches(trimmed)
    }

    private fun findViolations(
        sources: Map<String, String>,
        allowedTextVars: Map<String, Set<String>> = ALLOWED_SAVED_TEXT_VARS,
    ): List<String> {
        val violations = mutableListOf<String>()
        val rememberTextFieldStateRegex = Regex("""\brememberTextFieldState\s*\(""")
        val rememberSaveableRegex = Regex("""\brememberSaveable\b""")
        val variableNameRegex = Regex("""(?:var|val)\s+([A-Za-z_][A-Za-z0-9_]*)\s*(?:by|=)\s*\z""")
        val stateCallRegex = Regex("""\b(mutable[A-Za-z0-9_]*StateOf)\s*\(""")

        for ((path, raw) in sources) {
            val code = stripKotlinComments(raw)
            if (rememberTextFieldStateRegex.containsMatchIn(code)) {
                violations += "$path: rememberTextFieldState() stores full text in saved state"
            }

            for (match in rememberSaveableRegex.findAll(code)) {
                val lineStart = code.lastIndexOf('\n', match.range.first) + 1
                if (code.substring(lineStart, match.range.first).trimStart().startsWith("import ")) {
                    continue
                }
                val beforeStart = maxOf(0, match.range.first - 120)
                val before = code.substring(beforeStart, match.range.first).trimEnd()
                val variableName = variableNameRegex.find(before)?.groupValues?.getOrNull(1)

                val windowEnd = minOf(code.length, match.range.last + 260)
                val window = code.substring(match.range.first, windowEnd)
                val stateCall = stateCallRegex.find(window) ?: continue
                if (stateCall.groupValues[1] != "mutableStateOf") continue

                val openParenIndex = match.range.first + stateCall.range.last
                val argument = extractCallArgument(code, openParenIndex)
                if (!looksLikeStringState(argument)) continue

                val allowed = allowedTextVars[path].orEmpty()
                if (variableName == null || variableName !in allowed) {
                    violations += "$path: rememberSaveable String state '${variableName ?: "<anonymous>"}' is not allowlisted"
                }
            }
        }
        return violations
    }

    @Test
    fun `all ui sources pass saved state guard`() {
        val violations = findViolations(readUiSources())
        assertTrue(
            "Large-text saved state violations:\n${violations.joinToString("\n")}",
            violations.isEmpty(),
        )
    }

    @Test
    fun `text fields use non saveable TextFieldState wrapped in remember`() {
        val sources = readUiSources()

        val codeTextField = stripKotlinComments(sources.getValue("components/richtext/CodeTextField.kt"))
        assertFalse(Regex("""rememberTextFieldState\s*\(""").containsMatchIn(codeTextField))
        assertTrue(
            "CodeTextField must hold its text in remember { TextFieldState(...) }",
            Regex("""remember\s*\{[^}]*\bTextFieldState\s*\(""").containsMatchIn(codeTextField),
        )

        val workspace = stripKotlinComments(
            sources.getValue("pages/extensions/workspace/WorkspaceFileEditorPage.kt"),
        )
        assertFalse(Regex("""rememberTextFieldState\s*\(""").containsMatchIn(workspace))
        assertTrue(
            "Workspace editor must create a non-saveable TextFieldState in remember",
            Regex("""remember\s*\([^)]*\)\s*\{\s*TextFieldState\s*\(""").containsMatchIn(workspace),
        )
        assertTrue(workspace.contains("readTextForPreview("))
    }

    @Test
    fun `guard detects violations ignores comments and allows only explicit text fields`() {
        val violations = findViolations(
            sources = mapOf(
                "pages/BadTextField.kt" to "val state = rememberTextFieldState()",
                "pages/BadString.kt" to "var body by rememberSaveable { mutableStateOf(\"\") }",
                "pages/CommentOnly.kt" to """
                    // val state = rememberTextFieldState()
                    /* var prompt by rememberSaveable { mutableStateOf("large") } */
                    val text = "https://example.com/path"
                """.trimIndent(),
                "pages/SafeBool.kt" to "var expanded by rememberSaveable { mutableStateOf(false) }",
                "pages/SafeComparison.kt" to "var expanded by rememberSaveable { mutableStateOf(depth < 3) }",
                "pages/SafeEnum.kt" to "var filter by rememberSaveable { mutableStateOf(DoneTaskFilter.ALL) }",
                "pages/Allowlisted.kt" to "var name by rememberSaveable(initialName) { mutableStateOf(initialName) }",
                "pages/CodeSample.kt" to "val state = remember { TextFieldState(value) }",
            ),
            allowedTextVars = mapOf("pages/Allowlisted.kt" to setOf("name")),
        )

        assertEquals(2, violations.size)
        assertTrue(violations.any { it.contains("BadTextField.kt") })
        assertTrue(violations.any { it.contains("BadString.kt") })
        assertFalse(violations.any { it.contains("CommentOnly.kt") })
        assertFalse(violations.any { it.contains("SafeBool.kt") })
        assertFalse(violations.any { it.contains("SafeComparison.kt") })
        assertFalse(violations.any { it.contains("SafeEnum.kt") })
        assertFalse(violations.any { it.contains("Allowlisted.kt") })
        assertFalse(violations.any { it.contains("CodeSample.kt") })
    }
}
