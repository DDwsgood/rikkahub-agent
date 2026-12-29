package me.rerere.rikkahub.data.codex

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.credential.AccountStateStorage
import me.rerere.rikkahub.data.credential.AesGcmCredentialCrypto
import me.rerere.rikkahub.data.credential.AndroidKeystoreKeyProvider
import me.rerere.rikkahub.data.credential.CredentialLoadResult
import me.rerere.rikkahub.data.credential.EncryptedCredentialStore
import java.io.File

internal typealias CodexStateStorage = AccountStateStorage<CodexAccountState>

internal class CodexCredentialStore(
    context: Context,
    json: Json,
) : CodexStateStorage {
    private val store = EncryptedCredentialStore(
        baseFile = File(context.noBackupFilesDir, FILE_NAME),
        crypto = AesGcmCredentialCrypto(KEY_ALIAS, AndroidKeystoreKeyProvider(KEY_ALIAS)),
        encode = { json.encodeToString(it).encodeToByteArray() },
        decode = { json.decodeFromString<CodexAccountState>(it.decodeToString()) },
        validate = ::validateCodexAccountState,
        tag = TAG,
    )

    override suspend fun load(): CredentialLoadResult<CodexAccountState> = store.load()

    override suspend fun save(state: CodexAccountState) = store.save(state)
    override suspend fun saveRevocation(state: CodexAccountState) = store.saveRevocation(state)

    override suspend fun replaceAfterUnreadable(state: CodexAccountState) =
        store.replaceAfterUnreadable(state)

    private companion object {
        const val FILE_NAME = "codex_accounts.enc"
        const val KEY_ALIAS = "rikkahub_codex_accounts"
        const val TAG = "CodexCredentialStore"
    }
}

internal fun validateCodexAccountState(state: CodexAccountState) {
    require(state.nextAccountIndex >= 0) { "Invalid next account index" }
    require(state.accounts.all { it.id.isNotBlank() }) { "Blank account id" }
    require(state.accounts.mapTo(mutableSetOf()) { it.id }.size == state.accounts.size) {
        "Duplicate account ids"
    }
}

@Serializable
internal data class CodexAccountState(
    val accounts: List<CodexAccount> = emptyList(),
    val nextAccountIndex: Int = 0,
)
