package me.rerere.rikkahub.data.grok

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
import me.rerere.rikkahub.data.credential.AccountStateStorage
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

class GrokAccountRepository internal constructor(
    private val store: AccountStateStorage<GrokAccountState>,
    private val client: OkHttpClient,
    private val json: Json,
    scope: CoroutineScope? = null,
) {
    private val mutex = Mutex()
    private val loadMutex = Mutex()
    @Volatile
    private var loaded = false
    private var pendingPersistence = false
    private var state = GrokAccountState()
    private val _accounts = MutableStateFlow<List<GrokAccount>>(emptyList())
    val accounts: StateFlow<List<GrokAccount>> = _accounts.asStateFlow()
    private val _credentialStatus = MutableStateFlow<CredentialStatus>(CredentialStatus.Loading)
    internal val credentialStatus: StateFlow<CredentialStatus> = _credentialStatus.asStateFlow()

    init {
        scope?.launch {
            try {
                ensureLoaded()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Exception) {
                CredentialLog.warn(TAG, "Failed to load Grok credentials", t)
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
                    state = GrokAccountState()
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
                            "Recovered Grok credentials from ${result.recoveredFrom}" +
                                (if (result.quarantinedPath != null) ", quarantined=${result.quarantinedPath}" else ""),
                        )
                    }
                }

                is CredentialLoadResult.Unreadable -> {
                    state = GrokAccountState()
                    _accounts.value = emptyList()
                    _credentialStatus.value = CredentialStatus.Unreadable(result.failure)
                    CredentialLog.warn(
                        TAG,
                        "Grok credentials are unreadable: failure=${result.failure}" +
                            (if (result.quarantinedPath != null) ", quarantined=${result.quarantinedPath}" else ""),
                        result.cause,
                    )
                }
            }
            loaded = result !is CredentialLoadResult.Unreadable ||
                (result.failure != CredentialFailure.IO && result.failure != CredentialFailure.KEY_UNAVAILABLE)
        }
    }

    private fun normalizeLoadedState(stored: GrokAccountState): GrokAccountState = stored.copy(
        accounts = stored.accounts.map { account ->
            if (
                account.tokenStatus != GrokTokenStatus.INVALID &&
                account.expiresAt <= System.currentTimeMillis()
            ) {
                account.copy(tokenStatus = GrokTokenStatus.EXPIRED)
            } else {
                account
            }
        }
    )

    private fun ensureReadable() {
        val status = _credentialStatus.value
        if (status is CredentialStatus.Unreadable) {
            throw CredentialUnreadableException(status.failure, "Grok")
        }
    }

    suspend fun saveLogin(tokenJson: String): GrokAccount = mutex.withLock {
        ensureLoaded()
        if (!loaded) ensureReadable()
        val token = json.parseToJsonElement(tokenJson).jsonObject
        val accessToken = token["access_token"]?.jsonPrimitive?.contentOrNull
            ?: error("Missing access token")
        val identity = parseGrokIdentity(
            token = token["id_token"]?.jsonPrimitive?.contentOrNull ?: accessToken,
            json = json,
        )
        val now = System.currentTimeMillis()
        val existing = state.accounts.firstOrNull {
            (it.userId.isNotBlank() && it.userId == identity.userId) ||
                (it.email.isNotBlank() && it.email == identity.email)
        }
        val account = GrokAccount(
            id = existing?.id ?: identity.userId.ifBlank { identity.email }.ifBlank { accessToken.take(16) },
            userId = identity.userId,
            name = identity.name,
            email = identity.email,
            accessToken = accessToken,
            refreshToken = token["refresh_token"]?.jsonPrimitive?.contentOrNull
                ?: existing?.refreshToken
                ?: error("Missing refresh token"),
            expiresAt = now + (
                token["expires_in"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 3600L
                ) * 1000,
            enabled = existing?.enabled ?: true,
            tokenStatus = GrokTokenStatus.AVAILABLE,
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

    suspend fun acquireAccount(): GrokAccount = mutex.withLock {
        ensureLoaded()
        ensureReadable()
        retryPendingPersistenceLocked()
        if (state.accounts.isEmpty()) error("No Grok account is signed in")
        repeat(state.accounts.size) {
            val index = selectGrokAccountIndex(
                accounts = state.accounts,
                startIndex = state.nextAccountIndex,
            ) ?: error("No available Grok account")
            val candidate = state.accounts[index]
            if (!candidate.isAvailable()) return@repeat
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
            return fresh
        }
        error("No available Grok account")
    }

    suspend fun setEnabled(accountId: String, enabled: Boolean) = mutex.withLock {
        ensureLoaded()
        ensureReadable()
        replaceAccount(accountId) { it.copy(enabled = enabled) }
    }

    suspend fun markInvalid(accountId: String) = mutex.withLock {
        ensureLoaded()
        ensureReadable()
        replaceAccount(accountId) { it.copy(tokenStatus = GrokTokenStatus.INVALID) }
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
    }

    suspend fun refreshAccount(accountId: String): GrokAccount = mutex.withLock {
        ensureLoaded()
        ensureReadable()
        val account = state.accounts.firstOrNull { it.id == accountId }
            ?: error("Grok account not found")
        val fresh = ensureFreshLocked(account, force = true)
        runCatching { fetchUsageLocked(fresh) }.getOrDefault(fresh)
    }

    suspend fun refreshAll() {
        ensureLoaded()
        accounts.value.forEach { account ->
            runCatching { refreshAccount(account.id) }
        }
    }

    private suspend fun ensureFreshLocked(
        account: GrokAccount,
        force: Boolean = false,
    ): GrokAccount {
        if (!force && account.expiresAt > System.currentTimeMillis() + REFRESH_MARGIN_MS) {
            return account
        }
        val receivedResponse = AtomicReference<GrokRefreshResponse?>(null)
        val response = try {
            withContext(Dispatchers.IO) {
                val body = FormBody.Builder()
                    .add("grant_type", "refresh_token")
                    .add("client_id", GrokOAuthManager.CLIENT_ID)
                    .add("refresh_token", account.refreshToken)
                    .build()
                val response = client.newCall(
                    Request.Builder()
                        .url(GrokOAuthManager.TOKEN_URL)
                        .post(body)
                        .build()
                ).await()
                GrokRefreshResponse(response.code, response.body.string()).also {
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
                        "Failed to apply received Grok refresh response after cancellation",
                        applyError,
                    )
                }
            }
            throw e
        }
        return applyRefreshResponse(account, response)
    }

    private suspend fun applyRefreshResponse(
        account: GrokAccount,
        response: GrokRefreshResponse,
    ): GrokAccount {
        if (response.code !in 200..299) {
            if (isGrokRefreshAuthenticationFailure(response.code, response.body, json)) {
                replaceAccount(account.id) { it.copy(tokenStatus = GrokTokenStatus.INVALID) }
            }
            error("Token refresh failed: ${response.code}")
        }
        val token = json.parseToJsonElement(response.body).jsonObject
        val updated = account.copy(
            accessToken = token["access_token"]?.jsonPrimitive?.contentOrNull
                ?: error("Missing refreshed access token"),
            // xAI rotates the refresh_token on every refresh.
            refreshToken = token["refresh_token"]?.jsonPrimitive?.contentOrNull
                ?: account.refreshToken,
            expiresAt = System.currentTimeMillis() + (
                token["expires_in"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 3600L
                ) * 1000,
            tokenStatus = GrokTokenStatus.AVAILABLE,
        )
        replaceAccount(account.id, allowDegradedCommitOnWriteFailure = true) { updated }
        return updated
    }

    private suspend fun fetchUsageLocked(account: GrokAccount): GrokAccount {
        val credits = withContext(Dispatchers.IO) {
            client.newCall(
                Request.Builder().url(CREDITS_URL).grokBillingHeaders(account).get().build()
            ).await()
        }
        if (!credits.isSuccessful) {
            if (credits.code == 401) {
                replaceAccount(account.id) { it.copy(tokenStatus = GrokTokenStatus.INVALID) }
            }
            error("Failed to fetch Grok usage: ${credits.code}")
        }
        val snapshot = parseGrokCreditsUsage(
            json.parseToJsonElement(credits.body.string()).jsonObject
        )
        // Plan name is best-effort — never fail a usage refresh just because /settings is down.
        val planName = runCatching {
            val settings = withContext(Dispatchers.IO) {
                client.newCall(
                    Request.Builder().url(SETTINGS_URL).grokBillingHeaders(account).get().build()
                ).await()
            }
            if (settings.isSuccessful) {
                parseGrokPlanName(json.parseToJsonElement(settings.body.string()).jsonObject)
            } else {
                null
            }
        }.getOrNull()
        val updated = account.copy(
            tokenStatus = GrokTokenStatus.AVAILABLE,
            usage = snapshot.copy(planName = planName ?: account.usage?.planName),
        )
        replaceAccount(account.id, critical = false) { updated }
        return updated
    }

    private fun Request.Builder.grokBillingHeaders(account: GrokAccount): Request.Builder {
        return addHeader("Authorization", "Bearer ${account.accessToken}")
            .addHeader("X-XAI-Token-Auth", "xai-grok-cli")
            .addHeader("Accept", "application/json")
    }

    private suspend fun retryPendingPersistenceLocked() {
        if (!pendingPersistence) return
        try {
            store.save(state)
            pendingPersistence = false
            if (_credentialStatus.value !is CredentialStatus.Unreadable) {
                _credentialStatus.value = CredentialStatus.Ready
            }
            CredentialLog.warn(TAG, "Persisted previously unsaved Grok credential state")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CredentialLog.warn(TAG, "Retry of pending Grok credential persistence failed", e)
        }
    }

    private fun commitState(newState: GrokAccountState) {
        state = newState
        _accounts.value = newState.accounts
    }

    private suspend fun replaceAccount(
        accountId: String,
        critical: Boolean = true,
        allowDegradedCommitOnWriteFailure: Boolean = false,
        transform: (GrokAccount) -> GrokAccount,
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
        newState: GrokAccountState,
        critical: Boolean = true,
        replaceUnreadable: Boolean = false,
        allowDegradedCommitOnWriteFailure: Boolean = false,
    ) {
        val status = _credentialStatus.value
        if (status is CredentialStatus.Unreadable && !replaceUnreadable) {
            throw CredentialUnreadableException(status.failure, "Grok")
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
                    "Refreshed Grok credentials kept in memory after cancelled persistence; retry pending",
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
                    "Refreshed Grok credentials kept in memory after persistence failure; retry pending",
                    e,
                )
                return
            }
            if (critical) {
                throw CredentialWriteException("Failed to persist Grok credentials", e)
            }
            CredentialLog.warn(TAG, "Failed to persist non-critical Grok credential state", e)
            return
        }
        commitState(newState)
        pendingPersistence = false
        _credentialStatus.value = CredentialStatus.Ready
    }

    companion object {
        private const val TAG = "GrokAccountRepository"
        private const val REFRESH_MARGIN_MS = 30_000L
        // Grok subscription usage lives on the CLI billing proxy (same surface the Grok CLI uses),
        // not on api.x.ai. The credits format returns the shared weekly pool.
        private const val CREDITS_URL = "https://cli-chat-proxy.grok.com/v1/billing?format=credits"
        private const val SETTINGS_URL = "https://cli-chat-proxy.grok.com/v1/settings"
    }
}

private data class GrokRefreshResponse(val code: Int, val body: String)

internal fun isGrokRefreshAuthenticationFailure(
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

internal fun selectGrokAccountIndex(
    accounts: List<GrokAccount>,
    startIndex: Int,
): Int? {
    if (accounts.isEmpty()) return null
    repeat(accounts.size) { offset ->
        val index = (startIndex + offset).mod(accounts.size)
        if (accounts[index].isAvailable()) return index
    }
    return null
}
