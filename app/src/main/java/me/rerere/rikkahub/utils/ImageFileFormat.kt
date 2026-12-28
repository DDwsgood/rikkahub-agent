package me.rerere.rikkahub.utils

/** Detected on-disk image type for an existing image payload. */
internal data class ImageFileFormat(val mimeType: String, val extension: String)

internal data class ExportImageMetadata(val fileName: String, val mimeType: String)

private fun ByteArray.startsWith(vararg magic: Int): Boolean {
    if (size < magic.size) return false
    for (i in magic.indices) {
        if ((this[i].toInt() and 0xff) != magic[i]) return false
    }
    return true
}

/** Sniff common raster formats by magic bytes. Never trusts a file extension alone. */
internal fun detectImageFileFormat(bytes: ByteArray): ImageFileFormat? {
    if (bytes.startsWith(0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)) {
        return ImageFileFormat("image/png", "png")
    }
    if (bytes.startsWith(0xff, 0xd8, 0xff)) {
        return ImageFileFormat("image/jpeg", "jpg")
    }
    if (bytes.size >= 12 && bytes.startsWith(0x52, 0x49, 0x46, 0x46) &&
        (bytes[8].toInt() and 0xff) == 0x57 && (bytes[9].toInt() and 0xff) == 0x45 &&
        (bytes[10].toInt() and 0xff) == 0x42 && (bytes[11].toInt() and 0xff) == 0x50
    ) {
        return ImageFileFormat("image/webp", "webp")
    }
    if (bytes.startsWith(0x47, 0x49, 0x46, 0x38)) {
        return ImageFileFormat("image/gif", "gif")
    }
    if (bytes.startsWith(0x42, 0x4d)) {
        return ImageFileFormat("image/bmp", "bmp")
    }
    if (bytes.size >= 12 && bytes.startsWith(0x00, 0x00, 0x00) && (bytes[4].toInt() and 0xff) == 0x66 &&
        (bytes[5].toInt() and 0xff) == 0x74 && (bytes[6].toInt() and 0xff) == 0x79 &&
        (bytes[7].toInt() and 0xff) == 0x70
    ) {
        val brand = String(bytes, 8, 4, Charsets.US_ASCII).lowercase()
        if (brand in setOf("avif", "avis")) return ImageFileFormat("image/avif", "avif")
        if (brand in setOf("heic", "heix", "hevc", "hevx", "mif1", "msf1")) {
            return ImageFileFormat("image/heif", "heif")
        }
    }
    val prefix = String(bytes, 0, minOf(bytes.size, 1024), Charsets.UTF_8)
        .removePrefix("\uFEFF").trimStart().lowercase()
    if (prefix.startsWith("<svg") ||
        ((prefix.startsWith("<?xml") || prefix.startsWith("<!--") || prefix.startsWith("<!doctype svg")) &&
            Regex("""<svg[\s>]""").containsMatchIn(prefix))
    ) {
        return ImageFileFormat("image/svg+xml", "svg")
    }
    return null
}

internal fun readFileHeader(file: java.io.File, limit: Int = 1024): ByteArray =
    runCatching {
        file.inputStream().use { input ->
            val buffer = ByteArray(limit)
            val count = input.read(buffer)
            if (count <= 0) ByteArray(0) else buffer.copyOf(count)
        }
    }.getOrDefault(ByteArray(0))

internal fun replaceOrAppendImageExtension(fileName: String, extension: String): String {
    val dot = fileName.lastIndexOf('.')
    val base = if (dot > 0) fileName.substring(0, dot) else fileName
    return "$base.$extension"
}

private fun extensionOf(fileName: String): String =
    fileName.substringAfterLast('.', "").lowercase()

/**
 * Resolve the final MediaStore display name and MIME type from the actual payload.
 * Existing cached files have no extension, so the previous fixed `.png`/`image/png`
 * output corrupted JPEG/WebP files when copied verbatim.
 */
internal fun resolveExportImageMetadata(
    fileName: String,
    header: ByteArray,
    fallbackFileName: String = fileName,
): ExportImageMetadata {
    val detected = detectImageFileFormat(header)
    if (detected != null) {
        return ExportImageMetadata(
            fileName = replaceOrAppendImageExtension(fileName, detected.extension),
            mimeType = detected.mimeType,
        )
    }
    val fallbackMime = when (extensionOf(fallbackFileName)) {
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "bmp" -> "image/bmp"
        "svg" -> "image/svg+xml"
        "avif" -> "image/avif"
        "heic", "heif" -> "image/heif"
        else -> "image/png"
    }
    return ExportImageMetadata(fileName = fileName, mimeType = fallbackMime)
}
