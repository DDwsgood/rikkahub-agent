package me.rerere.rikkahub.data.gemini

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.data.credential.AccountStateStorage
import me.rerere.rikkahub.data.credential.CredentialFailure
import me.rerere.rikkahub.data.credential.CredentialLoadResult
import me.rerere.rikkahub.data.credential.CredentialStatus
import me.rerere.rikkahub.data.credential.CredentialUnreadableException
import me.rerere.rikkahub.data.credential.CredentialWriteException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class GeminiAccountTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun account(
        id: String,
        enabled: Boolean = true,
        tokenStatus: GeminiTokenStatus = GeminiTokenStatus.AVAILABLE,
    ) = GeminiAccount(
        id = id,
        name = id,
        projectId = "project-$id",
        accessToken = "access-$id",
        refreshToken = "refresh-$id",
        expiresAt = Long.MAX_VALUE,
        enabled = enabled,
        tokenStatus = tokenStatus,
    )

    @Test
    fun `an enabled account with a live token is available`() {
        assertTrue(account("a").isAvailable())
    }

    @Test
    fun `a disabled account is not available`() {
        assertFalse(account("a", enabled = false).isAvailable())
    }

    @Test
    fun `an invalid token makes an account unavailable`() {
        assertFalse(account("a", tokenStatus = GeminiTokenStatus.INVALID).isAvailable())
    }

    @Test
    fun `an expired token is still selectable so the caller gets a chance to refresh it`() {
        // acquireAccount() refreshes whatever it picks, so treating EXPIRED as unavailable here
        // would strand the only signed-in account permanently after its first hour.
        assertTrue(account("a", tokenStatus = GeminiTokenStatus.EXPIRED).isAvailable())
    }

    @Test
    fun `selection starts at the rotation index`() {
        val accounts = listOf(account("a"), account("b"), account("c"))
        assertEquals(1, selectGeminiAccountIndex(accounts, startIndex = 1))
    }

    @Test
    fun `selection wraps past the end of the list`() {
        val accounts = listOf(account("a"), account("b"), account("c"))
        assertEquals(0, selectGeminiAccountIndex(accounts, startIndex = 3))
    }

    @Test
    fun `selection skips unavailable accounts`() {
        val accounts = listOf(
            account("a", enabled = false),
            account("b", tokenStatus = GeminiTokenStatus.INVALID),
            account("c"),
        )
        assertEquals(2, selectGeminiAccountIndex(accounts, startIndex = 0))
    }

    @Test
    fun `selection returns null when every account is unavailable`() {
        val accounts = listOf(
            account("a", enabled = false),
            account("b", tokenStatus = GeminiTokenStatus.INVALID),
        )
        assertNull(selectGeminiAccountIndex(accounts, startIndex = 0))
    }

    @Test
    fun `selection returns null for an empty list`() {
        assertNull(selectGeminiAccountIndex(emptyList(), startIndex = 0))
    }

    @Test
    fun `acquireAccount skips no-op rotation write for a single account`() = runBlocking {
        val storage = InMemoryGeminiStorage(
            GeminiAccountState(accounts = listOf(account("a")))
        )
        val repo = GeminiAccountRepository(storage, OkHttpClient(), json)

        val acquired = repo.acquireAccount()

        assertEquals("a", acquired.id)
        assertEquals(0, storage.writeCount)
    }

    @Test
    fun `failed credential save keeps in-memory Gemini accounts unchanged`() = runBlocking {
        val storage = InMemoryGeminiStorage(
            GeminiAccountState(accounts = listOf(account("a")))
        )
        val repo = GeminiAccountRepository(storage, OkHttpClient(), json)
        assertEquals("a", repo.acquireAccount().id)
        storage.failWrites = true

        val error = runCatching { repo.setEnabled("a", false) }.exceptionOrNull()

        assertTrue(error is CredentialWriteException)
        assertTrue(repo.accounts.value.single().enabled)
        assertTrue((storage.load() as CredentialLoadResult.Loaded).state.accounts.single().enabled)
    }

    @Test
    fun `rotation failure keeps refreshed token in memory and retries saving on next acquire`() = runBlocking {
        val storage = InMemoryGeminiStorage(
            GeminiAccountState(
                accounts = listOf(
                    account("a").copy(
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
        val repo = GeminiAccountRepository(storage, client, json)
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
        val storage = InMemoryGeminiStorage(
            GeminiAccountState(
                accounts = listOf(
                    account("a").copy(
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
        val repo = GeminiAccountRepository(storage, client, json)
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

    @Test
    fun `unreadable Gemini credentials are reported instead of no-account error`() = runBlocking {
        val storage = InMemoryGeminiStorage().apply {
            loadResult = CredentialLoadResult.Unreadable(CredentialFailure.CORRUPT)
        }
        val repo = GeminiAccountRepository(storage, OkHttpClient(), json)

        val error = runCatching { repo.acquireAccount() }.exceptionOrNull()

        assertTrue(error is CredentialUnreadableException)
        assertTrue(error!!.message.orEmpty().contains("unreadable"))
        assertEquals(
            CredentialStatus.Unreadable(CredentialFailure.CORRUPT),
            repo.credentialStatus.value,
        )
    }

    @Test
    fun `provider validator rejects negative rotation index blank and duplicate ids`() {
        val valid = account("a")
        val negative = assertThrows(IllegalArgumentException::class.java) {
            validateGeminiAccountState(GeminiAccountState(accounts = listOf(valid), nextAccountIndex = -1))
        }
        assertEquals("Invalid next account index", negative.message)
        val blank = assertThrows(IllegalArgumentException::class.java) {
            validateGeminiAccountState(GeminiAccountState(accounts = listOf(valid.copy(id = " "))))
        }
        assertEquals("Blank account id", blank.message)
        val duplicate = assertThrows(IllegalArgumentException::class.java) {
            validateGeminiAccountState(GeminiAccountState(accounts = listOf(valid, account("a"))))
        }
        assertEquals("Duplicate account ids", duplicate.message)
        validateGeminiAccountState(GeminiAccountState(accounts = listOf(valid)))
    }

    private class InMemoryGeminiStorage(
        private var state: GeminiAccountState = GeminiAccountState(),
    ) : AccountStateStorage<GeminiAccountState> {
        var writeCount: Int = 0
            private set
        var loadResult: CredentialLoadResult<GeminiAccountState>? = null
        var failWrites: Boolean = false
        var throwCancellationOnWrite: Boolean = false

        override suspend fun load(): CredentialLoadResult<GeminiAccountState> =
            loadResult ?: CredentialLoadResult.Loaded(state)

        override suspend fun save(state: GeminiAccountState) {
            if (throwCancellationOnWrite) throw CancellationException("injected write cancellation")
            if (failWrites) throw CredentialWriteException("injected write failure")
            this.state = state
            writeCount++
        }

        override suspend fun replaceAfterUnreadable(state: GeminiAccountState) {
            if (throwCancellationOnWrite) throw CancellationException("injected write cancellation")
            if (failWrites) throw CredentialWriteException("injected write failure")
            this.state = state
            writeCount++
        }
    }

    @Test
    fun `a 401 is an authentication failure`() {
        assertTrue(isGeminiRefreshAuthenticationFailure(401, "", json))
    }

    @Test
    fun `a 400 invalid_grant is an authentication failure`() {
        assertTrue(
            isGeminiRefreshAuthenticationFailure(
                400,
                """{"error":"invalid_grant","error_description":"Token has been expired or revoked."}""",
                json,
            )
        )
    }

    @Test
    fun `a 400 that is not a grant problem is not an authentication failure`() {
        // Marking the account INVALID here would force a re-login over a transient or
        // malformed-request 400, which the user cannot act on.
        assertFalse(
            isGeminiRefreshAuthenticationFailure(400, """{"error":"invalid_request"}""", json)
        )
    }

    @Test
    fun `a 400 with an unparseable body is not an authentication failure`() {
        assertFalse(isGeminiRefreshAuthenticationFailure(400, "<html>bad gateway</html>", json))
    }

    @Test
    fun `a 500 is not an authentication failure`() {
        assertFalse(isGeminiRefreshAuthenticationFailure(500, "", json))
    }

    private fun load(body: String) = json.parseToJsonElement(body).jsonObject

    @Test
    fun `an account already on a tier is onboarded against that tier`() {
        // Regression: sign-in used to refuse any response carrying currentTier at all, which
        // rejected ordinary accounts that had already used Code Assist once. currentTier is the
        // tier to onboard against, not a signal that the account is unusable.
        val tier = selectGeminiTier(load("""{"currentTier":{"id":"free-tier"}}"""))
        assertNotNull(tier)
        assertEquals("free-tier", tier!!["id"]!!.jsonPrimitive.content)
    }

    @Test
    fun `the current tier wins over the default allowed tier`() {
        val tier = selectGeminiTier(
            load(
                """
                {"currentTier":{"id":"free-tier"},
                 "allowedTiers":[{"id":"legacy-tier","isDefault":true}]}
                """
            )
        )
        assertEquals("free-tier", tier!!["id"]!!.jsonPrimitive.content)
    }

    @Test
    fun `the default allowed tier is used when there is no current tier`() {
        val tier = selectGeminiTier(
            load(
                """
                {"allowedTiers":[{"id":"other-tier"},{"id":"free-tier","isDefault":true}]}
                """
            )
        )
        assertEquals("free-tier", tier!!["id"]!!.jsonPrimitive.content)
    }

    @Test
    fun `no tier information at all leaves the caller on its legacy fallback`() {
        assertNull(selectGeminiTier(load("{}")))
    }

    @Test
    fun `a project delivered as a bare string is read`() {
        assertEquals("proj-1", readProjectId(load("""{"p":"proj-1"}""")["p"]))
    }

    @Test
    fun `a project delivered as an object is read from its id`() {
        assertEquals("proj-1", readProjectId(load("""{"p":{"id":"proj-1"}}""")["p"]))
    }

    @Test
    fun `a missing or blank project reads as null`() {
        // A blank string here would be stored as the account's project and every later request
        // would 400 against it, so it has to be treated the same as an absent one.
        assertNull(readProjectId(null))
        assertNull(readProjectId(load("""{"p":""}""")["p"]))
        assertNull(readProjectId(load("""{"p":{}}""")["p"]))
    }
}
