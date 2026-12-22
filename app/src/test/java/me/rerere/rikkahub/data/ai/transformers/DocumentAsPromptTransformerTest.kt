package me.rerere.rikkahub.data.ai.transformers

import android.content.Context
import android.content.ContextWrapper
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.bot.CapabilityPack
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Coverage for [DocumentAsPromptTransformer]: pure path helper plus the real prompt
 * construction (XML attribute escaping, CDATA breakout safety, attachment order, workspace
 * package gating, 8MiB limits and cache accounting/eviction) via the URI-free resolver seam.
 */
class DocumentAsPromptTransformerTest {

    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var uploadDir: File

    @Before
    fun setUp() {
        uploadDir = File(temp.root, "upload").apply { mkdirs() }
        DocumentAsPromptTransformer.clearDocumentCacheForTest()
    }

    @After
    fun tearDown() {
        DocumentAsPromptTransformer.clearDocumentCacheForTest()
    }

    private fun jvmContext(): Context = ContextWrapper(null)

    private fun ctx(enabledPacks: Set<CapabilityPack>): TransformerContext = TransformerContext(
        context = jvmContext(),
        model = Model(modelId = "test-model"),
        assistant = Assistant(name = "Bot"),
        settings = Settings(enabledCapabilityPacks = enabledPacks),
    )

    private fun uploadFile(name: String, content: String): File =
        File(uploadDir, name).apply { writeText(content) }

    private fun doc(file: File, fileName: String = file.name, mime: String = "text/plain") =
        UIMessagePart.Document(url = "file:///fake/${file.name}", fileName = fileName, mime = mime)

    private fun resolver(vararg files: File): (String) -> File? {
        val byUrl = files.associateBy { "file:///fake/${it.name}" }
        return { url -> byUrl[url] }
    }

    @Test
    fun `file inside the upload folder resolves to its workspace path`() {
        val file = File(File("/data/user/0/pkg/files/upload"), "abc.png")
        val path = DocumentAsPromptTransformer.resolveWorkspacePathForFile(file)
        assertEquals("/upload/abc.png", path)
    }

    @Test
    fun `file outside the upload folder resolves to null`() {
        val file = File(File("/data/user/0/pkg/files/other"), "abc.png")
        val path = DocumentAsPromptTransformer.resolveWorkspacePathForFile(file)
        assertNull(path)
    }

    @Test
    fun `file with no parent resolves to null`() {
        val file = File("abc.png")
        val path = DocumentAsPromptTransformer.resolveWorkspacePathForFile(file)
        assertNull(path)
    }

    @Test
    fun `document prompt escapes XML attributes and splits CDATA breakout sequences`() {
        val file = uploadFile("doc1.txt", "before ]]> after <tag> & \"quote\"")
        val message = UIMessage(
            role = MessageRole.USER,
            parts = listOf(
                doc(file, fileName = "evil\" name<&>'.txt"),
                UIMessagePart.Text("question"),
            ),
        )

        val transformed = DocumentAsPromptTransformer.transformMessages(
            ctx(setOf(CapabilityPack.WORKSPACE)),
            listOf(message),
            resolver(file),
        )
        val prompt = transformed.single().parts.filterIsInstance<UIMessagePart.Text>().first().text

        assertTrue(
            prompt.startsWith(
                "<UploadFile name=\"evil&quot; name&lt;&amp;&gt;&apos;.txt\" " +
                    "path=\"/upload/doc1.txt\">\n<![CDATA[\n"
            ),
        )
        assertTrue(prompt.endsWith("\n]]>\n</UploadFile>"))
        assertTrue(
            "CDATA breakout must be split into adjacent sections",
            prompt.contains("before ]]]]><![CDATA[> after <tag> & \"quote\""),
        )
        assertFalse("unsplit ]]> must not appear in the prompt body", prompt.contains("before ]]> after"))
    }

