package me.rerere.rikkahub.data.codex

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.reasoningOptions
import me.rerere.ai.provider.refreshAdvertisedModels
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.credential.CredentialFailure
import me.rerere.rikkahub.data.credential.CredentialLoadResult
import me.rerere.rikkahub.data.credential.CredentialStatus
import me.rerere.rikkahub.data.credential.CredentialUnreadableException
import me.rerere.rikkahub.data.credential.CredentialWriteException
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class CodexAccountTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `identity is parsed from OAuth ID token`() {
        val payload = """
            {
              "sub": "user-1",
              "email": "user@example.com",
              "name": "Test User",
              "https://api.openai.com/auth": {
                "chatgpt_account_id": "account-1",
                "chatgpt_user_id": "user-1"
              }
            }
        """.trimIndent()
        val token = listOf("{}", payload, "signature")
            .joinToString(".") { Base64.getUrlEncoder().withoutPadding().encodeToString(it.encodeToByteArray()) }

        val identity = parseCodexIdentity(token, json)

        assertEquals("account-1", identity.accountId)
        assertEquals("user-1", identity.userId)
        assertEquals("user@example.com", identity.email)
        assertEquals("Test User", identity.name)
    }

    @Test
    fun `usage JSON exposes five hour and weekly windows`() {
        val usage = parseCodexUsage(
            json.parseToJsonElement(
                """
                    {
                      "rate_limit": {
                        "primary_window": {
                          "used_percent": 25.5,
                          "limit_window_seconds": 18000,
                          "reset_at": 2000000000
                        },
                        "secondary_window": {
                          "used_percent": 70,
                          "limit_window_seconds": 604800,
                          "reset_at": 2000600000
                        }
                      }
                    }
                """.trimIndent()
            ).let { it as kotlinx.serialization.json.JsonObject }
        )

        assertEquals(300L, usage.primary?.windowMinutes)
        assertEquals(25.5, usage.primary?.usedPercent ?: 0.0, 0.0)
        assertEquals(10_080L, usage.secondary?.windowMinutes)
        assertEquals(70.0, usage.secondary?.usedPercent ?: 0.0, 0.0)
    }

    @Test
    fun `usage headers support reset after seconds`() {
        val nowMillis = 1_700_000_000_000L
        val usage = parseCodexUsage(
            Headers.headersOf(
                "x-codex-primary-used-percent", "50",
                "x-codex-primary-reset-after-seconds", "60",
            ),
            nowMillis = nowMillis,
        )

        assertNotNull(usage)
        assertEquals(1_700_000_000L + 60, usage!!.primary!!.resetsAt)
    }

    @Test
    fun `free usage exposes monthly limit without empty secondary window`() {
        val usage = parseCodexUsage(
            json.parseToJsonElement(
                """
                    {
                      "rate_limit": {
                        "primary_window": {
                          "used_percent": 12,
                          "limit_window_seconds": 2592000
                        },
                        "secondary_window": null
                      }
                    }
                """.trimIndent()
            ).let { it as kotlinx.serialization.json.JsonObject }
        )

        assertEquals(43_200L, usage.primary?.windowMinutes)
        assertNull(usage.secondary)
    }

    @Test
    fun `round robin skips disabled invalid and exhausted accounts`() {
        val accounts = listOf(
            account("disabled", enabled = false),
            account("invalid", status = CodexTokenStatus.INVALID),
            account(
                "exhausted",
                usage = CodexUsageSnapshot(
                    primary = CodexUsageWindow(usedPercent = 100.0, resetsAt = 2_000_000_000)
                )
            ),
            account("available"),
        )

        assertEquals(3, selectCodexAccountIndex(accounts, startIndex = 0, nowMillis = 1_000))
        assertNull(selectCodexAccountIndex(accounts.dropLast(1), startIndex = 0, nowMillis = 1_000))
    }

    @Test
    fun `selectCodexAccountIndex skips excluded accounts`() {
        val accounts = listOf(
            account("acc-a"),
            account("acc-b"),
            account("acc-c"),
        )

        assertEquals(
            1,
            selectCodexAccountIndex(
                accounts,
                startIndex = 0,
                nowMillis = 1_000,
                excludedAccountIds = setOf("acc-a"),
            ),
        )
        assertNull(
            selectCodexAccountIndex(
                accounts,
                startIndex = 0,
                nowMillis = 1_000,
                excludedAccountIds = setOf("acc-a", "acc-b", "acc-c"),
            ),
        )
    }

    @Test
    fun `acquireAccount pins same session without extra store writes, load-balances distinct sessions and fails over`() = runBlocking {
        val storage = InMemoryCodexStorage(
            CodexAccountState(accounts = listOf(account("acc-a"), account("acc-b")))
        )
        val repo = CodexAccountRepository(storage, OkHttpClient(), json)

        // Session 1 binds to acc-a and reuses it across requests without advancing nextAccountIndex or writing disk.
        assertEquals("acc-a", repo.acquireAccount("conv-1").id)
        val writesAfterBind1 = storage.writeCount
        assertEquals("acc-a", repo.acquireAccount("conv-1").id)
        assertEquals(writesAfterBind1, storage.writeCount)

        // Distinct session 2 load-balances to acc-b.
        assertEquals("acc-b", repo.acquireAccount("conv-2").id)
        assertEquals("acc-a", repo.acquireAccount("conv-1").id)
        assertEquals("acc-b", repo.acquireAccount("conv-2").id)

        // Exhausting acc-a triggers failover to acc-b and updates conv-1's sticky binding.
        repo.updateUsage(
            "acc-a",
            CodexUsageSnapshot(primary = CodexUsageWindow(usedPercent = 100.0, resetsAt = 2_000_000_000)),
        )
        assertEquals("acc-b", repo.acquireAccount("conv-1").id)

        // Disabling acc-b fails when no other account is available; re-enabling + clearing usage restores acc-a.
        repo.updateUsage("acc-a", CodexUsageSnapshot(primary = CodexUsageWindow(usedPercent = 10.0)))
        repo.setEnabled("acc-b", false)
        assertEquals("acc-a", repo.acquireAccount("conv-1").id)
        assertEquals("acc-a", repo.acquireAccount("conv-2").id)

        // Marking invalid or deleting clears sticky affinity.
        repo.setEnabled("acc-b", true)
        repo.markInvalid("acc-a")
        assertEquals("acc-b", repo.acquireAccount("conv-1").id)
        repo.delete("acc-b")
        assertTrue(runCatching { repo.acquireAccount("conv-1") }.isFailure)
    }

    @Test
    fun `acquireAccount prunes sticky affinity on refresh 401 and propagates CancellationException`() = runBlocking {
        val expiredA = account("acc-a").copy(expiresAt = 0L)
        val freshB = account("acc-b")
        val storage = InMemoryCodexStorage(CodexAccountState(accounts = listOf(expiredA, freshB)))
        val refreshClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(401)
                    .message("Unauthorized")
                    .body("""{"error":"invalid_grant"}""".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val repo = CodexAccountRepository(storage, refreshClient, json)

        // Expired acc-a fails refresh with 401 -> marked INVALID and fails over to acc-b.
        assertEquals("acc-b", repo.acquireAccount("conv-refresh").id)
        assertEquals(CodexTokenStatus.INVALID, repo.accounts.value.first { it.id == "acc-a" }.tokenStatus)

        // Real coroutine cancellation during token refresh must propagate rather than falling over to acc-b.
        val cancelStorage = InMemoryCodexStorage(CodexAccountState(accounts = listOf(expiredA, freshB)))
        val refreshStarted = CountDownLatch(1)
        val releaseRefresh = CountDownLatch(1)
        val fellOverToB = AtomicBoolean(false)
        val cancelClient = OkHttpClient.Builder()
            .addInterceptor {
                refreshStarted.countDown()
                releaseRefresh.await(5, TimeUnit.SECONDS)
                throw IOException("cancelled")
            }
            .build()
        val cancelRepo = CodexAccountRepository(cancelStorage, cancelClient, json)
        val caughtCancellation = AtomicBoolean(false)
        withTimeout(10_000) {
            val job = launch(Dispatchers.Default) {
                try {
                    val acquired = cancelRepo.acquireAccount("conv-cancel")
                    if (acquired.id == "acc-b") fellOverToB.set(true)
                } catch (e: CancellationException) {
                    caughtCancellation.set(true)
                    throw e
                }
            }
            assertTrue(refreshStarted.await(5, TimeUnit.SECONDS))
            job.cancel()
            releaseRefresh.countDown()
            job.join()
            assertTrue(job.isCancelled)
            assertTrue(caughtCancellation.get())
            assertEquals(false, fellOverToB.get())
        }
    }

    @Test
    fun `CodexTurnStateStore replays within one turn and resets across turns, accounts and models`() {
        val store = CodexTurnStateStore()

        // First step of turn-1 has no token yet, then captures the first server token (OnceLock semantics).
        assertNull(store.prepareAndGet("conv-1", "turn-1", "acc-a", "gpt-6.3-astra"))
        store.recordIfAbsent("conv-1", "turn-1", "acc-a", "gpt-6.3-astra", "ts-1")
        store.recordIfAbsent("conv-1", "turn-1", "acc-a", "gpt-6.3-astra", "ts-2-ignored")
        assertEquals("ts-1", store.prepareAndGet("conv-1", "turn-1", "acc-a", "gpt-6.3-astra"))

        // Next user turn must NOT replay the previous turn's token, and late writes from turn-1 are ignored.
        assertNull(store.prepareAndGet("conv-1", "turn-2", "acc-a", "gpt-6.3-astra"))
        store.recordIfAbsent("conv-1", "turn-1", "acc-a", "gpt-6.3-astra", "ts-late")
        assertNull(store.prepareAndGet("conv-1", "turn-2", "acc-a", "gpt-6.3-astra"))
        store.recordIfAbsent("conv-1", "turn-2", "acc-a", "gpt-6.3-astra", "ts-turn-2")
        assertEquals("ts-turn-2", store.prepareAndGet("conv-1", "turn-2", "acc-a", "gpt-6.3-astra"))

        // Switching account or model clears routing state.
        assertNull(store.prepareAndGet("conv-1", "turn-2", "acc-b", "gpt-6.3-astra"))
        store.recordIfAbsent("conv-1", "turn-2", "acc-b", "gpt-6.3-astra", "ts-b")
        assertNull(store.prepareAndGet("conv-1", "turn-2", "acc-b", "gpt-6.2-sol"))
        store.recordIfAbsent("conv-1", "turn-2", "acc-b", "gpt-6.2-sol", "ts-sol")
        assertEquals("ts-sol", store.prepareAndGet("conv-1", "turn-2", "acc-b", "gpt-6.2-sol"))

        // Also seed a second conversation owned by acc-b so we verify global clearForAccount.
        assertNull(store.prepareAndGet("conv-2", "turn-9", "acc-b", "gpt-6.2-sol"))
        store.recordIfAbsent("conv-2", "turn-9", "acc-b", "gpt-6.2-sol", "ts-conv-2")

        // Clearing on 401 drops every session owned by that invalidated account across all conversations.
        store.clearForAccount("acc-a")
        assertEquals("ts-sol", store.prepareAndGet("conv-1", "turn-2", "acc-b", "gpt-6.2-sol"))
        assertEquals("ts-conv-2", store.prepareAndGet("conv-2", "turn-9", "acc-b", "gpt-6.2-sol"))
        store.clearForAccount("acc-b")
        assertNull(store.prepareAndGet("conv-1", "turn-2", "acc-b", "gpt-6.2-sol"))
        assertNull(store.prepareAndGet("conv-2", "turn-9", "acc-b", "gpt-6.2-sol"))

        // Blank or missing session/turn ids are safe no-ops.
        assertNull(store.prepareAndGet(null, "turn-1", "acc-a", "gpt-6.3-astra"))
        assertNull(store.prepareAndGet("conv-1", "   ", "acc-a", "gpt-6.3-astra"))
    }

    @Test
    fun `CodexProvider sends cache headers and prompt_cache_key, replays x-codex-turn-state per turn, and re-acquires on stream retry`() = runBlocking {
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
        val capturedRequests = mutableListOf<Pair<Request, String>>()
        val responseQueue = ArrayDeque<(Request) -> Response>()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val bodyText = Buffer().also { req.body?.writeTo(it) }.readUtf8()
                capturedRequests += req to bodyText
                responseQueue.removeFirst().invoke(req)
            }
            .build()
        val storage = InMemoryCodexStorage(
            CodexAccountState(accounts = listOf(account("acc-a"), account("acc-b")))
        )
        val repo = CodexAccountRepository(storage, client, json)
        val provider = CodexProvider(client, repo, json, AppScope())
        val setting = ProviderSetting.Codex()
        val model = Model(modelId = "gpt-6.3-astra", displayName = "GPT-6.3-Astra")

        fun okSseResponse(req: Request, turnState: String?, cachedTokens: Int): Response {
            val builder = Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Content-Type", "text/event-stream")
            if (turnState != null) builder.header("x-codex-turn-state", turnState)
            val payload = buildString {
                append("event: response.output_text.delta\n")
                append("data: {\"type\":\"response.output_text.delta\",\"item_id\":\"msg_1\",\"content_index\":0,\"delta\":\"ok\"}\n\n")
                append("event: response.completed\n")
                append("data: {\"type\":\"response.completed\",\"response\":{\"id\":\"resp_1\",\"model\":\"gpt-6.3-astra\",\"status\":\"completed\",\"usage\":{\"input_tokens\":1000,\"output_tokens\":20,\"total_tokens\":1020,\"input_tokens_details\":{\"cached_tokens\":")
                append(cachedTokens)
                append("}}}}\n\n")
            }
            return builder.body(payload.toResponseBody("text/event-stream".toMediaType())).build()
        }

        // 1) Error 500 response carrying x-codex-turn-state must NOT be cached, and user-supplied header is stripped.
        responseQueue += { req ->
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(500)
                .message("Server Error")
                .header("x-codex-turn-state", "ts-from-500-ignored")
                .body("boom".toResponseBody("text/plain".toMediaType()))
                .build()
        }
        val paramsTurn1 = TextGenerationParams(
            model = model,
            sessionId = "conv-cache",
            turnId = "turn-1",
            customHeaders = listOf(CustomHeader("X-Codex-Turn-State", "user-injected-stale")),
        )
        assertTrue(runCatching { provider.generateText(setting, listOf(UIMessage.user("hi")), paramsTurn1) }.isFailure)
        assertNull(capturedRequests.last().first.header("x-codex-turn-state"))

        // 2) Step 1 of turn-1 succeeds with x-codex-turn-state="ts-turn-1" and cached_tokens=768.
        // generateText must still issue an SSE request (the Codex backend is streaming-only).
        responseQueue += { req -> okSseResponse(req, "ts-turn-1", cachedTokens = 768) }
        val res1 = provider.generateText(setting, listOf(UIMessage.user("hi")), paramsTurn1)
        assertEquals(768, res1.usage?.cachedTokens)
        assertEquals("ok", res1.message.toText())
        val (req1, body1) = capturedRequests.last()
        assertEquals("text/event-stream", req1.header("Accept"))
        assertEquals("true", json.parseToJsonElement(body1).jsonObject["stream"]?.jsonPrimitive?.content)
        assertEquals("conv-cache", req1.header("session-id"))
        assertEquals("conv-cache", req1.header("thread-id"))
        assertEquals("conv-cache", req1.header("x-client-request-id"))
        assertNull(req1.header("X-Session-ID"))
        assertNull(req1.header("x-codex-turn-state"))
        assertEquals("conv-cache", json.parseToJsonElement(body1).jsonObject["prompt_cache_key"]?.jsonPrimitive?.content)

        // 3) Step 2 of the SAME turn-1 replays x-codex-turn-state="ts-turn-1" on the SAME sticky account.
        responseQueue += { req -> okSseResponse(req, "ts-turn-1-second-ignored", cachedTokens = 900) }
        provider.generateText(setting, listOf(UIMessage.user("step 2")), paramsTurn1)
        val req2 = capturedRequests.last().first
        assertEquals("ts-turn-1", req2.header("x-codex-turn-state"))
        assertEquals(req1.header("ChatGPT-Account-Id"), req2.header("ChatGPT-Account-Id"))

        // 4) Turn-2 MUST NOT replay turn-1's x-codex-turn-state, while keeping the same sticky account & session-id.
        val paramsTurn2 = paramsTurn1.copy(turnId = "turn-2", customHeaders = emptyList())
        responseQueue += { req -> okSseResponse(req, "ts-turn-2", cachedTokens = 950) }
        provider.generateText(setting, listOf(UIMessage.user("next turn")), paramsTurn2)
        val req3 = capturedRequests.last().first
        assertNull(req3.header("x-codex-turn-state"))
        assertEquals(req1.header("ChatGPT-Account-Id"), req3.header("ChatGPT-Account-Id"))

        // 5) HTTP 401 globally clears turn state and invalidates acc-a so the next call fails over to acc-b cleanly.
        responseQueue += { req ->
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(401)
                .message("Unauthorized")
                .body("invalid token".toResponseBody("text/plain".toMediaType()))
                .build()
        }
        assertTrue(runCatching { provider.generateText(setting, listOf(UIMessage.user("401")), paramsTurn2) }.isFailure)
        assertEquals("ts-turn-2", capturedRequests.last().first.header("x-codex-turn-state"))
        withTimeout(5_000) {
            while (repo.accounts.value.first { it.id == "acc-a" }.tokenStatus != CodexTokenStatus.INVALID) {
                kotlinx.coroutines.delay(10)
            }
        }

        // 6) streamText re-acquires fresh account & turn state on retryWhen re-collection.
        // Attempt 1 lands on acc-b (no turn state yet), captures x-codex-turn-state="ts-stream-b", then emits an SSE error.
        // Attempt 2 (via retryWhen) re-runs streamText's flow body and replays "ts-stream-b" on acc-b, receiving cached_tokens=800.
        val sseErrorPayload = "event: error\n" +
            "data: {\"type\":\"error\",\"error\":{\"message\":\"transient\"}}\n\n"
        val sseSuccessPayload = "event: response.completed\n" +
            "data: {\"type\":\"response.completed\",\"response\":{\"id\":\"resp_s\",\"model\":\"gpt-6.3-astra\",\"status\":\"completed\",\"usage\":{\"input_tokens\":1000,\"output_tokens\":10,\"total_tokens\":1010,\"input_tokens_details\":{\"cached_tokens\":800}}}}\n\n"
        responseQueue += { req ->
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Content-Type", "text/event-stream")
                .header("x-codex-turn-state", "ts-stream-b")
                .body(sseErrorPayload.toResponseBody("text/event-stream".toMediaType()))
                .build()
        }
        responseQueue += { req ->
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Content-Type", "text/event-stream")
                .header("x-codex-turn-state", "ts-stream-b-second-ignored")
                .body(sseSuccessPayload.toResponseBody("text/event-stream".toMediaType()))
                .build()
        }
        val attempts = AtomicInteger(0)
        val chunks = withTimeout(10_000) {
            provider.streamText(setting, listOf(UIMessage.user("stream")), paramsTurn2)
                .retryWhen { _, attempt ->
                    attempts.incrementAndGet()
                    attempt == 0L
                }
                .toList()
        }
        assertEquals(1, attempts.get())
        assertTrue(chunks.filterIsInstance<StreamChunk.Usage>().any { it.usage.cachedTokens == 800 })
        val firstStreamReq = capturedRequests[capturedRequests.size - 2].first
        val retryStreamReq = capturedRequests.last().first
        assertEquals("workspace-acc-b", firstStreamReq.header("ChatGPT-Account-Id"))
        assertNull(firstStreamReq.header("x-codex-turn-state"))
        assertEquals("workspace-acc-b", retryStreamReq.header("ChatGPT-Account-Id"))
        assertEquals("ts-stream-b", retryStreamReq.header("x-codex-turn-state"))
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `auto reasoning omits Codex effort`() {
        assertNull(codexReasoningEffort(ReasoningLevel.AUTO))
        assertEquals("high", codexReasoningEffort(ReasoningLevel.HIGH))
    }

    @Test
    fun `incomplete response exposes its reason`() {
        val payload = json.parseToJsonElement(
            """
                {
                  "response": {
                    "incomplete_details": {
                      "reason": "max_output_tokens"
                    }
                  }
                }
            """.trimIndent()
        ).let { it as kotlinx.serialization.json.JsonObject }

        assertEquals(
            "Codex response incomplete: max_output_tokens",
            parseCodexIncompleteMessage(payload),
        )
    }

    @Test
    fun `only authentication rejection invalidates refreshed account`() {
        assertTrue(
            isCodexRefreshAuthenticationFailure(
                statusCode = 400,
                responseBody = """{"error":"invalid_grant"}""",
                json = json,
            )
        )
        assertTrue(isCodexRefreshAuthenticationFailure(401, "", json))
        assertEquals(
            false,
            isCodexRefreshAuthenticationFailure(
                statusCode = 500,
                responseBody = """{"error":"server_error"}""",
                json = json,
            )
        )
        assertEquals(
            false,
            isCodexRefreshAuthenticationFailure(
                statusCode = 400,
                responseBody = "temporarily malformed",
                json = json,
            )
        )
    }

    @Test
    fun `parseCodexModels resolves context window, capabilities and existing hidden models`() {
        val existingHidden = Model(
            modelId = "gpt-5.3-codex",
            displayName = "Saved 5.3",
            abilities = emptyList(),
            contextLength = null,
        )
        val provider = ProviderSetting.Codex(models = listOf(existingHidden))
        val payload = """
            {
              "models": [
                {
                  "slug": "gpt-6.3-astra",
                  "display_name": "GPT-6.3-Astra",
                  "visibility": "list",
                  "context_window": 272000,
                  "max_context_window": 872000,
                  "input_modalities": ["text", "image", "audio"],
                  "supported_reasoning_levels": [
                    {"effort": "low"},
                    {"effort": "medium"},
                    {"effort": "high"},
                    {"effort": "xhigh"},
                    {"effort": "max"},
                    {"effort": "ultra"},
                    {"effort": "persistent"}
                  ],
                  "supports_reasoning_summaries": true
                },
                {
                  "slug": "gpt-6.2-sol",
                  "display_name": "GPT-6.2-Sol",
                  "visibility": "list",
                  "context_window": 500000,
                  "input_modalities": ["text"],
                  "supported_reasoning_levels": [],
                  "supports_reasoning_summaries": false
                },
                {
                  "slug": "gpt-5.3-codex",
                  "display_name": "GPT-5.3-Codex",
                  "visibility": "hide",
                  "context_window": 272000,
                  "input_modalities": ["text", "image"],
                  "supported_reasoning_levels": [
                    {"effort": "low"},
                    {"effort": "high"}
                  ],
                  "supports_reasoning_summaries": true
                },
                {
                  "slug": "codex-auto-review",
                  "display_name": "Codex Auto Review",
                  "visibility": "hide",
                  "context_window": 272000
                }
              ]
            }
        """.trimIndent()

        val parsed = parseCodexModels(payload, json, provider)
        assertEquals(listOf("gpt-6.3-astra", "gpt-6.2-sol", "gpt-5.3-codex"), parsed.map { it.modelId })

        val astra = parsed[0]
        assertEquals(272_000, astra.contextLength)
        assertEquals(listOf(Modality.TEXT, Modality.IMAGE), astra.inputModalities)
        assertEquals(listOf(ModelAbility.TOOL, ModelAbility.REASONING), astra.abilities)
        assertEquals(
            listOf(
                ReasoningLevel.LOW,
                ReasoningLevel.MEDIUM,
                ReasoningLevel.HIGH,
                ReasoningLevel.XHIGH,
                ReasoningLevel.MAX,
            ),
            astra.supportedReasoningLevels,
        )
        assertEquals("chatgpt.com/backend-api/codex:gpt-6.3-astra", astra.capabilityScope)
        assertEquals(
            listOf(
                ReasoningLevel.AUTO,
                ReasoningLevel.LOW,
                ReasoningLevel.MEDIUM,
                ReasoningLevel.HIGH,
                ReasoningLevel.XHIGH,
                ReasoningLevel.MAX,
            ),
            astra.reasoningOptions(provider),
        )

        val sol = parsed[1]
        assertEquals(500_000, sol.contextLength)
        assertEquals(listOf(Modality.TEXT), sol.inputModalities)
        assertEquals(listOf(ModelAbility.TOOL), sol.abilities)
        assertTrue(sol.supportedReasoningLevels.isEmpty())

        val refreshedProvider = provider.refreshAdvertisedModels(parsed) as ProviderSetting.Codex
        val refreshedHidden = refreshedProvider.models.single()
        assertEquals(existingHidden.id, refreshedHidden.id)
        assertEquals("Saved 5.3", refreshedHidden.displayName)
        assertEquals(272_000, refreshedHidden.contextLength)
        assertEquals(listOf(ModelAbility.TOOL, ModelAbility.REASONING), refreshedHidden.abilities)
        assertEquals(listOf(ReasoningLevel.LOW, ReasoningLevel.HIGH), refreshedHidden.supportedReasoningLevels)
    }

    @Test
    fun `parseCodexModels handles null or omitted input_modalities, omitted visibility and max_context_window fallback`() {
        val provider = ProviderSetting.Codex()
        val payload = """
            {
              "models": [
                {
                  "slug": "codex-null-modalities",
                  "input_modalities": null,
                  "max_context_window": 400000
                },
                {
                  "slug": "codex-omitted-modalities",
                  "visibility": "list",
                  "context_window": 272000
                },
                {
                  "slug": "codex-audio-only-array",
                  "visibility": "list",
                  "input_modalities": ["audio"]
                }
              ]
            }
        """.trimIndent()

        val parsed = parseCodexModels(payload, json, provider)
        assertEquals(
            listOf("codex-null-modalities", "codex-omitted-modalities", "codex-audio-only-array"),
            parsed.map { it.modelId },
        )
        assertEquals(listOf(Modality.TEXT, Modality.IMAGE), parsed[0].inputModalities)
        assertEquals(400_000, parsed[0].contextLength)
        assertEquals(listOf(Modality.TEXT, Modality.IMAGE), parsed[1].inputModalities)
        assertEquals(272_000, parsed[1].contextLength)
        assertEquals(listOf(Modality.TEXT), parsed[2].inputModalities)
    }

    @Test
    fun `failed credential save keeps in-memory accounts unchanged`() = runBlocking {
        val storage = InMemoryCodexStorage(
            CodexAccountState(accounts = listOf(account("acc-a"), account("acc-b")))
        )
        val repo = CodexAccountRepository(storage, OkHttpClient(), json)
        repo.ensureLoaded()
        assertEquals(listOf("acc-a", "acc-b"), repo.accounts.value.map { it.id })

        storage.failWrites = true
        val error = runCatching { repo.setEnabled("acc-a", false) }.exceptionOrNull()
        assertTrue(error is CredentialWriteException)
        assertEquals(listOf("acc-a", "acc-b"), repo.accounts.value.map { it.id })
        assertTrue(repo.accounts.value.first { it.id == "acc-a" }.enabled)
        assertEquals(listOf("acc-a", "acc-b"), (storage.load() as CredentialLoadResult.Loaded).state.accounts.map { it.id })
    }

    @Test
    fun `temporary read failure blocks replacement then login retains existing accounts`() = runBlocking {
        val storage = InMemoryCodexStorage(
            CodexAccountState(accounts = listOf(account("a"), account("b")))
        ).apply { loadResult = CredentialLoadResult.Unreadable(CredentialFailure.IO) }
        val repo = CodexAccountRepository(storage, OkHttpClient(), json)
        repo.ensureLoaded()
        assertTrue(runCatching { repo.saveLogin(loginTokenJson()) }.isFailure)
        assertEquals(0, storage.writeCount)
        storage.loadResult = null
        val login = repo.saveLogin(loginTokenJson())
        assertEquals(setOf("a", "b", login.id), repo.accounts.value.map { it.id }.toSet())
        assertEquals(0, storage.replaceCount)
    }

    @Test
    fun `unreadable credentials are reported explicitly and login replaces after quarantine`() = runBlocking {
        val storage = InMemoryCodexStorage().apply {
            loadResult = CredentialLoadResult.Unreadable(CredentialFailure.CORRUPT)
        }
        val repo = CodexAccountRepository(storage, OkHttpClient(), json)

        val acquireError = runCatching { repo.acquireAccount() }.exceptionOrNull()
        assertTrue(acquireError is CredentialUnreadableException)
        assertEquals(CredentialFailure.CORRUPT, (acquireError as CredentialUnreadableException).failure)
        assertTrue(acquireError.message.orEmpty().contains("unreadable"))
        assertEquals(
            CredentialStatus.Unreadable(CredentialFailure.CORRUPT),
            repo.credentialStatus.value,
        )
        assertEquals(emptyList<CodexAccount>(), repo.accounts.value)

        val account = repo.saveLogin(loginTokenJson())
        assertEquals("user-1:account-1", account.id)
        assertEquals(1, storage.replaceCount)
        assertEquals(CredentialStatus.Ready, repo.credentialStatus.value)
        assertEquals(listOf(account), repo.accounts.value)
    }

    @Test
    fun `rotation failure keeps refreshed token in memory and retries saving on next acquire`() = runBlocking {
        val storage = InMemoryCodexStorage(
            CodexAccountState(
                accounts = listOf(
                    account("acc-a").copy(
                        accessToken = "old-access",
                        refreshToken = "old-refresh",
                        expiresAt = 0L,
                    )
                )
            )
        )
        val calls = AtomicInteger(0)
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                calls.incrementAndGet()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(
                        """{"access_token":"new-access","refresh_token":"new-refresh","expires_in":3600}"""
                            .toResponseBody("application/json".toMediaType())
                    )
                    .build()
            }
            .build()
        val repo = CodexAccountRepository(storage, client, json)
        storage.failWrites = true

        val acquired = repo.acquireAccount()

        assertEquals("new-access", acquired.accessToken)
        assertEquals("new-refresh", acquired.refreshToken)
        assertEquals(CredentialStatus.Degraded, repo.credentialStatus.value)
        assertEquals("new-refresh", repo.accounts.value.single().refreshToken)
        assertEquals(
            "old-refresh",
            (storage.load() as CredentialLoadResult.Loaded).state.accounts.single().refreshToken,
        )

        storage.failWrites = false
        val next = repo.acquireAccount()

        assertEquals("new-access", next.accessToken)
        assertEquals(CredentialStatus.Ready, repo.credentialStatus.value)
        assertEquals(
            "new-refresh",
            (storage.load() as CredentialLoadResult.Loaded).state.accounts.single().refreshToken,
        )
        assertEquals(1, calls.get())
    }

    @Test
    fun `rotation cancellation keeps refreshed token in memory and retries saving on next acquire`() = runBlocking {
        val storage = InMemoryCodexStorage(
            CodexAccountState(
                accounts = listOf(
                    account("acc-a").copy(
                        accessToken = "old-access",
                        refreshToken = "old-refresh",
                        expiresAt = 0L,
                    )
                )
            )
        )
        val calls = AtomicInteger(0)
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                calls.incrementAndGet()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(
                        """{"access_token":"new-access","refresh_token":"new-refresh","expires_in":3600}"""
                            .toResponseBody("application/json".toMediaType())
                    )
                    .build()
            }
            .build()
        val repo = CodexAccountRepository(storage, client, json)
        storage.throwCancellationOnWrite = true

        val error = runCatching { repo.acquireAccount() }.exceptionOrNull()

        assertTrue(error is CancellationException)
        assertEquals("new-access", repo.accounts.value.single().accessToken)
        assertEquals("new-refresh", repo.accounts.value.single().refreshToken)
        assertEquals(CredentialStatus.Degraded, repo.credentialStatus.value)
        assertEquals(
            "old-refresh",
            (storage.load() as CredentialLoadResult.Loaded).state.accounts.single().refreshToken,
        )

        storage.throwCancellationOnWrite = false
        val next = repo.acquireAccount()

        assertEquals("new-access", next.accessToken)
        assertEquals("new-refresh", next.refreshToken)
        assertEquals(CredentialStatus.Ready, repo.credentialStatus.value)
        assertEquals(
            "new-refresh",
            (storage.load() as CredentialLoadResult.Loaded).state.accounts.single().refreshToken,
        )
        assertEquals(1, calls.get())
    }

    private class InMemoryCodexStorage(
        private var state: CodexAccountState = CodexAccountState(),
    ) : CodexStateStorage {
        var writeCount: Int = 0
            private set
        var replaceCount: Int = 0
            private set
        var loadResult: CredentialLoadResult<CodexAccountState>? = null
        var failWrites: Boolean = false
        var throwCancellationOnWrite: Boolean = false

        override suspend fun load(): CredentialLoadResult<CodexAccountState> =
            loadResult ?: CredentialLoadResult.Loaded(state)

        override suspend fun save(state: CodexAccountState) {
            if (throwCancellationOnWrite) throw CancellationException("injected write cancellation")
            if (failWrites) throw CredentialWriteException("injected write failure")
            this.state = state
            writeCount++
        }

        override suspend fun replaceAfterUnreadable(state: CodexAccountState) {
            if (throwCancellationOnWrite) throw CancellationException("injected write cancellation")
            if (failWrites) throw CredentialWriteException("injected write failure")
            this.state = state
            replaceCount++
            writeCount++
        }
    }

    private fun loginTokenJson(
        accessToken: String = "access-token",
        refreshToken: String = "refresh-token",
    ): String {
        val payload = """
            {
              "sub": "user-1",
              "email": "user@example.com",
              "name": "Test User",
              "https://api.openai.com/auth": {
                "chatgpt_account_id": "account-1",
                "chatgpt_user_id": "user-1"
              }
            }
        """.trimIndent()
        val idToken = listOf("{}", payload, "signature")
            .joinToString(".") { Base64.getUrlEncoder().withoutPadding().encodeToString(it.encodeToByteArray()) }
        return """{"access_token":"$accessToken","refresh_token":"$refreshToken","id_token":"$idToken","expires_in":3600}"""
    }

    @Test
    fun `provider validator rejects negative rotation index blank and duplicate ids`() {
        val valid = account("acc-a")
        val negative = assertThrows(IllegalArgumentException::class.java) {
            validateCodexAccountState(CodexAccountState(accounts = listOf(valid), nextAccountIndex = -1))
        }
        assertEquals("Invalid next account index", negative.message)
        val blank = assertThrows(IllegalArgumentException::class.java) {
            validateCodexAccountState(CodexAccountState(accounts = listOf(valid.copy(id = " "))))
        }
        assertEquals("Blank account id", blank.message)
        val duplicate = assertThrows(IllegalArgumentException::class.java) {
            validateCodexAccountState(CodexAccountState(accounts = listOf(valid, account("acc-a"))))
        }
        assertEquals("Duplicate account ids", duplicate.message)
        validateCodexAccountState(CodexAccountState(accounts = listOf(valid)))
    }

    private fun account(
        id: String,
        enabled: Boolean = true,
        status: CodexTokenStatus = CodexTokenStatus.AVAILABLE,
        usage: CodexUsageSnapshot? = null,
    ) = CodexAccount(
        id = id,
        name = id,
        chatgptAccountId = "workspace-$id",
        accessToken = "token",
        refreshToken = "refresh",
        expiresAt = Long.MAX_VALUE,
        enabled = enabled,
        tokenStatus = status,
        usage = usage,
    )
}
