package me.rerere.rikkahub.ui.pages.extensions.skills

import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GitHubSkillImportTest {

    private class FakeFetcher(
        private val handler: suspend (url: String, maxBytes: Long) -> GitHubFetchResult,
    ) : GitHubFetcher {
        val requests = mutableListOf<Pair<String, Long>>()
        override suspend fun fetch(url: String, maxBytes: Long): GitHubFetchResult {
            requests += url to maxBytes
            return handler(url, maxBytes)
        }
    }

    private fun listing(vararg entries: String): GitHubFetchResult =
        GitHubFetchResult.Ok("[${entries.joinToString(",")}]".toByteArray())

    private fun fileEntry(
        path: String,
        downloadUrl: String = "https://raw.githubusercontent.com/acme/skills/main/$path",
    ): String = """{"type":"file","path":"$path","download_url":"$downloadUrl"}"""

    private fun dirEntry(path: String): String = """{"type":"dir","path":"$path"}"""

    @Test
    fun `parses github repo urls and rejects unsafe paths`() {
        assertEquals(
            GitHubRepoInfo("acme", "skills", "HEAD", ""),
            parseGitHubRepoUrl("https://github.com/acme/skills"),
        )
        assertEquals(
            GitHubRepoInfo("acme", "skills", "main", "pack/skill-one"),
            parseGitHubRepoUrl("https://github.com/acme/skills/tree/main/pack/skill-one/"),
        )
        assertNull(parseGitHubRepoUrl("http://github.com/acme/skills"))
        assertNull(parseGitHubRepoUrl("https://gitlab.com/acme/skills"))
        assertNull(parseGitHubRepoUrl("https://github.com/acme"))
        assertNull(parseGitHubRepoUrl("https://github.com/acme/skills/tree/main/../escape"))
        assertNull(parseGitHubRepoUrl("https://github.com/../skills"))
    }

    @Test
    fun `imports nested skill files with project limits and parses frontmatter name`() = runBlocking {
        val info = parseGitHubRepoUrl("https://github.com/acme/skills/tree/main/skill-one")!!
        val rootUrl = "https://api.github.com/repos/acme/skills/contents/skill-one?ref=main"
        val scriptsUrl = "https://api.github.com/repos/acme/skills/contents/skill-one/scripts?ref=main"
        val skillMdUrl = "https://raw.githubusercontent.com/acme/skills/main/skill-one/SKILL.md"
        val scriptUrl = "https://raw.githubusercontent.com/acme/skills/main/skill-one/scripts/index.html"
        val fetcher = FakeFetcher { url, _ ->
            when (url) {
                rootUrl -> listing(
                    fileEntry("skill-one/SKILL.md", skillMdUrl),
                    dirEntry("skill-one/scripts"),
                )
                scriptsUrl -> listing(fileEntry("skill-one/scripts/index.html", scriptUrl))
                skillMdUrl -> GitHubFetchResult.Ok(
                    """
                    ---
                    name: demo-skill
                    description: Demo
                    ---
                    Body
                    """.trimIndent().toByteArray()
                )
                scriptUrl -> GitHubFetchResult.Ok("<script>1</script>".toByteArray())
                else -> GitHubFetchResult.NotFound
            }
        }
        val result = GitHubSkillImporter(fetcher).import(info)
        val ok = result as GitHubSkillImporter.Result.Ok
        assertEquals("demo-skill", ok.skillName)
        assertEquals(listOf("SKILL.md", "scripts/index.html"), ok.files.keys.toList())
        assertTrue(ok.files.getValue("SKILL.md").contains("Body"))
        assertEquals("<script>1</script>", ok.files.getValue("scripts/index.html"))
        assertTrue(fetcher.requests.all { (_, limit) -> limit == GitHubSkillLimits.MAX_RESPONSE_BYTES || limit == GitHubSkillLimits.MAX_FILE_BYTES })
        assertEquals(GitHubSkillLimits.MAX_RESPONSE_BYTES, fetcher.requests.first().second)
    }

    @Test
    fun `enforces file count depth response single and total size limits`() = runBlocking {
        val info = GitHubRepoInfo("acme", "skills", "main", "repo")

        val tooManyEntries = Array(GitHubSkillLimits.MAX_FILES + 1) { i ->
            fileEntry("repo/f$i.txt")
        }
        val tooManyFetcher = FakeFetcher { _, _ -> listing(*tooManyEntries) }
        val tooMany = GitHubSkillImporter(tooManyFetcher).import(info)
        assertEquals(
            GitHubSkillImportError.TooManyFiles(GitHubSkillLimits.MAX_FILES),
            (tooMany as GitHubSkillImporter.Result.Err).error,
        )
        assertEquals("must stop before fetching files", 1, tooManyFetcher.requests.size)

        val tooManyDirsFetcher = FakeFetcher { url, _ ->
            when {
                url.endsWith("/contents/repo?ref=main") -> listing(
                    dirEntry("repo/d1"),
                    dirEntry("repo/d2"),
                )
                url.endsWith("/contents/repo/d1?ref=main") -> listing(dirEntry("repo/d1/x"))
                url.endsWith("/contents/repo/d2?ref=main") -> listing()
                else -> listing()
            }
        }
        val tooManyDirs = GitHubSkillImporter(tooManyDirsFetcher, maxDirectories = 2).import(info)
        assertEquals(
            GitHubSkillImportError.TooManyDirectories(2),
            (tooManyDirs as GitHubSkillImporter.Result.Err).error,
        )

        val deepFetcher = FakeFetcher { url, _ ->
            when {
                url.endsWith("/contents/repo?ref=main") -> listing(dirEntry("repo/d1"))
                url.endsWith("/contents/repo/d1?ref=main") -> listing(dirEntry("repo/d1/d2"))
                url.endsWith("/contents/repo/d1/d2?ref=main") -> listing(dirEntry("repo/d1/d2/d3"))
                else -> GitHubFetchResult.NotFound
            }
        }
        val deep = GitHubSkillImporter(deepFetcher, maxDepth = 2).import(info)
        assertEquals(
            GitHubSkillImportError.TooDeep(2),
            (deep as GitHubSkillImporter.Result.Err).error,
        )

        val responseTooLarge = GitHubSkillImporter(
            FakeFetcher { _, _ -> GitHubFetchResult.TooLarge(GitHubSkillLimits.MAX_RESPONSE_BYTES) }
        ).import(info)
        assertEquals(
            GitHubSkillImportError.ResponseTooLarge(GitHubSkillLimits.MAX_RESPONSE_BYTES),
            (responseTooLarge as GitHubSkillImporter.Result.Err).error,
        )

        val largeFileFetcher = FakeFetcher { url, _ ->
            if (url.contains("/contents/")) {
                listing(fileEntry("repo/SKILL.md", "https://raw.githubusercontent.com/acme/skills/main/repo/SKILL.md"))
            } else {
                GitHubFetchResult.Ok(ByteArray(11) { 'a'.code.toByte() })
            }
        }
        val largeFile = GitHubSkillImporter(largeFileFetcher, maxFileBytes = 10).import(info)
        assertEquals(
            GitHubSkillImportError.FileTooLarge("SKILL.md", 10),
            (largeFile as GitHubSkillImporter.Result.Err).error,
        )

        val totalFetcher = FakeFetcher { url, _ ->
            when {
                url.contains("/contents/") -> listing(
                    fileEntry("repo/SKILL.md"),
                    fileEntry("repo/extra.txt"),
                )
                url.endsWith("SKILL.md") -> GitHubFetchResult.Ok("---\nname: x\n---\nbody".toByteArray())
                else -> GitHubFetchResult.Ok("123456".toByteArray())
            }
        }
        val total = GitHubSkillImporter(totalFetcher, maxTotalBytes = 10).import(info)
        assertEquals(
            GitHubSkillImportError.TotalTooLarge(10),
            (total as GitHubSkillImporter.Result.Err).error,
        )
    }

    @Test
    fun `rejects binary html invalid duplicate paths and untrusted download urls`() = runBlocking {
        val info = GitHubRepoInfo("acme", "skills", "main", "repo")
        fun skillFetcher(bytes: ByteArray) = FakeFetcher { url, _ ->
            if (url.contains("/contents/")) {
                listing(fileEntry("repo/SKILL.md"))
            } else {
                GitHubFetchResult.Ok(bytes)
            }
        }
        assertEquals(
            GitHubSkillImportError.BinaryFile("SKILL.md"),
            (GitHubSkillImporter(skillFetcher(byteArrayOf(65, 0, 66))).import(info) as GitHubSkillImporter.Result.Err).error,
        )
        assertEquals(
            GitHubSkillImportError.HtmlResponse("SKILL.md"),
            (GitHubSkillImporter(skillFetcher("<!doctype html><html></html>".toByteArray())).import(info) as GitHubSkillImporter.Result.Err).error,
        )
        assertEquals(
            GitHubSkillImportError.MissingName,
            (GitHubSkillImporter(skillFetcher("---\ndescription: no name\n---\nbody".toByteArray())).import(info) as GitHubSkillImporter.Result.Err).error,
        )

        val missingSkillMd = GitHubSkillImporter(
            FakeFetcher { _, _ -> listing(fileEntry("repo/README.md")) }
        ).import(info)
        assertEquals(
            GitHubSkillImportError.MissingSkillMd,
            (missingSkillMd as GitHubSkillImporter.Result.Err).error,
        )

        val invalidPath = GitHubSkillImporter(
            FakeFetcher { _, _ -> listing(fileEntry("repo/../escape.md")) }
        ).import(info)
        assertEquals(
            GitHubSkillImportError.InvalidPath("repo/../escape.md"),
            (invalidPath as GitHubSkillImporter.Result.Err).error,
        )

        val duplicate = GitHubSkillImporter(
            FakeFetcher { _, _ ->
                listing(
                    fileEntry("repo/SKILL.md"),
                    fileEntry("repo/SKILL.md"),
                )
            }
        ).import(info)
        assertEquals(
            GitHubSkillImportError.DuplicateFile("SKILL.md"),
            (duplicate as GitHubSkillImporter.Result.Err).error,
        )

        val untrusted = GitHubSkillImporter(
            FakeFetcher { _, _ ->
                listing(fileEntry("repo/SKILL.md", downloadUrl = "http://evil.example/SKILL.md"))
            }
        ).import(info)
        assertEquals(
            GitHubSkillImportError.UntrustedDownloadUrl("SKILL.md"),
            (untrusted as GitHubSkillImporter.Result.Err).error,
        )

        val apiFailure = GitHubSkillImporter(
            FakeFetcher { _, _ -> GitHubFetchResult.Failure(500, "HTTP 500") }
        ).import(info)
        assertEquals(
            GitHubSkillImportError.ApiFailure(500, "HTTP 500"),
            (apiFailure as GitHubSkillImporter.Result.Err).error,
        )

        val downloadFailure = GitHubSkillImporter(
            FakeFetcher { url, _ ->
                if (url.contains("/contents/")) listing(fileEntry("repo/SKILL.md"))
                else GitHubFetchResult.NotFound
            }
        ).import(info)
        assertEquals(
            GitHubSkillImportError.DownloadFailed("SKILL.md", "HTTP 404"),
            (downloadFailure as GitHubSkillImporter.Result.Err).error,
        )
    }

    @Test
    fun `rejects missing description and invalid skill names before downloading assets`() = runBlocking {
        val info = GitHubRepoInfo("acme", "skills", "main", "repo")
        fun importerFor(skillMd: String): GitHubSkillImporter = GitHubSkillImporter(
            FakeFetcher { url, _ ->
                if (url.contains("/contents/")) {
                    listing(fileEntry("repo/SKILL.md"))
                } else {
                    GitHubFetchResult.Ok(skillMd.toByteArray())
                }
            }
        )

        val missingDescription = importerFor("---\nname: demo-skill\n---\nBody").import(info)
        assertEquals(
            GitHubSkillImportError.MissingDescription,
            (missingDescription as GitHubSkillImporter.Result.Err).error,
        )
        val blankDescription = importerFor("---\nname: demo-skill\ndescription: \"  \"\n---\nBody").import(info)
        assertEquals(
            GitHubSkillImportError.MissingDescription,
            (blankDescription as GitHubSkillImporter.Result.Err).error,
        )
        val invalidName = importerFor("---\nname: bad/name\ndescription: Demo\n---\nBody").import(info)
        assertEquals(
            GitHubSkillImportError.InvalidName("bad/name"),
            (invalidName as GitHubSkillImporter.Result.Err).error,
        )
    }

    @Test
    fun `okHttp fetcher bounds response body and maps http failures`() = runBlocking {
        val capturedRequest = AtomicReference("")
        val server = ServerSocket(0, 20, InetAddress.getByName("127.0.0.1"))
        val thread = Thread {
            while (!server.isClosed) {
                try {
                    server.accept().use { socket ->
                        socket.soTimeout = 2_000
                        val reader = socket.getInputStream().bufferedReader()
                        val requestLines = StringBuilder()
                        while (true) {
                            val line = reader.readLine() ?: break
                            requestLines.appendLine(line)
                            if (line.isEmpty()) break
                        }
                        capturedRequest.set(requestLines.toString())
                        val path = requestLines.lineSequence().firstOrNull()
                            ?.split(' ')
                            ?.getOrNull(1)
                            .orEmpty()
                        val (status, body) = when (path) {
                            "/small" -> "200 OK" to "hello"
                            "/large" -> "200 OK" to "0123456789ABCDEF"
                            "/missing" -> "404 Not Found" to "no"
                            else -> "500 Internal Server Error" to "err"
                        }
                        val response = "HTTP/1.1 $status\r\n" +
                            "Content-Length: ${body.length}\r\n" +
                            "Connection: close\r\n\r\n$body"
                        socket.getOutputStream().apply {
                            write(response.toByteArray(Charsets.UTF_8))
                            flush()
                        }
                    }
                } catch (_: Exception) {
                    break
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
        val client = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .callTimeout(5, TimeUnit.SECONDS)
            .build()
        try {
            val fetcher = OkHttpGitHubFetcher(client)
            val base = "http://127.0.0.1:${server.localPort}"
            val small = fetcher.fetch("$base/small", maxBytes = 10) as GitHubFetchResult.Ok
            assertEquals("hello", small.bytes.toString(Charsets.UTF_8))
            val requestHeaders = capturedRequest.get().lowercase()
            assertTrue(requestHeaders.contains("accept: application/vnd.github+json"))
            assertTrue(requestHeaders.contains("user-agent: rikkahub-agent/skill-importer"))
            assertEquals(
                GitHubFetchResult.TooLarge(10),
                fetcher.fetch("$base/large", maxBytes = 10),
            )
            assertEquals(GitHubFetchResult.NotFound, fetcher.fetch("$base/missing", maxBytes = 10))
            assertEquals(
                GitHubFetchResult.Failure(500, "HTTP 500"),
                fetcher.fetch("$base/fail", maxBytes = 10),
            )
        } finally {
            runCatching { server.close() }
            thread.join(1_000)
        }
    }

    @Test
    fun `okHttp fetcher cancels in-flight blocking request on coroutine cancellation`() = runBlocking {
        val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val accepted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val thread = Thread {
            try {
                server.accept().use {
                    accepted.countDown()
                    release.await(5, TimeUnit.SECONDS)
                }
            } catch (_: Exception) {
                // Server closes when the test ends.
            }
        }.apply {
            isDaemon = true
            start()
        }
        val client = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .build()
        try {
            val fetcher = OkHttpGitHubFetcher(client)
            val job = launch(Dispatchers.Default) {
                fetcher.fetch("http://127.0.0.1:${server.localPort}/slow", maxBytes = 10)
            }
            assertTrue("server should receive the request", accepted.await(2, TimeUnit.SECONDS))
            withTimeout(2_000) { job.cancelAndJoin() }
            assertTrue(job.isCancelled)
        } finally {
            release.countDown()
            runCatching { server.close() }
            thread.join(1_000)
        }
    }

    @Test
    fun `importer propagates cancellation from a suspended fetch`() = runBlocking {
        val info = GitHubRepoInfo("acme", "skills", "main", "")
        val fetcher = FakeFetcher { _, _ -> throw CancellationException("cancelled") }
        val outcome = runCatching { GitHubSkillImporter(fetcher).import(info) }
        assertTrue(outcome.exceptionOrNull() is CancellationException)
    }

    @Test
    fun `binary detection rejects nul and malformed utf8 but accepts utf8 text`() {
        assertTrue(isProbablyBinary(byteArrayOf(0x41, 0x00, 0x42)))
        assertTrue(isProbablyBinary(byteArrayOf(0x80.toByte(), 0x81.toByte())))
        assertEquals(false, isProbablyBinary("你好, skill".toByteArray(Charsets.UTF_8)))
        assertTrue(isTrustedGitHubDownloadUrl("https://raw.githubusercontent.com/a/b/main/SKILL.md"))
        assertTrue(isTrustedGitHubDownloadUrl("https://github.com/a/b/raw/main/SKILL.md"))
        assertEquals(false, isTrustedGitHubDownloadUrl("http://raw.githubusercontent.com/a/b"))
        assertEquals(false, isTrustedGitHubDownloadUrl("https://user:pass@raw.githubusercontent.com/a/b"))
        assertEquals(false, isTrustedGitHubDownloadUrl("https://evil.example/a"))
    }
}