    @Test
    fun `attachment prompts preserve original part order and workspace disabled gates image and path`() {
        val first = uploadFile("first.txt", "first content")
        val image = uploadFile("photo.png", "not-an-image")
        val second = uploadFile("second.txt", "second content")
        val message = UIMessage(
            role = MessageRole.USER,
            parts = listOf(
                UIMessagePart.Text("question"),
                doc(first),
                UIMessagePart.Image("file:///fake/${image.name}"),
                doc(second),
            ),
        )

        val enabled = DocumentAsPromptTransformer.transformMessages(
            ctx(setOf(CapabilityPack.WORKSPACE)),
            listOf(message),
            resolver(first, image, second),
        ).single()
        assertEquals(7, enabled.parts.size)
        val enabledTexts = enabled.parts.filterIsInstance<UIMessagePart.Text>().map { it.text }
        assertTrue(enabledTexts[0].contains("first content"))
        assertTrue(enabledTexts[1].startsWith("<UploadFile name=\"photo.png\" path=\"/upload/photo.png\" />"))
        assertTrue(enabledTexts[2].contains("second content"))
        assertEquals("question", enabledTexts[3])
        assertTrue("both documents must be advertised with their workspace paths",
            enabledTexts[0].contains("path=\"/upload/first.txt\"") &&
                enabledTexts[2].contains("path=\"/upload/second.txt\""),
        )

        val disabled = DocumentAsPromptTransformer.transformMessages(
            ctx(emptySet()),
            listOf(message),
            resolver(first, image, second),
        ).single()
        val disabledTexts = disabled.parts.filterIsInstance<UIMessagePart.Text>().map { it.text }
        assertEquals("image attachment must not be advertised without WORKSPACE", 3, disabledTexts.size)
        assertFalse(disabledTexts[0].contains("path="))
        assertFalse(disabledTexts[1].contains("path="))
        assertTrue(disabledTexts.joinToString("\n").let { !it.contains("/upload/") })
        assertEquals("question", disabledTexts[2])
    }

    @Test
    fun `files over 8 MiB are rejected before reading and never cached`() {
        val oversized = File(uploadDir, "big.txt")
        RandomAccessFile(oversized, "rw").use { it.setLength(DocumentAsPromptTransformer.MAX_DOCUMENT_BYTES + 1) }
        val message = UIMessage(
            role = MessageRole.USER,
            parts = listOf(doc(oversized, fileName = "big.txt")),
        )

        val transformed = DocumentAsPromptTransformer.transformMessages(
            ctx(setOf(CapabilityPack.WORKSPACE)),
            listOf(message),
            resolver(oversized),
        )
        val prompt = transformed.single().parts.filterIsInstance<UIMessagePart.Text>().first().text
        assertTrue(prompt.contains("[ERROR, file too large: big.txt]"))
        assertFalse(
            "oversized document must never be cached",
            DocumentAsPromptTransformer.cachedPathsForTest().any { it.endsWith("big.txt") },
        )
        assertEquals(0, DocumentAsPromptTransformer.cacheSizeForTest())
        assertEquals(0L, DocumentAsPromptTransformer.cachedCharsForTest())
    }

    @Test
    fun `streaming read bound aborts when a file grows past the limit`() {
        val oversized = File(uploadDir, "growing.txt")
        RandomAccessFile(oversized, "rw").use { it.setLength(DocumentAsPromptTransformer.MAX_TEXT_READ_BYTES + 1) }
        val error = runCatching { DocumentAsPromptTransformer.readTextFileBounded(oversized) }.exceptionOrNull()
        assertTrue("expected IOException, got $error", error is IOException)
        assertTrue(error?.message.orEmpty().contains("size limit"))
    }

