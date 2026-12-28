package me.rerere.rikkahub.data.grok

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.credential.AccountStateStorage
import me.rerere.rikkahub.data.credential.CredentialFailure
import me.rerere.rikkahub.data.credential.CredentialLoadResult
import me.rerere.rikkahub.data.credential.CredentialStatus
import me.rerere.rikkahub.data.credential.CredentialUnreadableException
import me.rerere.rikkahub.data.credential.CredentialWriteException
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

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

    private class InMemoryGrokStorage(
        private var state: GrokAccountState = GrokAccountState(),
    ) : AccountStateStorage<GrokAccountState> {
        var writeCount: Int = 0
            private set
        var replaceCount: Int = 0
            private set
        var loadResult: CredentialLoadResult<GrokAccountState>? = null
        var failWrites: Boolean = false

        override suspend fun load(): CredentialLoadResult<GrokAccountState> =
            loadResult ?: CredentialLoadResult.Loaded(state)

        override suspend fun save(state: GrokAccountState) {
            if (failWrites) throw CredentialWriteException("injected write failure")
            this.state = state
            writeCount++
        }

        override suspend fun replaceAfterUnreadable(state: GrokAccountState) {
            if (failWrites) throw CredentialWriteException("injected write failure")
            this.state = state
            replaceCount++
            writeCount++
        }
    }
}
