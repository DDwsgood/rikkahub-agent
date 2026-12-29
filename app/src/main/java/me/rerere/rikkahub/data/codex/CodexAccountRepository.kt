package me.rerere.rikkahub.data.codex

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.common.http.await
import me.rerere.rikkahub.data.credential.CredentialFailure
import me.rerere.rikkahub.data.credential.CredentialLoadResult
import me.rerere.rikkahub.data.credential.CredentialLog
import me.rerere.rikkahub.data.credential.CredentialStatus
import me.rerere.rikkahub.data.credential.CredentialUnreadableException
import me.rerere.rikkahub.data.credential.CredentialWriteException
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.atomic.AtomicReference

class CodexAccountRepository internal constructor(
    private val store: CodexStateStorage,
    private val client: OkHttpClient,
    private val json: Json,
    scope: CoroutineScope? = null,
) {
    private val mutex = Mutex()
    private val loadMutex = Mutex()
    @Volatile
    private var loaded = false
    private var pendingPersistence = false
    private var state = CodexAccountState()
    private val _accounts = MutableStateFlow<List<CodexAccount>>(emptyList())
    val accounts: StateFlow<List<CodexAccount>> = _accounts.asStateFlow()
    private val _credentialStatus = MutableStateFlow<CredentialStatus>(CredentialStatus.Loading)
    internal val credentialStatus: StateFlow<CredentialStatus> = _credentialStatus.asStateFlow()
    private val sessionAccountAffinity = object : LinkedHashMap<String, String>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > MAX_SESSION_AFFINITY_ENTRIES
    }

    init {
        scope?.launch {
            try {
                ensureLoaded()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Exception) {
                CredentialLog.warn(TAG, "Failed to load Codex credentials", t)
                _credentialStatus.value = CredentialStatus.Unreadable(CredentialFailure.IO)
                loaded = false
            }
        }
    }

    internal suspend fun ensureLoaded() {
        if (loaded) return
        loadMutex.withLock {
            if (loaded) return
            val result = try {
                store.load()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Exception) {
                CredentialLoadResult.Unreadable(CredentialFailure.IO, t)
            }
            when (result) {
                CredentialLoadResult.Absent -> {
                    state = CodexAccountState()
                    _accounts.value = emptyList()
                    _credentialStatus.value = CredentialStatus.Ready
                }

                is CredentialLoadResult.Loaded -> {
                    val normalized = normalizeLoadedState(result.state)
                    state = normalized
                    _accounts.value = normalized.accounts
                    _credentialStatus.value = CredentialStatus.Ready
                    if (result.recoveredFrom != null) {
                        CredentialLog.warn(
                            TAG,
                            "Recovered Codex credentials from ${result.recoveredFrom}" +
                                (if (result.quarantinedPath != null) ", quarantined=${result.quarantinedPath}" else ""),
                        )
                    }
                }

                is CredentialLoadResult.Unreadable -> {
                    state = CodexAccountState()
                    _accounts.value = emptyList()
                    _credentialStatus.value = CredentialStatus.Unreadable(result.failure)
                    CredentialLog.warn(
                        TAG,
                        "Codex credentials are unreadable: failure=${result.failure}" +
                            (if (result.quarantinedPath != null) ", quarantined=${result.quarantinedPath}" else ""),
                        result.cause,
                    )
                }
            }
            loaded = result !is CredentialLoadResult.Unreadable ||
                (result.failure != CredentialFailure.IO && result.failure != CredentialFailure.KEY_UNAVAILABLE)
        }
    }

    private fun normalizeLoadedState(stored: CodexAccountState): CodexAccountState = stored.copy(
        accounts = stored.accounts.map { account ->
            if (
                account.tokenStatus != CodexTokenStatus.INVALID &&
                account.expiresAt <= System.currentTimeMillis()
            ) {
                account.copy(tokenStatus = CodexTokenStatus.EXPIRED)
            } else {
                account
            }
        }
    )

    private fun ensureReadable() {
        val status = _credentialStatus.value
        if (status is CredentialStatus.Unreadable) {
            throw CredentialUnreadableException(status.failure, "Codex")
        }
    }

    suspend fun saveLogin(tokenJson: String): CodexAccount = mutex.withLock {
        ensureLoaded()
        if (!loaded) ensureReadable()
        val token = json.parseToJsonElement(tokenJson).jsonObject
        val identity = parseCodexIdentity(
            idToken = token["id_token"]?.jsonPrimitive?.contentOrNull
                ?: error("Missing ID token"),
            json = json,
        )
        val now = System.currentTimeMillis()
        val existing = state.accounts.firstOrNull {
            it.chatgptAccountId == identity.accountId &&
                if (it.userId.isNotBlank() && identity.userId.isNotBlank()) {
                    it.userId == identity.userId
                } else {
                    it.email == identity.email
                }
        }
        val account = CodexAccount(
            id = existing?.id ?: "${identity.userId.ifBlank { identity.email }}:${identity.accountId}",
            userId = identity.userId,
            name = identity.name,
            email = identity.email,
            chatgptAccountId = identity.accountId,
            accessToken = token["access_token"]?.jsonPrimitive?.contentOrNull
                ?: error("Missing access token"),
            refreshToken = token["refresh_token"]?.jsonPrimitive?.contentOrNull
                ?: existing?.refreshToken
                ?: error("Missing refresh token"),
            expiresAt = now + (
                token["expires_in"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 3600L
                ) * 1000,
            enabled = existing?.enabled ?: true,
            tokenStatus = CodexTokenStatus.AVAILABLE,
            usage = existing?.usage,
        )
        val replaceUnreadable = _credentialStatus.value is CredentialStatus.Unreadable
        updateState(
            state.copy(
                accounts = state.accounts.filterNot { it.id == account.id } + account
            ),
            replaceUnreadable = replaceUnreadable,
        )
        account
    }

    suspend fun acquireAccount(sessionId: String? = null): CodexAccount = mutex.withLock {
        ensureLoaded()
        ensureReadable()
        retryPendingPersistenceLocked()
        if (state.accounts.isEmpty()) error("No Codex account is signed in")
        val stickyKey = sessionId?.trim()?.takeIf { it.isNotEmpty() }
        val attemptedIds = mutableSetOf<String>()

        // Keep a conversation pinned to the same Codex account while it stays available so
        // consecutive turns and tool steps hit the same account's KV-cache shard. Distinct
        // conversations still load-balance via `nextAccountIndex`.
        val preferredAccountId = stickyKey?.let { sessionAccountAffinity[it] }
        if (preferredAccountId != null) {
            val preferred = state.accounts.firstOrNull { it.id == preferredAccountId }
            if (preferred != null && preferred.isAvailable()) {
                attemptedIds += preferred.id
                val fresh = try {
                    ensureFreshLocked(preferred)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: CredentialWriteException) {
                    throw e
                } catch (e: CredentialUnreadableException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
                if (fresh != null) return fresh
            }
            sessionAccountAffinity.remove(stickyKey)
        }

        repeat(state.accounts.size) {
            val index = selectCodexAccountIndex(
                accounts = state.accounts,
                startIndex = state.nextAccountIndex,
                excludedAccountIds = attemptedIds,
            ) ?: error("No available Codex account")
            val candidate = state.accounts[index]
            if (!candidate.isAvailable()) return@repeat
            attemptedIds += candidate.id
            updateState(
                state.copy(nextAccountIndex = (index + 1) % state.accounts.size),
                critical = false,
            )
            val fresh = try {
                ensureFreshLocked(candidate)
            } catch (e: CancellationException) {
                throw e
            } catch (e: CredentialWriteException) {
                throw e
            } catch (e: CredentialUnreadableException) {
                throw e
            } catch (_: Throwable) {
                null
            } ?: return@repeat
            if (stickyKey != null) {
                sessionAccountAffinity[stickyKey] = fresh.id
            }
            return fresh
        }
        error("No available Codex account")
    }

    suspend fun updateUsage(accountId: String, usage: CodexUsageSnapshot) = mutex.withLock {
        ensureLoaded()
        ensureReadable()
        replaceAccount(accountId, critical = false) { it.copy(usage = usage) }
    }

    suspend fun setEnabled(accountId: String, enabled: Boolean) = mutex.withLock {
        ensureLoaded()
        ensureReadable()
        replaceAccount(accountId) { it.copy(enabled = enabled) }
        if (!enabled) {
            sessionAccountAffinity.values.removeAll { it == accountId }
        }
    }

    suspend fun markInvalid(accountId: String) = mutex.withLock {
        ensureLoaded()
        ensureReadable()
        markInvalidLocked(accountId)
    }

    suspend fun delete(accountId: String) = mutex.withLock {
        ensureLoaded()
        ensureReadable()
        updateState(
            state.copy(
                accounts = state.accounts.filterNot { it.id == accountId },
                nextAccountIndex = 0,
            )
        )
        sessionAccountAffinity.values.removeAll { it == accountId }
    }

    suspend fun refreshAccount(accountId: String): CodexAccount = mutex.withLock {
        ensureLoaded()
        ensureReadable()
        val account = state.accounts.firstOrNull { it.id == accountId }
            ?: error("Codex account not found")
        val fresh = ensureFreshLocked(account)
        fetchUsageLocked(fresh)
    }

    suspend fun refreshAll() {
        ensureLoaded()
        accounts.value.forEach { account ->
            runCatching { refreshAccount(account.id) }
        }
    }

    private suspend fun ensureFreshLocked(
        account: CodexAccount,
        force: Boolean = false,
    ): CodexAccount {
        if (!force && account.expiresAt > System.currentTimeMillis() + REFRESH_MARGIN_MS) {
            return account
        }
        val receivedResponse = AtomicReference<CodexRefreshResponse?>(null)
        val response = try {
            withContext(Dispatchers.IO) {
                val body = FormBody.Builder()
                    .add("grant_type", "refresh_token")
                    .add("client_id", CodexOAuthManager.CLIENT_ID)
                    .add("refresh_token", account.refreshToken)
                    .add("scope", CodexOAuthManager.REFRESH_SCOPES)
                    .build()
                val response = client.newCall(
                    Request.Builder()
                        .url(CodexOAuthManager.TOKEN_URL)
                        .post(body)
                        .build()
                ).await()
                CodexRefreshResponse(response.code, response.body.string()).also {
                    receivedResponse.set(it)
                }
            }
        } catch (e: CancellationException) {
            // A refresh response that was already received may contain a rotated refresh token
            // the server has consumed. Applying it in a non-cancellable section keeps the new
            // token in memory (or persisted) before cancellation is propagated.
            receivedResponse.get()?.let { received ->
                try {
                    withContext(NonCancellable) {
                        applyRefreshResponse(account, received)
                    }
                } catch (applyError: Exception) {
                    CredentialLog.warn(
                        TAG,
                        "Failed to apply received Codex refresh response after cancellation",
                        applyError,
                    )
                }
            }
            throw e
        }
        return applyRefreshResponse(account, response)
    }

    private suspend fun applyRefreshResponse(
        account: CodexAccount,
        response: CodexRefreshResponse,
    ): CodexAccount {
        if (response.code !in 200..299) {
            if (isCodexRefreshAuthenticationFailure(response.code, response.body, json)) {
                markInvalidLocked(account.id)
            }
            error("Token refresh failed: ${response.code}")
        }
        val token = json.parseToJsonElement(response.body).jsonObject
        val updated = account.copy(
            accessToken = token["access_token"]?.jsonPrimitive?.contentOrNull
                ?: error("Missing refreshed access token"),
            refreshToken = token["refresh_token"]?.jsonPrimitive?.contentOrNull
                ?: account.refreshToken,
            expiresAt = System.currentTimeMillis() + (
                token["expires_in"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 3600L
                ) * 1000,
            tokenStatus = CodexTokenStatus.AVAILABLE,
        )
        replaceAccount(account.id, allowDegradedCommitOnWriteFailure = true) { updated }
        return updated
    }

    private suspend fun fetchUsageLocked(account: CodexAccount): CodexAccount {
        val response = withContext(Dispatchers.IO) {
            client.newCall(
                Request.Builder()
                    .url("$CODEX_BASE_URL/wham/usage")
                    .codexHeaders(account)
                    .get()
                    .build()
            ).await()
        }
        if (!response.isSuccessful) {
            if (response.code == 401) {
                markInvalidLocked(account.id)
            }
            error("Failed to fetch Codex usage: ${response.code}")
        }
        val usage = parseCodexUsage(json.parseToJsonElement(response.body.string()).jsonObject)
        val updated = account.copy(
            tokenStatus = CodexTokenStatus.AVAILABLE,
            usage = usage,
        )
        replaceAccount(account.id, critical = false) { updated }
        return updated
    }

    private fun Request.Builder.codexHeaders(account: CodexAccount): Request.Builder {
        return addHeader("Authorization", "Bearer ${account.accessToken}")
            .addHeader("ChatGPT-Account-Id", account.chatgptAccountId)
            .addHeader("originator", "codex_cli_rs")
            .addHeader("Accept", "application/json")
    }

    private suspend fun markInvalidLocked(accountId: String) {
        replaceAccount(accountId) { it.copy(tokenStatus = CodexTokenStatus.INVALID) }
        sessionAccountAffinity.values.removeAll { it == accountId }
    }

    private suspend fun retryPendingPersistenceLocked() {
        if (!pendingPersistence) return
        try {
            store.save(state)
            pendingPersistence = false
            if (_credentialStatus.value !is CredentialStatus.Unreadable) {
                _credentialStatus.value = CredentialStatus.Ready
            }
            CredentialLog.warn(TAG, "Persisted previously unsaved Codex credential state")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CredentialLog.warn(TAG, "Retry of pending Codex credential persistence failed", e)
        }
    }

    private fun commitState(newState: CodexAccountState) {
        state = newState
        _accounts.value = newState.accounts
    }

    private suspend fun replaceAccount(
        accountId: String,
        critical: Boolean = true,
        allowDegradedCommitOnWriteFailure: Boolean = false,
        transform: (CodexAccount) -> CodexAccount,
    ) {
        updateState(
            state.copy(
                accounts = state.accounts.map {
                    if (it.id == accountId) transform(it) else it
                }
            ),
            critical = critical,
            allowDegradedCommitOnWriteFailure = allowDegradedCommitOnWriteFailure,
        )
    }

    private suspend fun updateState(
        newState: CodexAccountState,
        critical: Boolean = true,
        replaceUnreadable: Boolean = false,
        allowDegradedCommitOnWriteFailure: Boolean = false,
    ) {
        val status = _credentialStatus.value
        if (status is CredentialStatus.Unreadable && !replaceUnreadable) {
            throw CredentialUnreadableException(status.failure, "Codex")
        }
        if (newState == state && !replaceUnreadable) {
            retryPendingPersistenceLocked()
            return
        }
        try {
            if (replaceUnreadable) {
                store.replaceAfterUnreadable(newState)
            } else if (state.accounts.any { old ->
                    newState.accounts.none { it.id == old.id && (!old.enabled || it.enabled) }
                }) {
                store.saveRevocation(newState)
            } else {
                store.save(newState)
            }
        } catch (e: CancellationException) {
            if (allowDegradedCommitOnWriteFailure) {
                // Cancellation before the write commits must not discard a rotated refresh token
                // that has already been consumed server-side. Keep the new token in memory and
                // retry persisting it on later calls, then propagate cancellation.
                commitState(newState)
                pendingPersistence = true
                _credentialStatus.value = CredentialStatus.Degraded
                CredentialLog.warn(
                    TAG,
                    "Refreshed Codex credentials kept in memory after cancelled persistence; retry pending",
                    e,
                )
            }
            throw e
        } catch (e: Exception) {
            if (allowDegradedCommitOnWriteFailure) {
                // A rotated refresh token has already been consumed server-side. Keep the new
                // token in memory, mark persistence as degraded and retry saving on later calls.
                commitState(newState)
                pendingPersistence = true
                _credentialStatus.value = CredentialStatus.Degraded
                CredentialLog.warn(
                    TAG,
                    "Refreshed Codex credentials kept in memory after persistence failure; retry pending",
                    e,
                )
                return
            }
            if (critical) {
                throw CredentialWriteException("Failed to persist Codex credentials", e)
            }
            CredentialLog.warn(TAG, "Failed to persist non-critical Codex credential state", e)
            return
        }
        commitState(newState)
        pendingPersistence = false
        _credentialStatus.value = CredentialStatus.Ready
    }

    companion object {
        const val CODEX_BASE_URL = "https://chatgpt.com/backend-api"
        private const val REFRESH_MARGIN_MS = 30_000L
        private const val MAX_SESSION_AFFINITY_ENTRIES = 128
        private const val TAG = "CodexAccountRepository"
    }
}

private data class CodexRefreshResponse(val code: Int, val body: String)

internal fun isCodexRefreshAuthenticationFailure(
    statusCode: Int,
    responseBody: String,
    json: Json,
): Boolean {
    if (statusCode == 401) return true
    if (statusCode != 400) return false
    val errorCode = runCatching {
        json.parseToJsonElement(responseBody).jsonObject["error"]?.jsonPrimitive?.contentOrNull
    }.getOrNull()
    return errorCode == "invalid_grant" || errorCode == "invalid_token"
}

internal fun selectCodexAccountIndex(
    accounts: List<CodexAccount>,
    startIndex: Int,
    nowMillis: Long = System.currentTimeMillis(),
    excludedAccountIds: Set<String> = emptySet(),
): Int? {
    if (accounts.isEmpty()) return null
    repeat(accounts.size) { offset ->
        val index = (startIndex + offset).mod(accounts.size)
        val candidate = accounts[index]
        if (candidate.id !in excludedAccountIds && candidate.isAvailable(nowMillis)) return index
    }
    return null
}
