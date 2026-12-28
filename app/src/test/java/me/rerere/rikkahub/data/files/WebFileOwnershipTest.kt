package me.rerere.rikkahub.data.files

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.uuid.Uuid

class WebFileOwnershipTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private class FakePrefsContext : ContextWrapper(null) {
        var rejectCommits = false
        var beforeCommit: (() -> Unit)? = null
        val values = mutableMapOf<String, Any>()
        private val prefs = object : SharedPreferences {
            override fun getAll(): MutableMap<String, *> = values.toMutableMap()
            override fun getString(key: String?, defValue: String?): String? =
                if (key != null && values.containsKey(key)) values[key] as? String else defValue
            @Suppress("UNCHECKED_CAST")
            override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
                if (key != null && values.containsKey(key)) values[key] as? MutableSet<String> else defValues
            override fun getInt(key: String?, defValue: Int): Int =
                if (key != null && values.containsKey(key)) values[key] as? Int ?: defValue else defValue
            override fun getLong(key: String?, defValue: Long): Long =
                if (key != null && values.containsKey(key)) values[key] as? Long ?: defValue else defValue
            override fun getFloat(key: String?, defValue: Float): Float =
                if (key != null && values.containsKey(key)) values[key] as? Float ?: defValue else defValue
            override fun getBoolean(key: String?, defValue: Boolean): Boolean =
                if (key != null && values.containsKey(key)) values[key] as? Boolean ?: defValue else defValue
            override fun contains(key: String?): Boolean = key != null && values.containsKey(key)
            override fun edit(): SharedPreferences.Editor = Editor(values, this@FakePrefsContext)
            override fun registerOnSharedPreferenceChangeListener(
                listener: SharedPreferences.OnSharedPreferenceChangeListener?,
            ) = Unit
            override fun unregisterOnSharedPreferenceChangeListener(
                listener: SharedPreferences.OnSharedPreferenceChangeListener?,
            ) = Unit
        }

        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        override fun getApplicationContext(): Context = this

