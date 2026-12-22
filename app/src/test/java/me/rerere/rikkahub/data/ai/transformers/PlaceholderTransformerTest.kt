package me.rerere.rikkahub.data.ai.transformers

import android.content.Context
import android.content.ContextWrapper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.DisplaySetting
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.time.LocalDate
import java.util.ArrayDeque
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executor

class PlaceholderTransformerTest {

    @Test
    fun `single pass replacement does not re-expand replacement values`() {
        val values = mapOf(
            "char" to "{{user}}",
            "user" to "Alice",
        )
        val result = PlaceholderReplacer.replace("Hello {{char}} and {user}") { key -> values[key].orEmpty() }
        // {{char}} -> "{{user}}" must NOT be expanded again into "Alice" by the same pass.
        assertEquals("Hello {{user}} and Alice", result)
    }

    @Test
    fun `case-insensitive braces and double braces both resolve`() {
        val result = PlaceholderReplacer.replace("{{CUR_DATE}} / {model_id}") { key ->
            when (key) {
                "cur_date" -> "date"
                "model_id" -> "model"
                else -> "?"
            }
        }
        assertEquals("date / model", result)
    }

    @Test
    fun `fenced and inline code keep literal placeholders`() {
        val text = "Hi {{char}}\n```json\n{\"char\": \"{{char}}\"}\n```\ninline `{char}` stays"
        val result = PlaceholderReplacer.replace(text) { "Bob" }
        assertTrue(result.startsWith("Hi Bob"))
        assertTrue(result.contains("{\"char\": \"{{char}}\"}"))
        assertTrue(result.contains("inline `{char}` stays"))
    }

    @Test
    fun `json literal without a matching key is untouched`() {
        val json = """{"name":"x","value":"{not_a_key}"}"""
        assertEquals(json, PlaceholderReplacer.replace(json) { "should-not-run" })
    }

    @Test
    fun `oversized text is left untouched to bound work`() {
        val huge = "a".repeat(MAX_PLACEHOLDER_INPUT_CHARS + 1) + "{{char}}"
        assertEquals(huge, PlaceholderReplacer.replace(huge) { "Bob" })
        assertFalse(PlaceholderReplacer.replace(huge) { "Bob" }.contains("Bob"))
    }

    @Test
    fun `transform expands system and real user prompts while skipping history synthetic reminders and code`() = runBlocking {
        if (GlobalContext.getOrNull() != null) stopKoin()
        val executor = ManualExecutor()
        val scope = CoroutineScope(SupervisorJob() + executor.asCoroutineDispatcher())
        val settings = Settings(
            displaySetting = DisplaySetting(userNickname = "Alice"),
        )
        val store = SettingsStore(
            dataStore = null,
            scope = scope,
            settingsFlowRawOverride = flowOf(settings),
        )
        store.onSettingsEmitted = {}
        executor.flush()
        startKoin {
            modules(
                module {
                    single { store }
                },
            )
        }
        try {
            val ctx = TransformerContext(
                context = jvmContext(),
                model = Model(modelId = "model-1", displayName = "Rika Model"),
                assistant = Assistant(name = "Rika"),
                settings = settings,
                pinnedDate = LocalDate.of(2026, 2, 22),
                pinnedBatteryLevel = 42,
            )
            val systemSynthetic = UIMessage(
                role = MessageRole.SYSTEM,
                parts = listOf(
                    UIMessagePart.Text(
                        "You are {{char}}, powered by {{model_name}}, on {{user}}'s device. Date: {{cur_date}}. Battery: {{battery_level}}."
                    ),
                    UIMessagePart.Text("Code sample:\n```\n{{char}}\n```"),
                ),
                isSynthetic = true,
            )
            val systemNonSynthetic = UIMessage.system("Custom system {{char}} / {{model_id}}")
            val userReal = UIMessage.user(
                "Hello {{char}} and {model_name}\n```json\n{\"char\":\"{{char}}\"}\n```\ninline `{{char}}`"
            )
            val userSynthetic = UIMessage.user("reminder {{char}}").copy(isSynthetic = true)
            val assistantHistory = UIMessage.assistant("""{"char":"{{char}}","model":"{{model_name}}"}""")
            val toolHistory = UIMessage(
                role = MessageRole.TOOL,
                parts = listOf(UIMessagePart.Text("{{char}}")),
            )
            val messages = listOf(
                systemSynthetic,
                systemNonSynthetic,
                userReal,
                userSynthetic,
                assistantHistory,
                toolHistory,
            )

            val transformed = PlaceholderTransformer.transform(ctx, messages)

            val renderedSystem = transformed[0].parts.filterIsInstance<UIMessagePart.Text>()
            assertEquals(
                "You are Rika, powered by Rika Model, on Alice's device. Date: Feb 22, 2026. Battery: 42.",
                renderedSystem[0].text,
            )
            assertEquals(
                "system prompt code blocks must stay literal",
                "Code sample:\n```\n{{char}}\n```",
                renderedSystem[1].text,
            )
            assertEquals(
                "non-synthetic system prompt expands",
                "Custom system Rika / model-1",
                transformed[1].toText(),
            )
            val renderedUser = transformed[2].toText()
            assertTrue(renderedUser.startsWith("Hello Rika and Rika Model"))
            assertTrue(renderedUser.contains("{\"char\":\"{{char}}\"}"))
            assertTrue(renderedUser.contains("inline `{{char}}`"))
            assertEquals("synthetic user reminder is skipped", "reminder {{char}}", transformed[3].toText())
            assertEquals(
                "assistant JSON history is byte-identical",
                assistantHistory.toText(),
                transformed[4].toText(),
            )
            assertEquals("tool output history is skipped", "{{char}}", transformed[5].toText())
        } finally {
            scope.cancel()
            stopKoin()
        }
    }

