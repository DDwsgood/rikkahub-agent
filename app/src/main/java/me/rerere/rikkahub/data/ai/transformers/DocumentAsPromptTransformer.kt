package me.rerere.rikkahub.data.ai.transformers

import androidx.core.net.toFile
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.document.DocxParser
import me.rerere.document.EpubParser
import me.rerere.document.PdfParser
import me.rerere.document.PptxParser
import me.rerere.rikkahub.data.bot.CapabilityPack
import java.io.File

object DocumentAsPromptTransformer : InputMessageTransformer {
    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        return withContext(Dispatchers.IO) {
            transformMessages(ctx, messages, ::resolveFileFromUrl)
        }
    }

    /**
     * Testable core of [transform]: URL -> local file resolution is injected so JVM tests can
     * exercise the real prompt construction, gating, size limits and cache without
     * `android.net.Uri`.
     */
    internal fun transformMessages(
        ctx: TransformerContext,
        messages: List<UIMessage>,
        resolveFile: (String) -> File?,
    ): List<UIMessage> = transformWithWorkspaceGate(
        messages = messages,
        workspaceEnabled = CapabilityPack.WORKSPACE in ctx.settings.enabledCapabilityPacks,
        resolveFile = resolveFile,
    )

    internal fun transformWithWorkspaceGate(
        messages: List<UIMessage>,
        workspaceEnabled: Boolean,
        resolveFile: (String) -> File?,
    ): List<UIMessage> {
        return messages.map { message ->
            message.copy(
                parts = message.parts.toMutableList().apply {
                    // Build prompts in the original part order, then prepend once so
                    // multiple attachments are not reversed by repeated add(0, ...).
                    val attachmentPrompts = message.parts.mapNotNull { part ->
                        when (part) {
                            is UIMessagePart.Document -> {
                                val content = readDocumentContent(part, resolveFile)
                                val path = resolveWorkspacePath(part.url, workspaceEnabled, resolveFile)
                                buildDocumentPrompt(part.fileName, content, path)
                            }

                            is UIMessagePart.Image -> {
                                val path = resolveWorkspacePath(part.url, workspaceEnabled, resolveFile)
                                    ?: return@mapNotNull null
                                buildImagePrompt(path)
                            }

                            else -> null
                        }
                    }
                    if (attachmentPrompts.isNotEmpty()) {
                        addAll(0, attachmentPrompts.map { UIMessagePart.Text(it) })
                    }
                }
            )
        }
    }

    internal fun buildDocumentPrompt(fileName: String, content: String, workspacePath: String?): String {
        val pathAttr = workspacePath?.let { " path=\"${xmlEscapeAttr(it)}\"" } ?: ""
        return buildString {
            append("<UploadFile name=\"${xmlEscapeAttr(fileName)}\"$pathAttr>\n")
            append("<![CDATA[\n")
            // A literal "]]>" inside the document would close the CDATA section early and
            // allow XML/tag injection, so split it across adjacent CDATA sections.
            append(content.replace("]]>", "]]]]><![CDATA[>"))
            append("\n]]>\n")
            append("</UploadFile>")
        }
    }

    internal fun buildImagePrompt(workspacePath: String): String =
        "<UploadFile name=\"${xmlEscapeAttr(File(workspacePath).name)}\" path=\"${xmlEscapeAttr(workspacePath)}\" />"

    private fun resolveFileFromUrl(url: String): File? =
        runCatching { url.toUri().toFile() }.getOrNull()

    private fun parsePdfAsText(file: File): String {
        return PdfParser.parserPdf(file)
    }

    private fun parseDocxAsText(file: File): String {
        return DocxParser.parse(file)
    }

    private fun parsePptxAsText(file: File): String {
        return PptxParser.parse(file)
    }

    private fun parseEpubAsText(file: File): String {
        return EpubParser.parse(file)
    }

    // 上传文件保存在 filesDir/upload 下, 该目录通过 proot 挂载到 workspace 的 /upload
    // 返回文件在 workspace 内的绝对路径, 便于 AI 用 workspace 工具直接读取原始文件
    private fun resolveWorkspacePath(
        url: String,
        workspaceEnabled: Boolean,
        resolveFile: (String) -> File?,
    ): String? {
        if (!workspaceEnabled) return null
        val file = resolveFile(url) ?: return null
        return resolveWorkspacePathForFile(file)
    }

    private fun xmlEscapeAttr(value: String): String = buildString(value.length) {
        for (ch in value) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(ch)
            }
        }
    }

    // 纯函数, 不依赖 android.net.Uri, 以便单元测试覆盖 upload 目录网关判断
    internal fun resolveWorkspacePathForFile(file: File): String? {
        if (file.parentFile?.name != "upload") return null
        return "/upload/${file.name}"
    }

    private data class DocumentCacheKey(
        val path: String,
        val lastModified: Long,
        val length: Long,
        val mime: String,
    )

    internal const val MAX_CACHE_ENTRIES = 32
    internal const val MAX_CACHE_TOTAL_CHARS = 16L * 1024 * 1024
    internal const val MAX_DOCUMENT_BYTES = 8L * 1024 * 1024
    internal const val MAX_TEXT_READ_BYTES = MAX_DOCUMENT_BYTES

    private val cacheLock = Any()
    private val documentCache = LinkedHashMap<DocumentCacheKey, String>(16, 0.75f, true)
    private var cachedChars = 0L

    internal fun clearDocumentCacheForTest() {
        synchronized(cacheLock) {
            documentCache.clear()
            cachedChars = 0L
        }
    }

    internal fun cacheSizeForTest(): Int = synchronized(cacheLock) { documentCache.size }

    internal fun cachedCharsForTest(): Long = synchronized(cacheLock) { cachedChars }

    internal fun cachedPathsForTest(): List<String> = synchronized(cacheLock) {
        documentCache.keys.map { it.path }
    }

    private fun readDocumentContent(
        document: UIMessagePart.Document,
        resolveFile: (String) -> File?,
    ): String {
        val file = resolveFile(document.url)
            ?: return "[ERROR, invalid file uri: ${document.fileName}]"
        if (!file.exists() || !file.isFile) {
            return "[ERROR, file not found: ${document.fileName}]"
        }
        val length = file.length()
        if (length <= 0L) {
            return "[ERROR, file is empty: ${document.fileName}]"
        }
        if (length > MAX_DOCUMENT_BYTES) {
            return "[ERROR, file too large: ${document.fileName}]"
        }
        val key = DocumentCacheKey(
            path = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath),
            lastModified = file.lastModified(),
            length = length,
            mime = document.mime,
        )
        synchronized(cacheLock) {
            documentCache[key]?.let { return it }
        }
        val content = runCatching {
            when (document.mime) {
                "application/pdf" -> parsePdfAsText(file)
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> parseDocxAsText(file)
                "application/vnd.openxmlformats-officedocument.presentationml.presentation" -> parsePptxAsText(file)
                "application/epub+zip" -> parseEpubAsText(file)
                else -> readTextFileBounded(file)
            }
        }.getOrElse {
            return "[ERROR, failed to read file: ${document.fileName}]"
        }
        synchronized(cacheLock) {
            // Evict entries for the same path when the file changed, then cache this result
            // only if it fits the total character budget. Errors are never cached.
            val staleSamePath = documentCache.keys.filter { it.path == key.path && it != key }
            for (staleKey in staleSamePath) {
                documentCache.remove(staleKey)?.let { removed ->
                    cachedChars -= removed.length.toLong()
                }
            }
            val existing = documentCache.remove(key)
            if (existing != null) cachedChars -= existing.length.toLong()
            if (content.length <= MAX_CACHE_TOTAL_CHARS) {
                while (documentCache.isNotEmpty() &&
                    (cachedChars + content.length > MAX_CACHE_TOTAL_CHARS ||
                        documentCache.size >= MAX_CACHE_ENTRIES)
                ) {
                    val eldestKey = documentCache.keys.firstOrNull() ?: break
                    val eldest = documentCache.remove(eldestKey) ?: continue
                    cachedChars -= eldest.length.toLong()
                }
                documentCache[key] = content
                cachedChars += content.length.toLong()
            }
            if (cachedChars < 0L) cachedChars = 0L
        }
        return content
    }

    internal fun readTextFileBounded(file: File): String {
        file.inputStream().use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > MAX_TEXT_READ_BYTES) {
                    throw java.io.IOException("document grew past the size limit while reading")
                }
                out.write(buf, 0, n)
            }
            return out.toString(Charsets.UTF_8.name())
        }
    }

}