        private class Editor(
            private val values: MutableMap<String, Any>,
            private val owner: FakePrefsContext,
        ) : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private var clearRequested = false
            private val removed = Any()

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value ?: removed
            }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = values?.toMutableSet() ?: removed
            }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun remove(key: String?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = removed
            }
            override fun clear(): SharedPreferences.Editor = apply { clearRequested = true }

            override fun commit(): Boolean {
                owner.beforeCommit?.invoke()
                if (clearRequested) values.clear()
                pending.forEach { (key, value) ->
                    if (value == null || value === removed) values.remove(key) else values[key] = value!!
                }
                pending.clear()
                clearRequested = false
                return !owner.rejectCommits
            }

            override fun apply() {
                commit()
            }
        }
    }

    private fun uploadFile(filesDir: File, relativePath: String): File =
        File(filesDir, relativePath).apply {
            parentFile!!.mkdirs()
            writeText("data-$relativePath")
        }

    @Test
    fun `shared prefs store persists claims and restores memory on commit failure`() = runBlocking {
        val context = FakePrefsContext()
        val store = SharedPrefsWebFileOwnershipStore(context)
        val path = "upload/a.png"
        val owner = Uuid.random()

        store.claim(path, owner)
        assertEquals(owner, store.ownerOf(path))
        assertEquals(mapOf(path to owner), store.snapshot())

        val other = Uuid.random()
        context.rejectCommits = true
        val claimError = runCatching { store.claim("upload/b.png", other) }.exceptionOrNull()
        assertTrue(claimError is IllegalStateException)
        assertNull("failed claim must not leave phantom ownership", store.ownerOf("upload/b.png"))

        val releaseError = runCatching { store.release(path) }.exceptionOrNull()
        assertTrue(releaseError is IllegalStateException)
        assertEquals("failed release must restore previous ownership", owner, store.ownerOf(path))

        context.rejectCommits = false
        store.release(path)
        assertNull(store.ownerOf(path))
        assertTrue(store.snapshot().isEmpty())
    }

    @Test
    fun `snapshot ignores corrupt paths and malformed owner values`() = runBlocking {
        val context = FakePrefsContext()
        val store = SharedPrefsWebFileOwnershipStore(context)
        val good = Uuid.random()
        context.values["upload/good.png"] = good.toString()
        context.values["upload/../escape.png"] = Uuid.random().toString()
        context.values["upload/%2e%2e/x.png"] = Uuid.random().toString()
        context.values["images/not-upload.png"] = Uuid.random().toString()
        context.values["upload/bad-id.png"] = "not-a-uuid"

        assertEquals(mapOf("upload/good.png" to good), store.snapshot())
    }

    @Test
    fun `restore merges backup owners prunes missing files and keeps existing local files`() = runBlocking {
        val context = FakePrefsContext()
        val store = SharedPrefsWebFileOwnershipStore(context)
        val filesDir = temporary.newFolder("files-restore")
        uploadFile(filesDir, "upload/existing.png")
        uploadFile(filesDir, "upload/restored.png")
        val staleOwner = Uuid.random()
        val existingOwner = Uuid.random()
        val restoredOwner = Uuid.random()
        val missingOwner = Uuid.random()
        context.values["upload/existing.png"] = existingOwner.toString()
        context.values["upload/stale.png"] = staleOwner.toString()

        store.restoreFromBackup(
            mapOf(
                "upload/restored.png" to restoredOwner,
                "upload/missing.png" to missingOwner,
            ),
            filesDir,
        )

        assertEquals(
            mapOf("upload/existing.png" to existingOwner, "upload/restored.png" to restoredOwner),
            store.snapshot(),
        )

        // Legacy backup without ownership entries keeps existing files and prunes missing ones.
        context.values["upload/gone.png"] = Uuid.random().toString()
        store.restoreFromBackup(emptyMap(), filesDir)
        assertEquals(
            mapOf("upload/existing.png" to existingOwner, "upload/restored.png" to restoredOwner),
            store.snapshot(),
        )
    }

    @Test
    fun `pruneMissing drops stale entries and restore failure keeps previous state`() = runBlocking {
        val context = FakePrefsContext()
        val store = SharedPrefsWebFileOwnershipStore(context)
        val filesDir = temporary.newFolder("files-prune")
        uploadFile(filesDir, "upload/alive.png")
        val aliveOwner = Uuid.random()
        context.values["upload/alive.png"] = aliveOwner.toString()
        context.values["upload/missing.png"] = Uuid.random().toString()

        store.pruneMissing(filesDir)
        assertEquals(mapOf("upload/alive.png" to aliveOwner), store.snapshot())

        context.rejectCommits = true
        val error = runCatching {
            store.restoreFromBackup(mapOf("upload/alive.png" to Uuid.random()), filesDir)
        }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
        assertEquals("failed restore must keep previous ownership", aliveOwner, store.ownerOf("upload/alive.png"))
    }

    @Test
    fun `prune and restore clean malformed raw keys from shared prefs`() = runBlocking {
        val context = FakePrefsContext()
        val store = SharedPrefsWebFileOwnershipStore(context)
        val filesDir = temporary.newFolder("files-malformed")
        uploadFile(filesDir, "upload/alive.png")
        val aliveOwner = Uuid.random()
        context.values["upload/alive.png"] = aliveOwner.toString()
        context.values["upload/../escape.png"] = Uuid.random().toString()
        context.values["upload/bad-id.png"] = "not-a-uuid"
        context.values["images/not-upload.png"] = Uuid.random().toString()
        context.values["upload/non-string.png"] = 42

        store.pruneMissing(filesDir)

        assertEquals(setOf("upload/alive.png"), context.values.keys)
        assertEquals(aliveOwner.toString(), context.values["upload/alive.png"])

        context.values["upload/restored.png"] = Uuid.random().toString()
        context.values["upload/../escape2.png"] = Uuid.random().toString()
        uploadFile(filesDir, "upload/restored.png")
        store.restoreFromBackup(emptyMap(), filesDir)
        assertEquals(setOf("upload/alive.png", "upload/restored.png"), context.values.keys)
    }

    @Test
    fun `concurrent prune does not lose a claim and restore does not resurrect a release`() = runBlocking {
        val context = FakePrefsContext()
        val store = SharedPrefsWebFileOwnershipStore(context)
        val filesDir = temporary.newFolder("files-concurrent")
        uploadFile(filesDir, "upload/stale.png")
        uploadFile(filesDir, "upload/claimed.png")
        uploadFile(filesDir, "upload/released.png")
        val staleOwner = Uuid.random()
        val releasedOwner = Uuid.random()
        context.values["upload/stale.png"] = staleOwner.toString()
        context.values["upload/released.png"] = releasedOwner.toString()
        context.values["upload/missing.png"] = Uuid.random().toString()

        // Pause prune after it has read the ownership snapshot and queued its commit.
        val pruneCommitReached = CompletableDeferred<Unit>()
        val releasePruneCommit = CompletableDeferred<Unit>()
        val paused = AtomicBoolean(false)
        context.beforeCommit = {
            if (paused.compareAndSet(false, true)) {
                pruneCommitReached.complete(Unit)
                runBlocking { releasePruneCommit.await() }
            }
        }
        val pruneJob = launch(Dispatchers.Default) {
            store.pruneMissing(filesDir)
        }
        withTimeout(5_000) { pruneCommitReached.await() }

        val claimOwner = Uuid.random()
        val claimJob = launch(Dispatchers.Default) { store.claim("upload/claimed.png", claimOwner) }
        // The mutex must keep claim from overtaking prune's in-flight read/modify/write.
        assertNull(withTimeoutOrNull(150) { claimJob.join() })
        releasePruneCommit.complete(Unit)
        claimJob.join()
        pruneJob.join()
        assertEquals(claimOwner, store.ownerOf("upload/claimed.png"))
        assertEquals(
            mapOf(
                "upload/stale.png" to staleOwner,
                "upload/claimed.png" to claimOwner,
                "upload/released.png" to releasedOwner,
            ),
            store.snapshot(),
        )

        // Pause a restore commit while a release must wait, then ensure the released entry
        // cannot be resurrected by restore's older snapshot.
        context.beforeCommit = null
        val restoreCommitReached = CompletableDeferred<Unit>()
        val releaseRestoreCommit = CompletableDeferred<Unit>()
        val restorePaused = AtomicBoolean(false)
        context.beforeCommit = {
            if (restorePaused.compareAndSet(false, true)) {
                restoreCommitReached.complete(Unit)
                runBlocking { releaseRestoreCommit.await() }
            }
        }
        val restoreJob = launch(Dispatchers.Default) {
            store.restoreFromBackup(
                mapOf("upload/released.png" to Uuid.random()),
                filesDir,
            )
        }
        withTimeout(5_000) { restoreCommitReached.await() }
        val releaseJob = launch(Dispatchers.Default) { store.release("upload/released.png") }
        assertNull(withTimeoutOrNull(150) { releaseJob.join() })
        releaseRestoreCommit.complete(Unit)
        restoreJob.join()
        releaseJob.join()
        assertNull(store.ownerOf("upload/released.png"))
    }

    @Test
    fun `ownership codec roundtrips and rejects invalid paths versions and ids`() {
        val owner = Uuid.random()
        val owners = mapOf("upload/b.png" to owner, "upload/a b!.png" to Uuid.random())
        val encoded = WebFileOwnershipCodec.encode(JsonInstant, owners)
        assertEquals(owners, WebFileOwnershipCodec.decode(JsonInstant, encoded))

        val invalidMessages = listOf(
            "not-json",
            "[]",
            """{"owners":{}}""",
            """{"version":2,"owners":{}}""",
            """{"version":1}""",
            """{"version":1,"owners":{"upload/%2e%2e/x":"${owner}"}}""",
            """{"version":1,"owners":{"images/x.png":"${owner}"}}""",
            """{"version":1,"owners":{"upload/x.png":"not-a-uuid"}}""",
            """{"version":1,"owners":{"upload/x.png":123}}""",
        )
        for (text in invalidMessages) {
            val error = runCatching { WebFileOwnershipCodec.decode(JsonInstant, text) }.exceptionOrNull()
            assertTrue("expected rejection for $text, got $error", error is IllegalArgumentException)
        }
    }

    @Test
    fun `generated upload extensions never introduce percent signs and stay path normalized`() {
        val names = listOf(
            "report.%2e",
            "photo.PNG",
            "archive.tar.gz",
            "weird.%%%",
            "no-extension",
        )
        for (displayName in names) {
            val leaf = FileUtils.buildUuidFileName(displayName, mimeType = null)
            assertFalse("generated leaf must not contain %: $leaf", '%' in leaf)
            assertTrue("generated leaf must be safe: $leaf", leaf.matches(Regex("[0-9a-f-]+\\.[a-z0-9_-]+")))
            assertEquals(
                "upload/$leaf",
                normalizeUploadPathOrNull("upload/$leaf"),
            )
        }
        assertTrue(FileUtils.buildUuidFileName("photo.PNG", null).endsWith(".png"))
        assertTrue(FileUtils.buildUuidFileName("no-extension", null).endsWith(".bin"))
        assertTrue(FileUtils.buildUuidFileName("weird.%%%", null).endsWith(".bin"))
        assertTrue(FileUtils.buildUuidFileName("file.jpg%2e", null).endsWith(".jpg2e"))
    }
}