    @Test
    fun `unpinned battery resolves once per transform and history stays byte-identical`() {
        val settings = Settings(displaySetting = DisplaySetting(userNickname = "Alice"))
        withSettingsStore(settings) { store ->
            val ctx = TransformerContext(
                context = jvmContext(),
                model = Model(modelId = "model-1", displayName = "Rika Model"),
                assistant = Assistant(name = "Rika"),
                settings = settings,
            )
            var batteryReads = 0
            val messages = listOf(
                UIMessage.system("Battery {{battery_level}} / {{BATTERY_LEVEL}}"),
                UIMessage.user("{{battery_level}} and again {{battery_level}}"),
                UIMessage.assistant("{{battery_level}}"),
            )

            val transformed = PlaceholderTransformer.transformMessages(ctx, messages, store) {
                batteryReads++
                42
            }

            assertEquals("battery IPC must happen at most once per transform", 1, batteryReads)
            assertEquals("Battery 42 / 42", transformed[0].toText())
            assertEquals("42 and again 42", transformed[1].toText())
            assertEquals("assistant history must stay untouched", "{{battery_level}}", transformed[2].toText())
        }
    }

    @Test
    fun `pinned battery never calls the battery provider`() {
        val settings = Settings(displaySetting = DisplaySetting(userNickname = "Alice"))
        withSettingsStore(settings) { store ->
            val ctx = TransformerContext(
                context = jvmContext(),
                model = Model(modelId = "model-1", displayName = "Rika Model"),
                assistant = Assistant(name = "Rika"),
                settings = settings,
                pinnedBatteryLevel = 77,
            )
            var batteryReads = 0
            val transformed = PlaceholderTransformer.transformMessages(
                ctx,
                listOf(UIMessage.system("Battery: {{battery_level}}")),
                store,
            ) {
                batteryReads++
                99
            }
            assertEquals(0, batteryReads)
            assertEquals("Battery: 77", transformed.single().toText())
        }
    }

    @Test
    fun `date locale and timezone placeholders use cache-stable formats`() {
        val originalLocale = Locale.getDefault()
        val originalZone = TimeZone.getDefault()
        try {
            Locale.setDefault(Locale.FRANCE)
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
            val settings = Settings(displaySetting = DisplaySetting(userNickname = "Alice"))
            withSettingsStore(settings) { store ->
                val ctx = TransformerContext(
                    context = jvmContext(),
                    model = Model(modelId = "model-1", displayName = "Rika Model"),
                    assistant = Assistant(name = "Rika"),
                    settings = settings,
                    pinnedDate = LocalDate.of(2026, 2, 22),
                    pinnedBatteryLevel = 42,
                )
                val transformed = PlaceholderTransformer.transformMessages(
                    ctx,
                    listOf(UIMessage.system("{{cur_date}}|{{locale}}|{{timezone}}")),
                    store,
                ) { error("pinned battery must not touch the provider") }

                assertEquals(
                    "date must be formatted with a stable English medium style, while locale/timezone " +
                        "use cache-friendly language tag and IANA id",
                    "Feb 22, 2026|fr-FR|Asia/Shanghai",
                    transformed.single().toText(),
                )
            }
        } finally {
            Locale.setDefault(originalLocale)
            TimeZone.setDefault(originalZone)
        }
    }

    /** Normally constructed placeholder Context; tested paths never call a Context method. */
    private fun jvmContext(): Context = ContextWrapper(null)

    private fun withSettingsStore(settings: Settings, block: (SettingsStore) -> Unit) {
        val executor = ManualExecutor()
        val scope = CoroutineScope(SupervisorJob() + executor.asCoroutineDispatcher())
        val store = SettingsStore(
            dataStore = null,
            scope = scope,
            settingsFlowRawOverride = flowOf(settings),
        )
        store.onSettingsEmitted = {}
        executor.flush()
        try {
            block(store)
        } finally {
            scope.cancel()
        }
    }

    private class ManualExecutor : Executor {
        private val queue = ArrayDeque<Runnable>()
        private var pumping = false
        override fun execute(command: Runnable) {
            if (pumping) command.run() else queue.addLast(command)
        }
        fun flush() {
            pumping = true
            try {
                while (queue.isNotEmpty()) queue.removeFirst().run()
            } finally {
                pumping = false
            }
        }
    }
}
