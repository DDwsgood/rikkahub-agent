package me.rerere.rikkahub.browser

import android.content.ContentValues
import android.graphics.Bitmap
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.data.ai.tools.local.browserSnapshotTool
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Real Android 34 Emulator UI & WebView instrumentation test for the overhauled multi-tab
 * live Chromium browser engine, corner FAB, interactive [ChatBrowserViewerDialog], native
 * `<select>` popup inside a re-parented WebView (`MutableContextWrapper`), `<canvas>` screenshot
 * compositing, and `@eN` snapshot password masking.
 *
 * Captures 5 reliable screenshots to `context.getExternalFilesDir("test_screenshots")` so CI can
 * pull and upload them for human inspection.
 */
@RunWith(AndroidJUnit4::class)
class BrowserViewerInstrumentedTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val testConvId = "emu-browser-viewer-test-conv"
    private lateinit var screenshotDir: File
    private var serverSocket: ServerSocket? = null
    private val serverRunning = AtomicBoolean(false)
    private var serverThread: Thread? = null
    private var baseUrl: String = ""

    @Before
    fun setUp() {
        val targetCtx = InstrumentationRegistry.getInstrumentation().targetContext
        screenshotDir = File(targetCtx.getExternalFilesDir(null), "test_screenshots").apply {
            mkdirs()
            listFiles()?.forEach { it.delete() }
        }
        HeadlessBrowserSessionPool.clearAll()
        BrowserController.clearModeIfHeadless(testConvId)
        startLocalTestServer()
    }

    @After
    fun tearDown() {
        HeadlessBrowserSessionPool.clearAll()
        BrowserController.clearModeIfHeadless(testConvId)
        serverRunning.set(false)
        runCatching { serverSocket?.close() }
        serverThread?.interrupt()
    }

    @Test
    fun multiTabLiveBrowserViewerAndWebViewSelectPopupWorkWithoutCrash() {
        val targetCtx = InstrumentationRegistry.getInstrumentation().targetContext
        val session = HeadlessBrowserSessionPool.getOrCreate(targetCtx, testConvId)

        // 1. Open Tab 1 (Login + <select> + <canvas>) and Tab 2 (Dashboard with Desktop UA)
        runBlocking {
            withContext(Dispatchers.Main) {
                val wv1 = session.start(testConvId, initialUrl = "$baseUrl/login")
                BrowserController.bindHeadless(testConvId, wv1)
                BrowserController.startTaskWindow()
            }
            waitForUrlLoaded(session, "/login")

            // Create Tab 2 in background with Desktop UA, then switch back to Tab 1
            withContext(Dispatchers.Main) {
                session.newTab(url = "$baseUrl/dashboard", select = true, userAgent = "desktop")
            }
            waitForUrlLoaded(session, "/dashboard")
            withContext(Dispatchers.Main) {
                session.selectTab("tab-1")
            }
            SystemClock.sleep(600)

            // Verify browser_snapshot masks uppercase PASSWORD input and generates @eN handles
            val snapshotTool = browserSnapshotTool()
            val snapParts = snapshotTool.execute(buildJsonObject {})
            val snapJson = Json.parseToJsonElement(
                snapParts.filterIsInstance<UIMessagePart.Text>().single().text
            ).jsonObject
            assertEquals(true, snapJson["success"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull())
            val elements = snapJson["elements"]!!.jsonArray
            assertTrue("Expected interactive snapshot elements", elements.isNotEmpty())
            val pwdElem = elements.firstOrNull {
                it.jsonObject["type"]?.jsonPrimitive?.contentOrNull == "password"
            }
            assertNotNull("Expected password field in snapshot: $elements", pwdElem)
            assertEquals("***", pwdElem!!.jsonObject["value"]?.jsonPrimitive?.contentOrNull)

            // Capture headless screenshot (verifying <canvas> compositing on real Chromium)
            val headlessShot = session.captureActiveScreenshot(targetCtx)
            assertNotNull("Headless screenshot returned null", headlessShot)
            assertTrue("Headless screenshot PNG should be non-empty", headlessShot!!.file.length() > 2_000L)
            val headlessOut = File(screenshotDir, "02_headless_canvas_screenshot.png")
            headlessShot.file.copyTo(headlessOut, overwrite = true)
            exportToPublicPictures("02_headless_canvas_screenshot.png", headlessOut.readBytes())
        }

        // 2. Mount realistic Chat shell + ChatBrowserCornerFab + ChatBrowserViewerDialog
        var viewerOpen by mutableStateOf(false)
        composeRule.setContent {
            MaterialTheme {
                val browserStates by BrowserController.sessionUiStatesFlow().collectAsStateWithLifecycle()
                val showFab = browserStates.liveSessionFor(testConvId) != null
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(16.dp),
                            verticalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text("RikkaHub Agent · Live Browser Verification", style = MaterialTheme.typography.titleMedium)
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                                        .padding(12.dp),
                                ) {
                                    Text("AI 已打开 2 个标签页等待人工输入验证码/密码。点击右下角浏览器图标查看并接管。")
                                }
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(24.dp))
                                    .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                                    .padding(horizontal = 16.dp, vertical = 14.dp),
                            ) {
                                Text("输入消息...", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }

                        ChatBrowserCornerFab(
                            visible = showFab,
                            tabCount = browserStates.liveSessionFor(testConvId)?.tabs.orEmpty().size,
                            onClick = { viewerOpen = true },
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(end = 16.dp, bottom = 78.dp),
                        )
                    }

                    if (viewerOpen) {
                        ChatBrowserViewerDialog(
                            conversationId = testConvId,
                            onDismiss = { viewerOpen = false },
                        )
                    }
                }
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Open live browser").assertIsDisplayed()
        composeRule.onNodeWithText("2").assertIsDisplayed()
        SystemClock.sleep(500)
        captureDeviceScreenshot("01_chat_corner_browser_fab.png")

        // 3. Tap the bottom-right corner browser FAB to open ChatBrowserViewerDialog
        composeRule.onNodeWithContentDescription("Open live browser").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Close browser viewer").assertIsDisplayed()
        composeRule.onNodeWithText("Login Verification").assertIsDisplayed()
        composeRule.onNodeWithText("Tab 2 Dashboard").assertIsDisplayed()

        // Confirm legacy "Stop AI" bar is NOT present anywhere in the viewer
        composeRule.onNodeWithText("Stop AI", substring = true, ignoreCase = true).assertDoesNotExist()
        composeRule.onNodeWithText("停止 AI", substring = true).assertDoesNotExist()

        SystemClock.sleep(1_200)
        captureDeviceScreenshot("03_browser_viewer_dialog_live.png")

        // 4. Tap the real HTML <select> element inside the re-parented WebView!
        // If MutableContextWrapper had NOT swapped to the Activity context, Android Chromium's
        // native SelectPopup AlertDialog would crash right here with WindowManager$BadTokenException.
        val selectTapPoint = locateElementCenterOnScreen(session, "#region")
        assertNotNull("Could not locate #region <select> element on screen", selectTapPoint)
        injectTap(selectTapPoint!!.first, selectTapPoint.second)
        SystemClock.sleep(1_200)
        captureDeviceScreenshot("04_webview_select_popup_no_crash.png")

        // Dismiss the native <select> popup via Back key
        injectBackKey()
        SystemClock.sleep(700)

        // 5. Switch to Tab 2 inside the open viewer (Desktop UA) and verify live WebView swap
        composeRule.onNodeWithText("Tab 2 Dashboard").performClick()
        composeRule.waitForIdle()
        SystemClock.sleep(1_200)
        composeRule.onNodeWithText("PC").assertIsDisplayed()
        captureDeviceScreenshot("05_browser_viewer_tab2_desktop_ua.png")

        // 6. Close the viewer back to chat and assert the multi-tab session stays intact!
        composeRule.onNodeWithContentDescription("Close browser viewer").performClick()
        composeRule.waitForIdle()
        SystemClock.sleep(500)

        assertFalse("Dialog should be closed", viewerOpen)
        assertEquals("Both tabs must remain alive after closing viewer", 2, session.listTabs().size)
        composeRule.onNodeWithContentDescription("Open live browser").assertIsDisplayed()
    }

    private fun waitForUrlLoaded(session: HeadlessBrowserSession, pathSuffix: String) {
        val deadline = SystemClock.uptimeMillis() + 15_000L
        while (SystemClock.uptimeMillis() < deadline) {
            val active = session.listTabs().firstOrNull { it.isActive }
            if (active != null && active.url.contains(pathSuffix) && active.title.isNotBlank() && session.activeLoadProgress() >= 100) {
                return
            }
            SystemClock.sleep(200)
        }
    }

    private fun locateElementCenterOnScreen(session: HeadlessBrowserSession, cssSelector: String): Pair<Float, Float>? {
        return runBlocking {
            withContext(Dispatchers.Main) {
                val wv = session.activeWebView() ?: return@withContext null
                val loc = IntArray(2)
                wv.getLocationOnScreen(loc)
                val raw = wv.evaluateJavascriptAsync(
                    """(function(){
                        var el = document.querySelector('$cssSelector');
                        if (!el) return null;
                        var r = el.getBoundingClientRect();
                        return JSON.stringify({x: r.left + r.width/2, y: r.top + r.height/2, iw: window.innerWidth || 1});
                    })()"""
                ) ?: return@withContext null
                val unquoted = Json.decodeFromString<String>(raw)
                val obj = Json.parseToJsonElement(unquoted).jsonObject
                val cssX = obj["x"]?.jsonPrimitive?.doubleOrNull?.toFloat() ?: return@withContext null
                val cssY = obj["y"]?.jsonPrimitive?.doubleOrNull?.toFloat() ?: return@withContext null
                val iw = obj["iw"]?.jsonPrimitive?.doubleOrNull?.toFloat()?.takeIf { it > 0f } ?: return@withContext null
                val scale = wv.width.toFloat() / iw
                (loc[0] + cssX * scale) to (loc[1] + cssY * scale)
            }
        }
    }

    private fun injectTap(x: Float, y: Float) {
        val uiAuto = InstrumentationRegistry.getInstrumentation().uiAutomation
        val downTime = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0).apply {
            source = InputDevice.SOURCE_TOUCHSCREEN
        }
        val up = MotionEvent.obtain(downTime, downTime + 60, MotionEvent.ACTION_UP, x, y, 0).apply {
            source = InputDevice.SOURCE_TOUCHSCREEN
        }
        try {
            uiAuto.injectInputEvent(down, true)
            uiAuto.injectInputEvent(up, true)
        } finally {
            down.recycle()
            up.recycle()
        }
    }

    private fun injectBackKey() {
        val uiAuto = InstrumentationRegistry.getInstrumentation().uiAutomation
        val now = SystemClock.uptimeMillis()
        uiAuto.injectInputEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0), true)
        uiAuto.injectInputEvent(KeyEvent(now, now + 40, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK, 0), true)
    }

    private fun captureDeviceScreenshot(fileName: String) {
        val bmp = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        assertNotNull("UiAutomation.takeScreenshot() returned null for $fileName", bmp)
        val out = File(screenshotDir, fileName)
        FileOutputStream(out).use { fos ->
            bmp!!.compress(Bitmap.CompressFormat.PNG, 95, fos)
        }
        bmp!!.recycle()
        assertTrue("Screenshot $fileName was empty", out.exists() && out.length() > 4_000L)
        exportToPublicPictures(fileName, out.readBytes())
    }

    /**
     * Persists the PNG into `/sdcard/Pictures/RikkaHubEmuTest/` via MediaStore (requires zero
     * runtime permissions on API 29+ and survives Gradle uninstalling the app after androidTest).
     */
    private fun exportToPublicPictures(fileName: String, pngBytes: ByteArray) {
        val resolver = InstrumentationRegistry.getInstrumentation().targetContext.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(
                MediaStore.Images.Media.RELATIVE_PATH,
                "${Environment.DIRECTORY_PICTURES}/RikkaHubEmuTest",
            )
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        assertNotNull("MediaStore.insert returned null for $fileName", uri)
        resolver.openOutputStream(uri!!)?.use { os ->
            os.write(pngBytes)
            os.flush()
        }
        values.clear()
        values.put(MediaStore.Images.Media.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
    }

    private fun startLocalTestServer() {
        val ss = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        serverSocket = ss
        baseUrl = "http://127.0.0.1:${ss.localPort}"
        serverRunning.set(true)
        serverThread = Thread {
            while (serverRunning.get()) {
                val client = runCatching { ss.accept() }.getOrNull() ?: break
                runCatching {
                    client.use { sock ->
                        val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                        val requestLine = reader.readLine().orEmpty()
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        val path = requestLine.split(" ").getOrNull(1).orEmpty()
                        val html = if (path.startsWith("/dashboard")) DASHBOARD_HTML else LOGIN_HTML
                        val bytes = html.toByteArray(Charsets.UTF_8)
                        val header = "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: text/html; charset=utf-8\r\n" +
                            "Content-Length: ${bytes.size}\r\n" +
                            "Connection: close\r\n\r\n"
                        sock.getOutputStream().write(header.toByteArray(Charsets.UTF_8))
                        sock.getOutputStream().write(bytes)
                        sock.getOutputStream().flush()
                    }
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    companion object {
        private val LOGIN_HTML = """
            <!DOCTYPE html>
            <html>
            <head>
              <meta charset="utf-8" />
              <meta name="viewport" content="width=device-width, initial-scale=1.0" />
              <title>Login Verification</title>
              <style>
                body { font-family: sans-serif; padding: 20px; background: #f4f7fb; color: #1a202c; }
                .card { background: #fff; border-radius: 16px; padding: 20px; box-shadow: 0 4px 16px rgba(0,0,0,0.08); }
                h2 { margin-top: 0; color: #2563eb; }
                label { display: block; margin-top: 12px; font-weight: 600; }
                input, select { display: block; width: 100%; box-sizing: border-box; font-size: 18px; padding: 12px; margin-top: 6px; border: 1px solid #cbd5e1; border-radius: 10px; }
                canvas { display: block; margin-top: 16px; border-radius: 10px; border: 1px solid #cbd5e1; }
              </style>
            </head>
            <body>
              <div class="card">
                <h2>RikkaHub Live Browser · Human Takeover</h2>
                <label for="region">Region Selector (tests native WebView &lt;select&gt; popup)</label>
                <select id="region">
                  <option value="cn">Asia / Shanghai (Selected)</option>
                  <option value="us">US West / Oregon</option>
                  <option value="eu">Europe / Frankfurt</option>
                  <option value="jp">Asia / Tokyo</option>
                </select>
                <label for="pwd">Password (masked as *** in snapshot)</label>
                <input id="pwd" type="PASSWORD" value="top-secret-42" />
                <label for="captcha">Verification Code</label>
                <input id="captcha" type="text" placeholder="Enter 6-digit code" value="849201" />
                <canvas id="chart" width="320" height="100"></canvas>
              </div>
              <script>
                var c = document.getElementById('chart');
                var ctx = c.getContext('2d');
                ctx.fillStyle = '#0f172a';
                ctx.fillRect(0, 0, 320, 100);
                ctx.fillStyle = '#38bdf8';
                ctx.fillRect(20, 45, 50, 45);
                ctx.fillStyle = '#34d399';
                ctx.fillRect(90, 25, 50, 65);
                ctx.fillStyle = '#f472b6';
                ctx.fillRect(160, 15, 50, 75);
                ctx.fillStyle = '#f8fafc';
                ctx.font = 'bold 14px sans-serif';
                ctx.fillText('Live Canvas OK', 218, 56);
              </script>
            </body>
            </html>
        """.trimIndent()

        private val DASHBOARD_HTML = """
            <!DOCTYPE html>
            <html>
            <head>
              <meta charset="utf-8" />
              <meta name="viewport" content="width=device-width, initial-scale=1.0" />
              <title>Tab 2 Dashboard</title>
              <style>
                body { font-family: sans-serif; padding: 24px; background: #0f172a; color: #f8fafc; }
                .box { background: #1e293b; border-radius: 16px; padding: 20px; border: 1px solid #334155; }
                code { color: #38bdf8; word-break: break-all; }
              </style>
            </head>
            <body>
              <div class="box">
                <h2>Tab 2 · Multi-Tab &amp; Desktop UA Verified</h2>
                <p>User-Agent detected by Chromium:</p>
                <code id="ua"></code>
              </div>
              <script>
                document.getElementById('ua').textContent = navigator.userAgent;
              </script>
            </body>
            </html>
        """.trimIndent()
    }
}
