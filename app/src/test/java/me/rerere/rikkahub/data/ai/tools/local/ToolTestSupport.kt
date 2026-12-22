package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import android.content.ContextWrapper
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart

/**
 * A normally constructed placeholder [Context] for JVM tests that only exercise validation
 * paths which early-return BEFORE any Android Context method is called.
 *
 * `ContextWrapper` is instantiated through its public constructor with a null base instead of
 * bypassing construction via Unsafe: that keeps normal object invariants and still matches the
 * Android mockable-jar behavior where any platform Context call fails loudly ("not mocked",
 * or a NullPointerException on a real device). Real Android API behavior must be exercised
 * with instrumented tests.
 */
internal val NULL_CONTEXT: Context = ContextWrapper(null)

internal fun execTool(tool: Tool, args: String): String = runBlocking {
    val parts = tool.execute(Json.parseToJsonElement(args))
    (parts.first() as UIMessagePart.Text).text
}
