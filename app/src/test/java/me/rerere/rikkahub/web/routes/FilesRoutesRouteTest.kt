package me.rerere.rikkahub.web.routes

import android.content.ContextWrapper
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.db.dao.ManagedFileDAO
import me.rerere.rikkahub.data.db.entity.ManagedFileEntity
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.repository.FilesRepository
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.web.installWebStatusPages
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.uuid.Uuid

/**
 * Offline route-level tests using the existing Ktor CIO server + OkHttp client dependencies
 * (no ktor-server-test-host dependency is present in the offline dependency set).
 */
class FilesRoutesRouteTest {
    @get:Rule
    val tmp = TemporaryFolder()

    companion object {
        // The app ships slf4j-android for logcat routing; its first SLF4J lookup on a plain
        // JVM fails (android.util.Log is unavailable), after which SLF4J remains usable in
        // substitute mode. Run that one-time probe under a synchronized lazy before Ktor CIO
        // starts; lazy ensures parallel test methods do not race the initialization.
        private val slf4jPrepared: Unit by lazy {
            runCatching { org.slf4j.LoggerFactory.getILoggerFactory() }
            Unit
        }
    }

    @Before
    fun setUp() {
        slf4jPrepared
    }

    private class FakeDao : ManagedFileDAO {
        val rows = linkedMapOf<Long, ManagedFileEntity>()
        override suspend fun insert(file: ManagedFileEntity): Long {
            val id = (rows.keys.maxOrNull() ?: 0L) + 1
            rows[id] = file.copy(id = id)
            return id
        }
        override suspend fun update(file: ManagedFileEntity) { rows[file.id] = file }
        override suspend fun getById(id: Long) = rows[id]
        override suspend fun getByPath(relativePath: String) = rows.values.find { it.relativePath == relativePath }
        override fun listByFolder(folder: String): Flow<List<ManagedFileEntity>> =
            flowOf(rows.values.filter { it.folder == folder })
        override suspend fun deleteById(id: Long) = if (rows.remove(id) != null) 1 else 0
        override suspend fun deleteByPath(relativePath: String) =
            rows.values.removeAll { it.relativePath == relativePath }.let { if (it) 1 else 0 }
        override suspend fun deleteByFolder(folder: String) = rows.size.also { rows.clear() }
    }

    private class FakeOwnershipStore : WebFileOwnershipStore {
        val owners = linkedMapOf<String, Uuid>()
        val released = mutableListOf<String>()
        var claimCount = 0
        var failOnClaim: Int? = null

        override suspend fun ownerOf(relativePath: String): Uuid? = owners[relativePath]

        override suspend fun claim(relativePath: String, assistantId: Uuid) {
            claimCount += 1
            if (claimCount == failOnClaim) {
                throw IllegalStateException("simulated ownership commit failure")
            }
            owners[relativePath] = assistantId
        }

        override suspend fun release(relativePath: String) {
            owners.remove(relativePath)
            released += relativePath
        }

        override suspend fun snapshot(): Map<String, Uuid> = owners.toMap()
        override suspend fun restoreFromBackup(entries: Map<String, Uuid>, filesDir: File) {
            owners.clear()
            owners.putAll(entries)
        }
        override suspend fun pruneMissing(filesDir: File) {
            owners.keys.removeAll { !File(filesDir, it).isFile }
        }
    }

    private class FakeReferenceStore : WebFileReferenceStore {
        override suspend fun isReferencedByVisibleConversation(relativePath: String, assistantId: Uuid) = false
        override suspend fun isReferencedByNonVisibleConversation(relativePath: String, assistantId: Uuid) = false
        override suspend fun isReferencedByVisibleSettings(relativePath: String, assistantId: Uuid) = false
        override suspend fun isReferencedByOtherSettings(relativePath: String, assistantId: Uuid) = false
        override suspend fun isReferencedByDraft(relativePath: String) = false
        override suspend fun isReferencedByTaskArtifact(relativePath: String) = false
    }

