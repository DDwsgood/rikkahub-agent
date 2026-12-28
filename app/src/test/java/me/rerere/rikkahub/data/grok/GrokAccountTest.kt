package me.rerere.rikkahub.data.grok

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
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
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

class GrokAccountTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun account(id: String) = GrokAccount(
        id = id,
        name = id,
        accessToken = "access-$id",
        refreshToken = "refresh-$id",
        expiresAt = Long.MAX_VALUE,
    )

    @Test
    fun `acquireAccount skips no-op rotation write for a single account`() = runBlocking {
        val storage = InMemoryGrokStorage(
            GrokAccountState(accounts = listOf(account("a")))
        )
        val repo = GrokAccountRepository(storage, OkHttpClient(), json)

        val acquired = repo.acquireAccount()

        assertEquals("a", acquired.id)
        assertEquals(0, storage.writeCount)
    }

    @Test
    fun `failed credential save keeps in-memory Grok accounts unchanged`() = runBlocking {
        val storage = InMemoryGrokStorage(
            GrokAccountState(accounts = listOf(account("a")))
        )
        val repo = GrokAccountRepository(storage, OkHttpClient(), json)
        assertEquals("a", repo.acquireAccount().id)
        storage.failWrites = true

        val error = runCatching { repo.setEnabled("a", false) }.exceptionOrNull()

        assertTrue(error is CredentialWriteException)
        assertTrue(repo.accounts.value.single().enabled)
        assertTrue((storage.load() as CredentialLoadResult.Loaded).state.accounts.single().enabled)
    }

    @Test
    fun `unreadable Grok credentials are reported and explicit login replaces them`() = runBlocking {
        val storage = InMemoryGrokStorage().apply {
            loadResult = CredentialLoadResult.Unreadable(CredentialFailure.CORRUPT)
        }
        val repo = GrokAccountRepository(storage, OkHttpClient(), json)

        val error = runCatching { repo.acquireAccount() }.exceptionOrNull()
        assertTrue(error is CredentialUnreadableException)
        assertEquals(
            CredentialStatus.Unreadable(CredentialFailure.CORRUPT),
            repo.credentialStatus.value,
        )

        val payload = """{"sub":"user-1","email":"user@example.com","name":"Test User"}"""
        val idToken = listOf("{}", payload, "signature")
            .joinToString(".") { Base64.getUrlEncoder().withoutPadding().encodeToString(it.encodeToByteArray()) }
        val tokenJson =
            """{"access_token":"access-token","refresh_token":"refresh-token","id_token":"$idToken","expires_in":3600}"""

        val account = repo.saveLogin(tokenJson)

        assertEquals("user-1", account.id)
        assertEquals(1, storage.replaceCount)
        assertEquals(CredentialStatus.Ready, repo.credentialStatus.value)
        assertEquals(listOf("user-1"), repo.accounts.value.map { it.id })
    }

    @Test
    fun `rotation failure keeps refreshed token in memory and retries saving on next acquire`() = runBlocking {
        val storage = InMemoryGrokStorage(
            GrokAccountState(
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
        val repo = GrokAccountRepository(storage, client, json)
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
        assertEquals(1, calls.get())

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
        val storage = InMemoryGrokStorage(
            GrokAccountState(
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
        val repo = GrokAccountRepository(storage, client, json)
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
    fun `credential status stays Loading until initial async load completes`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val storage = object : AccountStateStorage<GrokAccountState> {
            override suspend fun load(): CredentialLoadResult<GrokAccountState> {
                started.complete(Unit)
                release.await()
                return CredentialLoadResult.Loaded(GrokAccountState(accounts = listOf(account("a"))))
            }

            override suspend fun save(state: GrokAccountState) = Unit
            override suspend fun replaceAfterUnreadable(state: GrokAccountState) = Unit
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val repo = GrokAccountRepository(storage, OkHttpClient(), json, scope)
            withTimeout(5_000) { started.await() }
            assertEquals(CredentialStatus.Loading, repo.credentialStatus.value)
            assertTrue(repo.accounts.value.isEmpty())
            release.complete(Unit)
            withTimeout(5_000) { repo.credentialStatus.first { it != CredentialStatus.Loading } }
            assertEquals(CredentialStatus.Ready, repo.credentialStatus.value)
            assertEquals(listOf("a"), repo.accounts.value.map { it.id })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `ensureLoaded transitions a repository constructed without a scope`() = runBlocking {
        val storage = InMemoryGrokStorage(
            GrokAccountState(accounts = listOf(account("a")))
        )
        val repo = GrokAccountRepository(storage, OkHttpClient(), json)
        assertEquals(CredentialStatus.Loading, repo.credentialStatus.value)

        repo.ensureLoaded()

        assertEquals(CredentialStatus.Ready, repo.credentialStatus.value)
        assertEquals(listOf("a"), repo.accounts.value.map { it.id })
    }

    @Test
    fun `provider validator rejects negative rotation index blank and duplicate ids`() {
        val valid = account("a")
        val negative = assertThrows(IllegalArgumentException::class.java) {
            validateGrokAccountState(GrokAccountState(accounts = listOf(valid), nextAccountIndex = -1))
        }
        assertEquals("Invalid next account index", negative.message)
        val blank = assertThrows(IllegalArgumentException::class.java) {
            validateGrokAccountState(GrokAccountState(accounts = listOf(valid.copy(id = " "))))
        }
        assertEquals("Blank account id", blank.message)
        val duplicate = assertThrows(IllegalArgumentException::class.java) {
            validateGrokAccountState(GrokAccountState(accounts = listOf(valid, account("a"))))
        }
        assertEquals("Duplicate account ids", duplicate.message)
        validateGrokAccountState(GrokAccountState(accounts = listOf(valid)))
    }

    private class InMemoryGrokStorage(
        private var state: GrokAccountState = GrokAccountState(),
    ) : AccountStateStorage<GrokAccountState> {
        var writeCount: Int = 0
            private set
        var replaceCount: Int = 0
            private set
        var loadResult: CredentialLoadResult<GrokAccountState>? = null
        var failWrites: Boolean = false
        var throwCancellationOnWrite: Boolean = false

        override suspend fun load(): CredentialLoadResult<GrokAccountState> =
            loadResult ?: CredentialLoadResult.Loaded(state)

        override suspend fun save(state: GrokAccountState) {
            if (throwCancellationOnWrite) throw CancellationException("injected write cancellation")
            if (failWrites) throw CredentialWriteException("injected write failure")
            this.state = state
            writeCount++
        }

        override suspend fun replaceAfterUnreadable(state: GrokAccountState) {
            if (throwCancellationOnWrite) throw CancellationException("injected write cancellation")
            if (failWrites) throw CredentialWriteException("injected write failure")
            this.state = state
            replaceCount++
            writeCount++
        }
    }
}