    @Test
    fun `cache entry eviction subtracts evicted characters and preserves newest LRU entries`() {
        val files = (1..DocumentAsPromptTransformer.MAX_CACHE_ENTRIES + 1).map { index ->
            uploadFile("cache-$index.txt", "content-$index" + "-".repeat(index % 5))
        }
        for (file in files) {
            DocumentAsPromptTransformer.transformMessages(
                ctx(emptySet()),
                listOf(UIMessage(role = MessageRole.USER, parts = listOf(doc(file)))),
                resolver(file),
            )
        }

        assertEquals(DocumentAsPromptTransformer.MAX_CACHE_ENTRIES, DocumentAsPromptTransformer.cacheSizeForTest())
        val expectedChars = files.takeLast(DocumentAsPromptTransformer.MAX_CACHE_ENTRIES).sumOf { it.length().toLong() }
        assertEquals(expectedChars, DocumentAsPromptTransformer.cachedCharsForTest())
        assertTrue(DocumentAsPromptTransformer.cachedCharsForTest() < files.sumOf { it.length().toLong() })
        val cachedPaths = DocumentAsPromptTransformer.cachedPathsForTest()
        assertFalse("oldest entry must be evicted", files.first().canonicalPath in cachedPaths)
        assertTrue("newest entry must stay cached", files.last().canonicalPath in cachedPaths)

        // Re-access the oldest surviving entry (files[1]) so it becomes most-recently-used,
        // then add another file: files[2] (now the oldest) must be evicted instead.
        val reaccessed = files[1]
        DocumentAsPromptTransformer.transformMessages(
            ctx(emptySet()),
            listOf(UIMessage(role = MessageRole.USER, parts = listOf(doc(reaccessed)))),
            resolver(reaccessed),
        )
        val extra = uploadFile("cache-extra.txt", "extra")
        DocumentAsPromptTransformer.transformMessages(
            ctx(emptySet()),
            listOf(UIMessage(role = MessageRole.USER, parts = listOf(doc(extra)))),
            resolver(extra),
        )
        val afterPaths = DocumentAsPromptTransformer.cachedPathsForTest()
        assertFalse("next oldest must be evicted", files[2].canonicalPath in afterPaths)
        assertTrue("re-accessed entry must survive eviction", reaccessed.canonicalPath in afterPaths)
        assertEquals(DocumentAsPromptTransformer.MAX_CACHE_ENTRIES, afterPaths.size)
        val survivors = files.drop(3) + reaccessed + extra
        assertEquals(survivors.sumOf { it.length().toLong() }, DocumentAsPromptTransformer.cachedCharsForTest())
    }

    @Test
    fun `cache total character budget evicts oldest entries and stale same-path replacement updates count`() {
        val chunk = 2 * 1024 * 1024
        val content = "x".repeat(chunk)
        val files = (1..9).map { index -> uploadFile("large-$index.txt", content) }
        for (file in files) {
            DocumentAsPromptTransformer.transformMessages(
                ctx(emptySet()),
                listOf(UIMessage(role = MessageRole.USER, parts = listOf(doc(file)))),
                resolver(file),
            )
        }

        val maxChars = DocumentAsPromptTransformer.MAX_CACHE_TOTAL_CHARS
        assertEquals(8, DocumentAsPromptTransformer.cacheSizeForTest())
        assertEquals(8L * chunk, DocumentAsPromptTransformer.cachedCharsForTest())
        assertTrue(DocumentAsPromptTransformer.cachedCharsForTest() <= maxChars)
        val paths = DocumentAsPromptTransformer.cachedPathsForTest()
        assertFalse("budget eviction must remove the oldest entry", files.first().canonicalPath in paths)
        assertTrue("newest entries must remain cached", files.last().canonicalPath in paths)

        // Replacing a cached file with shorter content must subtract both the stale entry and
        // the replaced key exactly, not leave ghost characters behind.
        val replaced = files.last()
        replaced.writeText("tiny")
        DocumentAsPromptTransformer.transformMessages(
            ctx(emptySet()),
            listOf(UIMessage(role = MessageRole.USER, parts = listOf(doc(replaced)))),
            resolver(replaced),
        )
        assertEquals(
            "stale same-path replacement must update cachedChars accurately",
            7L * chunk + replaced.length().toLong(),
            DocumentAsPromptTransformer.cachedCharsForTest(),
        )
        assertEquals(8, DocumentAsPromptTransformer.cacheSizeForTest())
    }
}