    private class Fixture(
        val filesDir: File,
        val dao: FakeDao,
        val ownership: FakeOwnershipStore,
        val client: OkHttpClient,
        val baseUrl: String,
        val scope: AppScope,
    ) : AutoCloseable {
        override fun close() {
            scope.cancel()
        }
    }

    private suspend fun withServer(block: suspend (Fixture) -> Unit) {
        val rootFilesDir = tmp.newFolder("files-${Uuid.random()}")
        val dao = FakeDao()
        val ownership = FakeOwnershipStore()
        val scope = AppScope()
        val context = object : ContextWrapper(null) {
            override fun getFilesDir(): File = rootFilesDir
        }
        val filesManager = FilesManager(
            context = context,
            repository = FilesRepository(dao),
            appScope = scope,
        )
        val port = ServerSocket(0).use { it.localPort }
        val server = embeddedServer(CIO, host = "127.0.0.1", port = port) {
            install(ContentNegotiation) { json(JsonInstant) }
            installWebStatusPages()
            routing {
                route("/api") {
                    filesRoutes(
                        filesManager = filesManager,
                        context = context,
                        ownershipStore = ownership,
                        referenceStore = FakeReferenceStore(),
                    )
                }
            }
        }
        server.startSuspend(wait = false)
        val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
        val fixture = Fixture(
            filesDir = rootFilesDir,
            dao = dao,
            ownership = ownership,
            client = client,
            baseUrl = "http://127.0.0.1:$port",
            scope = scope,
        )
        try {
            block(fixture)
        } finally {
            fixture.close()
            server.stopSuspend(100, 1000)
        }
    }

    private fun Fixture.upload(vararg files: Pair<String, String>): Pair<Int, String> {
        val multipart = MultipartBody.Builder().setType(MultipartBody.FORM)
        files.forEach { (name, content) ->
            multipart.addFormDataPart(
                "file",
                name,
                content.toByteArray().toRequestBody("application/octet-stream".toMediaType()),
            )
        }
        val request = Request.Builder()
            .url("$baseUrl/api/files/upload")
            .post(multipart.build())
            .build()
        client.newCall(request).execute().use { response ->
            return response.code to response.body.string()
        }
    }

    private fun Fixture.get(path: String): Pair<Int, String> {
        val request = Request.Builder().url("$baseUrl$path").get().build()
        client.newCall(request).execute().use { response ->
            return response.code to response.body.string()
        }
    }

    private fun Fixture.delete(path: String): Pair<Int, String> {
        val request = Request.Builder().url("$baseUrl$path").delete().build()
        client.newCall(request).execute().use { response ->
            return response.code to response.body.string()
        }
    }

    @Test
    fun `upload download by id and path delete and unified 404 work end to end`() = runBlocking {
        withServer { f ->
            val (uploadCode, uploadBody) = f.upload("hello.txt" to "hello")
            assertEquals(201, uploadCode)
            assertTrue(uploadBody, uploadBody.contains("hello.txt"))
            val entity = f.dao.rows.values.single()
            assertTrue(File(f.filesDir, entity.relativePath).isFile)
            assertEquals(WEB_MAIN_BOT_ASSISTANT_ID, f.ownership.owners[entity.relativePath])

            val (idCode, idBody) = f.get("/api/files/id/${entity.id}")
            assertEquals(200, idCode)
            assertEquals("hello", idBody)
            val (pathCode, pathBody) = f.get("/api/files/path/${entity.relativePath}")
            assertEquals(200, pathCode)
            assertEquals("hello", pathBody)

            val hiddenPath = f.get("/api/files/path/upload/missing.png")
            val hiddenId = f.get("/api/files/id/999999")
            assertEquals(404, hiddenPath.first)
            assertEquals(404, hiddenId.first)
            assertEquals("File not found", errorMessage(hiddenPath.second))
            assertEquals("File not found", errorMessage(hiddenId.second))

            val (deleteCode, _) = f.delete("/api/files/${entity.id}")
            assertEquals(200, deleteCode)
            assertFalse(File(f.filesDir, entity.relativePath).exists())
            assertTrue(f.dao.rows.isEmpty())
            assertFalse(entity.relativePath in f.ownership.owners)
            assertEquals(404, f.get("/api/files/path/${entity.relativePath}").first)
            assertEquals(404, f.get("/api/files/id/${entity.id}").first)
        }
    }

