package me.rerere.rikkahub.data.gemini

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

internal class GeminiCredentialStore(
    context: Context,
    json: Json,
) : AccountStateStorage<GeminiAccountState> {
    private val store = EncryptedCredentialStore(
        baseFile = File(context.noBackupFilesDir, FILE_NAME),
        crypto = AesGcmCredentialCrypto(KEY_ALIAS, AndroidKeystoreKeyProvider(KEY_ALIAS)),
        encode = { json.encodeToString(it).encodeToByteArray() },
        decode = { json.decodeFromString<GeminiAccountState>(it.decodeToString()) },
        validate = ::validateGeminiAccountState,
        tag = TAG,
    )

    override suspend fun load(): CredentialLoadResult<GeminiAccountState> = store.load()

    override suspend fun save(state: GeminiAccountState) = store.save(state)
    override suspend fun saveRevocation(state: GeminiAccountState) = store.saveRevocation(state)

    override suspend fun replaceAfterUnreadable(state: GeminiAccountState) =
        store.replaceAfterUnreadable(state)

    private companion object {
        const val FILE_NAME = "gemini_accounts.enc"
        const val KEY_ALIAS = "rikkahub_gemini_accounts"
        const val TAG = "GeminiCredentialStore"
    }
}

internal fun validateGeminiAccountState(state: GeminiAccountState) {
    require(state.nextAccountIndex >= 0) { "Invalid next account index" }
    require(state.accounts.all { it.id.isNotBlank() }) { "Blank account id" }
    require(state.accounts.mapTo(mutableSetOf()) { it.id }.size == state.accounts.size) {
        "Duplicate account ids"
    }
}

@Serializable
internal data class GeminiAccountState(
    val accounts: List<GeminiAccount> = emptyList(),
    val nextAccountIndex: Int = 0,
)
