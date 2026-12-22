package me.rerere.rikkahub.data.ai.tools

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.whl.quickjs.wrapper.QuickJSContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.quickjs.QuickJSInterrupt
import me.rerere.common.quickjs.QuickJSInterruptHandle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * On-device / Android Emulator instrumentation tests executing the REAL native QuickJS `.so`
 * runtime (`libquickjs-android-wrapper.so`) through [createCodeModeTool] and
 * [CodeModeStandardLibrary].
 */
@RunWith(AndroidJUnit4::class)
class CodeModeQuickJsInstrumentedTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun runCodeMode(
        code: String,
        allowFetch: Boolean = true,
        approvedByUser: Boolean = false,
        extraTools: List<Tool> = emptyList(),
    ): JsonObject = runBlocking {
        val tool = createCodeModeTool(
            codemodeTools = extraTools,
            initialExposedToolNames = emptySet(),
            allowFetch = allowFetch,
        )
        val parts = withContext(ToolExecutionApprovalContext(approvedByUser = approvedByUser)) {
            tool.execute(buildJsonObject { put("code", code) })
        }
        val text = parts.filterIsInstance<UIMessagePart.Text>().single().text
        json.parseToJsonElement(text).jsonObject
    }

    @Test
    fun timersRunInChronologicalOrderAndPromiseAllSleepsConcurrently() {
        val out = runCodeMode(
            """
            const order = [];
            const cancelled = setTimeout(() => order.push("never"), 5);
            clearTimeout(cancelled);
            setTimeout(() => order.push("slow"), 120);
            setTimeout(() => order.push("fast"), 25);
            const t0 = performance.now();
            await Promise.all([sleep(160), sleep(160)]);
            const elapsed = Math.round(performance.now() - t0);
            return { order, elapsed, startSmall: t0 >= 0 && t0 < 5000 };
            """.trimIndent()
        )
        assertNull("Unexpected QuickJS error: $out", out["error"])
        val result = out["result"]!!.jsonObject
        val order = result["order"]!!.jsonArray.map { it.jsonPrimitive.content }
        val elapsed = result["elapsed"]!!.jsonPrimitive.intOrNull ?: -1
        assertEquals(listOf("fast", "slow"), order)
        assertTrue("Expected concurrent Promise.all elapsed in 120..310ms, got $elapsed", elapsed in 120..310)
        assertEquals(true, result["startSmall"]?.jsonPrimitive?.booleanOrNull)
    }

    @Test
    fun topLevelAwaitMultiStatementTrailingSemicolonAndSetIntervalWorkOnRealQuickJs() {
        // 1. Trailing semicolon top-level await expression
        val semiOut = runCodeMode("await sleep(10);")
        assertNull("Trailing semicolon await failed: $semiOut", semiOut["error"])

        // 2. Multi-statement top-level await with return
        val multiOut = runCodeMode(
            """
            const a = await Promise.resolve(20);
            const b = await Promise.resolve(22);
            return a + b;
            """.trimIndent()
        )
        assertNull("Multi-statement await failed: $multiOut", multiOut["error"])
        assertEquals(42, multiOut["result"]?.jsonPrimitive?.intOrNull)

        // 3. setInterval + clearInterval
        val intervalOut = runCodeMode(
            """
            let ticks = 0;
            const id = setInterval(() => {
                ticks++;
                if (ticks >= 3) clearInterval(id);
            }, 15);
            await sleep(120);
            return ticks;
            """.trimIndent()
        )
        assertNull("setInterval failed: $intervalOut", intervalOut["error"])
        assertEquals(3, intervalOut["result"]?.jsonPrimitive?.intOrNull)
    }

    @Test
    fun timerBombThrowsRangeErrorAndBigIntCircularValuesSerializeSafely() {
        val out = runCodeMode(
            """
            let bombErr = null;
            try {
                for (let i = 0; i < 80; i++) {
                    setTimeout(() => {}, 5000);
                }
            } catch (e) {
                bombErr = e.name;
            }
            const payload = { bombErr, big: 9007199254740993n };
            payload.self = payload;
            return payload;
            """.trimIndent()
        )
        assertNull("Unexpected error: $out", out["error"])
        val result = out["result"]!!.jsonObject
        assertEquals("RangeError", result["bombErr"]?.jsonPrimitive?.contentOrNull)
        assertEquals("9007199254740993", result["big"]?.jsonPrimitive?.contentOrNull)
        assertEquals("[Circular]", result["self"]?.jsonPrimitive?.contentOrNull)
    }

    @Test
    fun webStandardLibraryApisExecuteCleanlyOnRealQuickJs() {
        val out = runCodeMode(
            """
            const encoded = new TextEncoder().encode("你好Rikka");
            const decoded = new TextDecoder().decode(encoded);
            const b64 = btoa("hello");
            const unb64 = atob(b64);

            // URL IPv6 + live searchParams + no double-encoding
            const u6 = new URL("http://[::1]:8080/a%20b?x=1");
            const sp = u6.searchParams;
            u6.search = "?k=v&n=2";
            const urlCheck = {
                host: u6.host,
                origin: u6.origin,
                pathname: u6.pathname,
                spK: sp.get("k"),
                spX: sp.get("x"),
            };

            // Response string constructor + double-consumption TypeError
            const resp = new Response("hello world");
            const firstText = await resp.text();
            let secondErr = null;
            try {
                await resp.text();
            } catch (e) {
                secondErr = e.name + ":" + e.message;
            }

            // crypto.subtle.digest SHA-256("abc")
            const digestBuf = await crypto.subtle.digest("SHA-256", new TextEncoder().encode("abc"));
            const digestHex = Array.from(new Uint8Array(digestBuf))
                .map(b => b.toString(16).padStart(2, "0"))
                .join("");

            // Intl.ListFormat + structuredClone + AbortController
            const lf = new Intl.ListFormat("en", { type: "conjunction" });
            const cloned = structuredClone({ arr: [1, 2], nested: { ok: true } });
            const ac = new AbortController();
            ac.abort("done");

            return {
                decoded,
                unb64,
                urlCheck,
                firstText,
                secondErr,
                digestHex,
                list3: lf.format(["a", "b", "c"]),
                clonedOk: cloned.nested.ok === true && cloned.arr.length === 2,
                aborted: ac.signal.aborted && ac.signal.reason === "done",
                uuidLen: crypto.randomUUID().length,
            };
            """.trimIndent()
        )
        assertNull("Stdlib execution failed: $out", out["error"])
        val r = out["result"]!!.jsonObject
        assertEquals("你好Rikka", r["decoded"]?.jsonPrimitive?.contentOrNull)
        assertEquals("hello", r["unb64"]?.jsonPrimitive?.contentOrNull)
        val urlCheck = r["urlCheck"]!!.jsonObject
        assertEquals("[::1]:8080", urlCheck["host"]?.jsonPrimitive?.contentOrNull)
        assertEquals("http://[::1]:8080", urlCheck["origin"]?.jsonPrimitive?.contentOrNull)
        assertEquals("/a%20b", urlCheck["pathname"]?.jsonPrimitive?.contentOrNull)
        assertEquals("v", urlCheck["spK"]?.jsonPrimitive?.contentOrNull)
        assertEquals(null, urlCheck["spX"]?.jsonPrimitive?.contentOrNull)
        assertEquals("hello world", r["firstText"]?.jsonPrimitive?.contentOrNull)
        assertTrue(
            "Expected Body consumed TypeError, got ${r["secondErr"]}",
            r["secondErr"]?.jsonPrimitive?.contentOrNull.orEmpty().startsWith("TypeError:Body has already been consumed")
        )
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            r["digestHex"]?.jsonPrimitive?.contentOrNull,
        )
        assertEquals("a, b, and c", r["list3"]?.jsonPrimitive?.contentOrNull)
        assertEquals(true, r["clonedOk"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(true, r["aborted"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(36, r["uuidLen"]?.jsonPrimitive?.intOrNull)
    }

    @Test
    fun fetchEnforcesCapabilityGateApprovalAndSsrfGuardOnRealQuickJs() {
        // 1. Disabled when allowFetch = false
        val disabled = runCodeMode("typeof fetch", allowFetch = false)
        assertNull(disabled["error"])
        assertEquals("undefined", disabled["result"]?.jsonPrimitive?.contentOrNull)

        // 2. Requires approval when approvedByUser = false
        val unapproved = runCodeMode(
            """
            try {
                await fetch("https://example.com");
                return "unexpected_success";
            } catch (e) {
                return String(e.message || e);
            }
            """.trimIndent(),
            allowFetch = true,
            approvedByUser = false,
        )
        assertNull(unapproved["error"])
        assertTrue(
            "Expected approval_required, got $unapproved",
            unapproved["result"]?.jsonPrimitive?.contentOrNull.orEmpty().contains("approval_required"),
        )

        // 3. Even when approved, SSRF guard blocks loopback before connecting
        val ssrfBlocked = runCodeMode(
            """
            try {
                await fetch("http://127.0.0.1:9/secret");
                return "unexpected_success";
            } catch (e) {
                return String(e.message || e);
            }
            """.trimIndent(),
            allowFetch = true,
            approvedByUser = true,
        )
        assertNull(ssrfBlocked["error"])
        assertTrue(
            "Expected blocked_private_address, got $ssrfBlocked",
            ssrfBlocked["result"]?.jsonPrimitive?.contentOrNull.orEmpty().contains("blocked_private_address"),
        )
    }

    @Test
    fun codemodeCanInvokeInnerSyncToolAndAwaitTimersTogether() {
        val echoTool = Tool(
            name = "echo_device_test",
            description = "Echo test tool",
            parameters = { InputSchema.Obj(properties = buildJsonObject {}) },
            needsApproval = { false },
            execute = { args ->
                val msg = args.jsonObject["msg"]?.jsonPrimitive?.contentOrNull ?: "empty"
                listOf(UIMessagePart.Text(buildJsonObject { put("echo", msg) }.toString()))
            },
        )
        val out = runCodeMode(
            """
            const first = tools.echo_device_test({ msg: "ping" });
            await sleep(25);
            const second = tools.echo_device_test({ msg: first.echo + "_pong" });
            return second.echo;
            """.trimIndent(),
            extraTools = listOf(echoTool),
        )
        assertNull("Inner tool + sleep failed: $out", out["error"])
        assertEquals("ping_pong", out["result"]?.jsonPrimitive?.contentOrNull)
        assertEquals(2, out["toolCalls"]?.jsonPrimitive?.intOrNull)
    }

    @Test
    fun headersKeepMultipleSetCookieValuesAndClearedTimersReleaseBudget() {
        val out = runCodeMode(
            """
            const headers = new Headers([
                ["set-cookie", "a=1; Expires=Wed, 21 Oct 2015 07:28:00 GMT"],
                ["set-cookie", "b=2; Path=/"]
            ]);
            const cookies = headers.getSetCookie();
            let cleared = 0;
            for (let i = 0; i < 100; i++) {
                const id = setTimeout(() => {}, 1000);
                cleared++;
                clearTimeout(id);
            }
            setTimeout(() => {}, 5);
            await sleep(15);
            let invalidRedirect = null;
            try {
                new Request("https://example.com", { redirect: "sometimes" });
            } catch (e) {
                invalidRedirect = e.name;
            }
            return {
                cookieCount: cookies.length,
                firstHasComma: cookies[0].indexOf("Expires=") >= 0,
                second: cookies[1],
                cleared,
                invalidRedirect,
            };
            """.trimIndent()
        )
        assertNull("Unexpected QuickJS error: $out", out["error"])
        val result = out["result"]!!.jsonObject
        assertEquals(2, result["cookieCount"]?.jsonPrimitive?.intOrNull)
        assertEquals(true, result["firstHasComma"]?.jsonPrimitive?.booleanOrNull)
        assertEquals("b=2; Path=/", result["second"]?.jsonPrimitive?.contentOrNull)
        assertEquals(100, result["cleared"]?.jsonPrimitive?.intOrNull)
        assertEquals("TypeError", result["invalidRedirect"]?.jsonPrimitive?.contentOrNull)
    }

    @Test
    fun quickJsInterruptHandlerStopsPureJsInfiniteLoop() {
        val ready = CountDownLatch(1)
        val done = CountDownLatch(1)
        val handleRef = AtomicReference<QuickJSInterruptHandle?>()
        val errorRef = AtomicReference<Throwable?>()
        val worker = Thread {
            var context: QuickJSContext? = null
            try {
                context = QuickJSContext.create()
                val handle = QuickJSInterrupt.install(context)
                handleRef.set(handle)
                ready.countDown()
                if (handle == null) {
                    errorRef.set(IllegalStateException("QuickJS interrupt native handler unavailable"))
                } else {
                    context.evaluate("while (true) {}")
                }
            } catch (t: Throwable) {
                errorRef.set(t)
            } finally {
                handleRef.get()?.close()
                runCatching { context?.destroy() }
                done.countDown()
            }
        }
        worker.isDaemon = true
        worker.start()
        assertTrue("QuickJS worker did not start", ready.await(5, TimeUnit.SECONDS))
        assertNotNull("Interrupt handler must be installable on Android", handleRef.get())
        Thread.sleep(200)
        handleRef.get()!!.requestInterrupt()
        assertTrue("QuickJS worker did not exit after interrupt", done.await(5, TimeUnit.SECONDS))
        assertNotNull("Interrupted evaluation should throw", errorRef.get())
    }
}
