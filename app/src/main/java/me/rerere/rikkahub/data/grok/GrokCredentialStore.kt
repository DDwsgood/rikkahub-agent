package me.rerere.rikkahub.data.grok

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

internal class GrokCredentialStore(
    context: Context,
    json: Json,
) : AccountStateStorage<GrokAccountState> {
    private val store = EncryptedCredentialStore(
        baseFile = File(context.noBackupFilesDir, FILE_NAME),
        crypto = AesGcmCredentialCrypto(KEY_ALIAS, AndroidKeystoreKeyProvider(KEY_ALIAS)),
        encode = { json.encodeToString(it).encodeToByteArray() },
        decode = { json.decodeFromString<GrokAccountState>(it.decodeToString()) },
        validate = ::validateGrokAccountState,
        tag = TAG,
    )

    override suspend fun load(): CredentialLoadResult<GrokAccountState> = store.load()

    override suspend fun save(state: GrokAccountState) = store.save(state)
    override suspend fun saveRevocation(state: GrokAccountState) = store.saveRevocation(state)

    override suspend fun replaceAfterUnreadable(state: GrokAccountState) =
        store.replaceAfterUnreadable(state)

    private companion object {
        const val FILE_NAME = "grok_accounts.enc"
        const val KEY_ALIAS = "rikkahub_grok_accounts"
        const val TAG = "GrokCredentialStore"
    }
}

internal fun validateGrokAccountState(state: GrokAccountState) {
    require(state.nextAccountIndex >= 0) { "Invalid next account index" }
    require(state.accounts.all { it.id.isNotBlank() }) { "Blank account id" }
    require(state.accounts.mapTo(mutableSetOf()) { it.id }.size == state.accounts.size) {
        "Duplicate account ids"
    }
}

@Serializable
internal data class GrokAccountState(
    val accounts: List<GrokAccount> = emptyList(),
    val nextAccountIndex: Int = 0,
)
