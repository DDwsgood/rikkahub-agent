package me.rerere.ai.util

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Static guard for release log hygiene: provider code must not print raw payloads to stdout
 * or bypass the debug-gated logging helpers with raw request/response content.
 */
class ReleaseLoggingGuardTest {
    private val stdoutPrint = Regex("""\bprintln\s*\(""")
    private val rawPayloadVariable = Regex(
        """\bLog\.[divew]\(TAG,.*\$(?:\{)?(?:data|body|bodyRaw|bodyStr|bodyString|groundingMetadata|chunks|requestBody|url)\b"""
    )
    private val debugOnlyBodyLog = Regex("""\bLog\.[divew]\(TAG,.*(?:redactSecrets|requestBody)""")

    @Test
    fun `provider sources do not print payloads or log raw content outside helpers`() {
        val violations = providerSources().flatMap { file ->
            file.readLines().mapIndexedNotNull { index, line ->
                val code = line.substringBefore("//")
                val reason = when {
                    stdoutPrint.containsMatchIn(code) -> "println"
                    rawPayloadVariable.containsMatchIn(code) -> "raw payload log"
                    debugOnlyBodyLog.containsMatchIn(code) -> "ungated body log"
                    else -> null
                }
                reason?.let { "${file.name}:${index + 1} ($it): ${line.trim()}" }
            }
        }
        assertTrue(
            "Provider sources bypass debug-gated payload logging:\n${violations.joinToString("\n")}",
            violations.isEmpty(),
        )
    }

    private fun providerSources(): List<File> {
        val candidates = listOf(
            File("src/main/java/me/rerere/ai/provider/providers"),
            File("ai/src/main/java/me/rerere/ai/provider/providers"),
        )
        val dir = candidates.firstOrNull { it.isDirectory }
            ?: error("Provider source directory not found; tried $candidates")
        return dir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .sortedBy { it.path }
            .toList()
    }
}
