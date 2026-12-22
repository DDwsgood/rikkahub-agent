package me.rerere.rikkahub.ui.pages.extensions.workspace

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal enum class RootfsInstallInputError {
    None,
    InvalidUrl,
    Sha256Required,
    Sha256Invalid,
}

internal fun isHttpsArchiveUrl(raw: String): Boolean {
    val trimmed = raw.trim()
    if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() || it.isISOControl() }) return false
    val parsed = trimmed.toHttpUrlOrNull() ?: return false
    return parsed.scheme == "https" && parsed.host.isNotBlank()
}

internal fun isValidSha256Hex(raw: String): Boolean {
    val trimmed = raw.trim()
    return trimmed.length == 64 && trimmed.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
}

/**
 * Validates custom rootfs install input. Only HTTPS archives are accepted; a SHA-256 digest is
 * required for custom URLs and optional only when the repository has a built-in digest for the
 * URL (the bundled default Ubuntu/Alpine archives).
 */
internal fun validateRootfsInstallInput(
    url: String,
    sha256: String,
    builtinSha256: String?,
): RootfsInstallInputError {
    if (!isHttpsArchiveUrl(url)) return RootfsInstallInputError.InvalidUrl
    val digest = sha256.trim()
    return when {
        digest.isEmpty() -> if (builtinSha256 != null) RootfsInstallInputError.None else RootfsInstallInputError.Sha256Required
        !isValidSha256Hex(digest) -> RootfsInstallInputError.Sha256Invalid
        else -> RootfsInstallInputError.None
    }
}