    @Test
    fun `unsafe paths double encoding backslashes controls and multi segment tails are rejected`() = runBlocking {
        withServer { f ->
            File(File(f.filesDir, "upload").apply { mkdirs() }, "secret.txt").writeText("top-secret")
            val badPaths = listOf(
                "/api/files/path/upload/%2e%2e%2fsecret",
                "/api/files/path/upload/%252e%252e%252fsecret",
                "/api/files/path/upload/a%2fb",
                "/api/files/path/upload/a%5cb",
                "/api/files/path/upload/a%00b",
                "/api/files/path/upload/a/b",
            )
            for (path in badPaths) {
                val (code, body) = f.get(path)
                assertTrue("$path -> $code $body", code == 400 || code == 404)
                assertFalse("must not leak secret for $path", body.contains("top-secret"))
            }
        }
    }

    @Test
    fun `claim failure rolls back every saved file row and ownership entry`() = runBlocking {
        withServer { f ->
            f.ownership.failOnClaim = 2
            val (code, body) = f.upload("a.txt" to "a", "b.txt" to "b")
            assertEquals(500, code)
            assertTrue(body.contains("simulated ownership commit failure"))
            assertTrue("failed upload must not leave DB rows", f.dao.rows.isEmpty())
            val uploadDir = File(f.filesDir, "upload")
            assertTrue(
                "failed upload must not leave files: ${uploadDir.listFiles()?.toList()}",
                uploadDir.listFiles().orEmpty().isEmpty(),
            )
            assertTrue(
                "failed upload must not leave ownership: ${f.ownership.owners}",
                f.ownership.owners.isEmpty(),
            )
            assertTrue(f.ownership.released.size >= 1)
        }
    }

    @Test
    fun `file count limit rejects oversized batch before any side effect`() = runBlocking {
        withServer { f ->
            val files = (1..(WebUploadLimits.MAX_FILES_PER_REQUEST + 1)).map { "f$it.txt" to "x" }
            val (code, body) = f.upload(*files.toTypedArray())
            assertEquals(400, code)
            assertTrue(body.contains("Too many files"))
            assertTrue(f.dao.rows.isEmpty())
            assertTrue(File(f.filesDir, "upload").listFiles().orEmpty().isEmpty())
            assertTrue(f.ownership.owners.isEmpty())
        }
    }

    @Test
    fun `symlinked upload is not served and its outside target stays hidden`() = runBlocking {
        withServer { f ->
            val outside = File(tmp.root, "outside-secret.txt").apply { writeText("outside-secret") }
            val upload = File(f.filesDir, "upload").apply { mkdirs() }
            Files.createSymbolicLink(File(upload, "link.txt").toPath(), outside.toPath())
            f.ownership.owners["upload/link.txt"] = WEB_MAIN_BOT_ASSISTANT_ID

            val (code, body) = f.get("/api/files/path/upload/link.txt")
            assertEquals(404, code)
            assertFalse(body.contains("outside-secret"))
            assertEquals("File not found", errorMessage(body))
        }
    }

    private fun errorMessage(body: String): String? =
        runCatching {
            JsonInstant.parseToJsonElement(body)
                .let { it as kotlinx.serialization.json.JsonObject }
                .get("error")
                ?.let { (it as kotlinx.serialization.json.JsonPrimitive).content }
        }.getOrNull()
}
