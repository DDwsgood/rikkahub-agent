package me.rerere.rikkahub.data.credential

/**
 * Credential logging must never emit tokens, plaintext JSON or ciphertext bytes. Only the failure
 * category, file state and exception class name are recorded. `android.util.Log` is stubbed on the
 * JVM unit-test classpath, so the call is wrapped to keep storage logic testable without Robolectric.
 */
internal object CredentialLog {
    fun warn(tag: String, message: String, throwable: Throwable? = null) {
        val line = if (throwable == null) {
            message
        } else {
            "$message (${throwable.javaClass.simpleName})"
        }
        runCatching { android.util.Log.w(tag, line) }
    }
}
