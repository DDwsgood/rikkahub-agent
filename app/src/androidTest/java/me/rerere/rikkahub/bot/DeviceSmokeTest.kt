package me.rerere.rikkahub.bot

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.core.view.drawToBitmap
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.generateTextFromStream
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.RouteActivity
import me.rerere.search.SearchCommonOptions
import me.rerere.search.SearchService
import me.rerere.search.SearchServiceOptions
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.io.File
import java.net.Socket

/** Dedicated clean device only. No backup import, model output, or credentials in screenshots. */
@RunWith(AndroidJUnit4::class)
class DeviceSmokeTest {
    @Test
    fun launchAndCaptureAppWindow() {
        ActivityScenario.launch(RouteActivity::class.java).use { scenario ->
            SystemClock.sleep(3_000)
            scenario.onActivity { activity ->
                // Never capture notifications, another app or the rest of the screen on a phone.
                val window = activity.window.decorView
                check(window.isShown && window.width > 0 && window.height > 0)
                val bitmap = window.drawToBitmap()
                File(activity.cacheDir, "launch.png").outputStream().use { output ->
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                }
                bitmap.recycle()
            }
        }
    }

    @Test
    fun liveModelAndSearch() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.containsKey("smokePort"))
        // The runner serves one request over adb reverse. Only a one-use nonce and
        // port travel in instrumentation arguments, never API keys or backup data.
        val config = Socket("127.0.0.1", args.getString("smokePort")!!.toInt()).use { socket ->
            socket.soTimeout = 10_000
            socket.getOutputStream().write((args.getString("smokeNonce")!! + "\n").toByteArray())
            Json.parseToJsonElement(socket.getInputStream().bufferedReader().readLine()).jsonObject
        }
        fun field(key: String) = config.getValue(key).jsonPrimitive.content
        val model = Model(modelId = field("model"))
        val provider = ProviderSetting.OpenAI(
            apiKey = field("modelKey"), baseUrl = field("baseUrl"), models = listOf(model),
            chatCompletionsPath = field("chatPath"), responsesPath = field("responsesPath"),
            useResponseApi = field("responses").toBooleanStrict(),
        )
        val search = SearchServiceOptions.OllamaOptions(apiKey = field("searchKey"))
        // Keep HTTP exceptions and response bodies out of public test reports.
        val modelOk = runCatching {
            runBlocking {
                withTimeout(90_000) {
                    val response = GlobalContext.get().get<ProviderManager>().getProviderByType(provider)
                        .generateTextFromStream(provider, listOf(UIMessage.user("Reply with exactly RIKKA_OK")),
                            TextGenerationParams(model = model, maxTokens = 256))
                    response.message.parts.filterIsInstance<UIMessagePart.Text>()
                        .any { it.text.contains("RIKKA_OK") }
                }
            }
        }.getOrDefault(false)
        val searchOk = runCatching {
            runBlocking {
                withTimeout(45_000) {
                    SearchService.getService(search).search(
                        buildJsonObject { put("query", "Android Developers Jetpack Compose") },
                        SearchCommonOptions(resultSize = 2), search,
                    ).getOrThrow().items.any { it.title.isNotBlank() && it.url.startsWith("https://") }
                }
            }
        }.getOrDefault(false)
        check(modelOk && searchOk) { "Smoke result: model=$modelOk search=$searchOk" }
    }
}
