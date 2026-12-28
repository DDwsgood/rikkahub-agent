package me.rerere.rikkahub.data.credential

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class EncryptedCredentialStoreTest {
    private val tempDirs = mutableListOf<File>()

    @After
    fun cleanup() {
        tempDirs.forEach { it.deleteRecursively() }
    }

    private fun newDir(): File =
        Files.createTempDirectory("credential-store-test").toFile().also { tempDirs += it }

    private class TestKeyProvider(initialKey: SecretKey? = newKey()) : CredentialKeyProvider {
        var key: SecretKey? = initialKey
        var createCount: Int = 0
        var existingCalls: Int = 0

        override fun existingKeyOrNull(): SecretKey? {
            existingCalls++
            return key
        }

        override fun getOrCreateKey(): SecretKey {
            key?.let { return it }
            createCount++
            return newKey().also { key = it }
        }

        companion object {
            fun newKey(): SecretKey = SecretKeySpec(
                ByteArray(32).also(SecureRandom()::nextBytes),
                "AES",
            )
        }
    }

    private fun legacyEncrypt(plaintext: ByteArray, key: SecretKey): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext)
        return iv + ciphertext
    }

    private fun newStore(
        file: File,
        keys: TestKeyProvider = TestKeyProvider(),
        fileOps: CredentialFileOps = RealCredentialFileOps(),
        validate: (String) -> Unit = {},
        alias: String = "test_alias",
    ): EncryptedCredentialStore<String> = EncryptedCredentialStore(
        baseFile = file,
        crypto = AesGcmCredentialCrypto(alias, keys),
        encode = { it.toByteArray() },
        decode = { it.decodeToString() },
        validate = validate,
        fileOps = fileOps,
        ioDispatcher = Dispatchers.IO,
        tag = "TestCredentialStore",
    )

    private fun primary(dir: File) = File(dir, "creds.enc")
    private fun backup(dir: File) = File(dir, "creds.enc.bak")

    @Test
    fun `absent is returned only when no credential files exist`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider(initialKey = null)
        val store = newStore(primary(dir), keys)

        assertEquals(CredentialLoadResult.Absent, store.load())
        assertEquals(0, keys.createCount)
        assertEquals(0, keys.existingCalls)
        assertFalse(primary(dir).exists())
    }

    @Test
    fun `round trip writes versioned envelope with owner-only permissions and rotates backup`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val store = newStore(primary(dir), keys)

        store.save("first")
        val loadedFirst = store.load() as CredentialLoadResult.Loaded
        assertEquals("first", loadedFirst.state)
        assertFalse(loadedFirst.legacyFormat)
        assertNull(loadedFirst.recoveredFrom)

        val primaryBytes = primary(dir).readBytes()
        assertArrayEquals(
            CredentialEnvelope.MAGIC,
            primaryBytes.copyOfRange(0, CredentialEnvelope.MAGIC_SIZE),
        )
        assertEquals(CredentialEnvelope.VERSION, primaryBytes[CredentialEnvelope.MAGIC_SIZE].toInt())
        try {
            val permissions = Files.getPosixFilePermissions(primary(dir).toPath())
            assertEquals(
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                permissions,
            )
        } catch (_: UnsupportedOperationException) {
            // Non-POSIX test file system; the app-private no-backup directory is still owner-only.
        }

        store.save("second")
        assertEquals("second", (store.load() as CredentialLoadResult.Loaded).state)
        assertTrue(backup(dir).exists())
        assertFalse(File(dir, "creds.enc.new").exists())
        assertFalse(File(dir, "creds.enc.bak.new").exists())
    }

    @Test
    fun `legacy format is readable without key creation and migrates on next save`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val legacy = legacyEncrypt("legacy".toByteArray(), keys.key!!)
        primary(dir).writeBytes(legacy)
        val store = newStore(primary(dir), keys)

        val loaded = store.load() as CredentialLoadResult.Loaded
        assertEquals("legacy", loaded.state)
        assertTrue(loaded.legacyFormat)
        assertEquals(0, keys.createCount)

        store.save("migrated")
        val newBytes = primary(dir).readBytes()
        assertArrayEquals(
            CredentialEnvelope.MAGIC,
            newBytes.copyOfRange(0, CredentialEnvelope.MAGIC_SIZE),
        )
        val migrated = store.load() as CredentialLoadResult.Loaded
        assertEquals("migrated", migrated.state)
        assertFalse(migrated.legacyFormat)
    }

    @Test
    fun `read does not create a key when the existing key is unavailable`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val store = newStore(primary(dir), keys)
        store.save("secret-state")
        val originalBytes = primary(dir).readBytes()

        keys.key = null
        keys.createCount = 0
        val result = store.load()

        assertTrue(result is CredentialLoadResult.Unreadable)
        assertEquals(CredentialFailure.KEY_UNAVAILABLE, (result as CredentialLoadResult.Unreadable).failure)
        assertEquals(0, keys.createCount)
        assertArrayEquals(originalBytes, primary(dir).readBytes())
        assertTrue(dir.listFiles().orEmpty().none { it.name.contains(".corrupt-") })
    }

    @Test
    fun `replaceAfterUnreadable quarantines old ciphertext then writes with a new key`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val store = newStore(primary(dir), keys)
        store.save("secret-state")
        keys.key = null
        keys.createCount = 0

        store.replaceAfterUnreadable("fresh-login")

        assertEquals(1, keys.createCount)
        val loaded = store.load() as CredentialLoadResult.Loaded
        assertEquals("fresh-login", loaded.state)
        val quarantined = dir.listFiles().orEmpty().filter { it.name.startsWith("creds.enc.corrupt-") }
        assertEquals(1, quarantined.size)
        assertTrue(quarantined.single().length() > 0)
    }

    @Test
    fun `corrupt primary recovers from backup and quarantines original`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val store = newStore(primary(dir), keys)
        store.save("v1")
        store.save("v2")
        val corruptBytes = primary(dir).readBytes().also {
            it[it.size / 2] = (it[it.size / 2].toInt() xor 0x55).toByte()
        }
        primary(dir).writeBytes(corruptBytes)

        val recovered = store.load() as CredentialLoadResult.Loaded
        assertEquals("v1", recovered.state)
        assertEquals(CredentialRecoverySource.BACKUP, recovered.recoveredFrom)
        val quarantinedPath = requireNotNull(recovered.quarantinedPath)
        assertTrue(File(quarantinedPath).exists())
        assertArrayEquals(corruptBytes, File(quarantinedPath).readBytes())
        assertTrue(backup(dir).exists())
        // The primary was restored atomically and now loads normally.
        val reloaded = store.load() as CredentialLoadResult.Loaded
        assertEquals("v1", reloaded.state)
        assertNull(reloaded.recoveredFrom)
    }

    @Test
    fun `corrupt primary without backup is unreadable and preserved`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val store = newStore(primary(dir), keys)
        store.save("only")
        val corruptBytes = primary(dir).readBytes().copyOf(10)
        primary(dir).writeBytes(corruptBytes)
        keys.createCount = 0

        val result = store.load()

        assertTrue(result is CredentialLoadResult.Unreadable)
        val unreadable = result as CredentialLoadResult.Unreadable
        assertEquals(CredentialFailure.CORRUPT, unreadable.failure)
        assertArrayEquals(corruptBytes, primary(dir).readBytes())
        val quarantinedPath = requireNotNull(unreadable.quarantinedPath)
        assertTrue(File(quarantinedPath).exists())
        assertEquals(0, keys.createCount)
    }

    @Test
    fun `validation failure is classified as corrupt rather than empty`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val crypto = AesGcmCredentialCrypto("test_alias", keys)
        primary(dir).writeBytes(crypto.encrypt("invalid".toByteArray()))
        val store = newStore(primary(dir), keys, validate = { require(it != "invalid") })

        val result = store.load() as CredentialLoadResult.Unreadable
        assertEquals(CredentialFailure.CORRUPT, result.failure)
    }

    @Test
    fun `valid legacy tmp recovers when primary and backup are missing`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val store = newStore(primary(dir), keys)
        File(dir, "creds.enc.tmp").writeBytes(legacyEncrypt("from-tmp".toByteArray(), keys.key!!))

        val recovered = store.load() as CredentialLoadResult.Loaded
        assertEquals("from-tmp", recovered.state)
        assertEquals(CredentialRecoverySource.LEGACY_TMP, recovered.recoveredFrom)
        assertTrue(recovered.legacyFormat)
        assertTrue(primary(dir).exists())
        assertEquals("from-tmp", (store.load() as CredentialLoadResult.Loaded).state)
    }

    @Test
    fun `corrupt legacy tmp is unreadable not absent`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val store = newStore(primary(dir), keys)
        File(dir, "creds.enc.tmp").writeBytes(byteArrayOf(1, 2, 3))

        val result = store.load()
        assertTrue(result is CredentialLoadResult.Unreadable)
        assertEquals(CredentialFailure.CORRUPT, (result as CredentialLoadResult.Unreadable).failure)
    }

    @Test
    fun `valid staging recovers when primary is missing but is ignored when primary is valid`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val crypto = AesGcmCredentialCrypto("test_alias", keys)
        val store = newStore(primary(dir), keys)

        File(dir, "creds.enc.new").writeBytes(crypto.encrypt("staged".toByteArray()))
        val recovered = store.load() as CredentialLoadResult.Loaded
        assertEquals("staged", recovered.state)
        assertEquals(CredentialRecoverySource.STAGING, recovered.recoveredFrom)

        // A newer staging left behind by a crash must not override a committed primary.
        store.save("committed")
        File(dir, "creds.enc.new").writeBytes(crypto.encrypt("newer-uncommitted".toByteArray()))
        val loaded = store.load() as CredentialLoadResult.Loaded
        assertEquals("committed", loaded.state)
        assertNull(loaded.recoveredFrom)
    }

    @Test
    fun `unsupported envelope version is classified as unsupported format`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val crypto = AesGcmCredentialCrypto("test_alias", keys)
        val bytes = crypto.encrypt("state".toByteArray())
        bytes[CredentialEnvelope.MAGIC_SIZE] = 99
        primary(dir).writeBytes(bytes)
        val store = newStore(primary(dir), keys)

        val result = store.load() as CredentialLoadResult.Unreadable
        assertEquals(CredentialFailure.UNSUPPORTED_FORMAT, result.failure)
    }

    @Test
    fun `write failures preserve primary and backup and clean staging files`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val ops = FaultyFileOps()
        val store = newStore(primary(dir), keys, fileOps = ops)
        store.save("v1")
        store.save("v2")
        val primaryBefore = primary(dir).readBytes()
        val backupBefore = backup(dir).readBytes()

        ops.failWritesWhen = { it.name.endsWith(".new") }
        assertFailsWithCredentialWrite { store.save("v3") }
        assertArrayEquals(primaryBefore, primary(dir).readBytes())
        assertArrayEquals(backupBefore, backup(dir).readBytes())
        assertFalse(File(dir, "creds.enc.new").exists())
        assertFalse(File(dir, "creds.enc.bak.new").exists())
        assertEquals("v2", (store.load() as CredentialLoadResult.Loaded).state)

        ops.failWritesWhen = { it.name.endsWith(".bak.new") }
        assertFailsWithCredentialWrite { store.save("v3") }
        assertArrayEquals(primaryBefore, primary(dir).readBytes())
        assertArrayEquals(backupBefore, backup(dir).readBytes())
        assertFalse(File(dir, "creds.enc.new").exists())
        assertFalse(File(dir, "creds.enc.bak.new").exists())
    }

    @Test
    fun `sync failure after staging write keeps the committed primary intact`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val ops = FaultyFileOps()
        val store = newStore(primary(dir), keys, fileOps = ops)
        store.save("v1")
        val primaryBefore = primary(dir).readBytes()

        ops.afterWrite = { file ->
            if (file.name.endsWith(".new")) throw java.io.SyncFailedException("injected sync failure")
        }
        assertFailsWithCredentialWrite { store.save("v2") }

        assertArrayEquals(primaryBefore, primary(dir).readBytes())
        assertEquals("v1", (store.load() as CredentialLoadResult.Loaded).state)
        assertFalse(File(dir, "creds.enc.new").exists())
    }

    @Test
    fun `atomic replace failure preserves previous primary and backup`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val ops = FaultyFileOps()
        val store = newStore(primary(dir), keys, fileOps = ops)
        store.save("v1")
        store.save("v2")
        val primaryBefore = primary(dir).readBytes()

        // Fail only the final replacement of the primary; backup replacement succeeds.
        ops.failAtomicReplaceWhen = { _, target -> target.name == "creds.enc" }
        assertFailsWithCredentialWrite { store.save("v3") }

        assertArrayEquals(primaryBefore, primary(dir).readBytes())
        assertEquals("v2", (store.load() as CredentialLoadResult.Loaded).state)
        assertFalse(File(dir, "creds.enc.new").exists())
    }

    @Test
    fun `atomic replace falls back and restores old file on placement failure`() {
        val dir = newDir()
        val target = File(dir, "target")
        val source = File(dir, "source")
        target.writeText("old")
        source.writeText("new")

        fun fallbackMove(from: java.nio.file.Path, to: java.nio.file.Path, options: Array<StandardCopyOption>) {
            if (StandardCopyOption.ATOMIC_MOVE in options) {
                throw AtomicMoveNotSupportedException(from.toString(), to.toString(), "injected")
            }
            Files.move(from, to, *options)
        }

        atomicReplaceFile(source, target, move = ::fallbackMove)
        assertEquals("new", target.readText())
        assertFalse(source.exists())
        assertTrue(dir.listFiles().orEmpty().none { it.name.startsWith("target.old-") })

        // Failure placing the new file restores the old target and leaves the staging file.
        target.writeText("old")
        source.writeText("newer")
        val failingPlacementMove = { from: java.nio.file.Path, to: java.nio.file.Path, options: Array<StandardCopyOption> ->
            if (StandardCopyOption.ATOMIC_MOVE in options) {
                throw AtomicMoveNotSupportedException(from.toString(), to.toString(), "injected")
            }
            if (from == source.toPath() && options.isEmpty()) throw IOException("injected placement failure")
            Files.move(from, to, *options)
            Unit
        }
        try {
            atomicReplaceFile(source, target, move = failingPlacementMove)
            fail("expected IOException")
        } catch (expected: IOException) {
            // expected
        }
        assertEquals("old", target.readText())
        assertEquals("newer", source.readText())
        assertTrue(dir.listFiles().orEmpty().none { it.name.startsWith("target.old-") })
    }

    @Test
    fun `atomic replace leaves old file intact when restoration fails`() {
        val dir = newDir()
        val target = File(dir, "target")
        val source = File(dir, "source")
        target.writeText("old")
        source.writeText("new")
        val failingRestoreMove = { from: java.nio.file.Path, to: java.nio.file.Path, options: Array<StandardCopyOption> ->
            if (StandardCopyOption.ATOMIC_MOVE in options) {
                throw AtomicMoveNotSupportedException(from.toString(), to.toString(), "injected")
            }
            if (from == source.toPath() && options.isEmpty()) throw IOException("injected placement failure")
            if (from.fileName.toString().startsWith("target.old-") && options.isEmpty()) {
                throw IOException("injected restoration failure")
            }
            Files.move(from, to, *options)
            Unit
        }
        try {
            atomicReplaceFile(source, target, move = failingRestoreMove)
            fail("expected IOException")
        } catch (expected: IOException) {
            assertTrue(expected.message.orEmpty().contains("previous file preserved"))
        }
        val preserved = dir.listFiles().orEmpty().single { it.name.startsWith("target.old-") }
        assertEquals("old", preserved.readText())
        assertFalse(target.exists())
    }

    @Test
    fun `invalid nextAccountIndex or duplicate ids would be rejected by provider validators`() = runBlocking {
        // The shared store surfaces validator failures as corrupt; provider wrappers pass stronger
        // validators (blank/duplicate ids, negative rotation index).
        val dir = newDir()
        val keys = TestKeyProvider()
        val store = newStore(primary(dir), keys, validate = { require(it.length < 10) })
        val crypto = AesGcmCredentialCrypto("test_alias", keys)
        primary(dir).writeBytes(crypto.encrypt("too-long-state".toByteArray()))

        val result = store.load() as CredentialLoadResult.Unreadable
        assertEquals(CredentialFailure.CORRUPT, result.failure)
    }

    @Test
    fun `concurrent saves through separate store instances stay serialized and consistent`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val file = primary(dir)
        val storeA = newStore(file, keys)
        val storeB = newStore(file, keys)
        val states = (0 until 24).map { "state-$it" }

        states.mapIndexed { index, state ->
            val store = if (index % 2 == 0) storeA else storeB
            async(Dispatchers.Default) {
                store.save(state)
                val loaded = store.load() as CredentialLoadResult.Loaded
                assertTrue(loaded.state in states)
            }
        }.awaitAll()

        val final = storeA.load() as CredentialLoadResult.Loaded
        assertTrue(final.state in states)
        assertFalse(File(dir, "creds.enc.new").exists())
        assertFalse(File(dir, "creds.enc.bak.new").exists())
        assertTrue(dir.listFiles().orEmpty().none { it.name.contains(".old-") })
    }

    @Test
    fun `file and crypto work runs on the injected IO dispatcher`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "credential-io-thread")
        }
        val ioDispatcher = executor.asCoroutineDispatcher()
        val threads = mutableListOf<String>()
        val ops = object : CredentialFileOps by RealCredentialFileOps() {
            override fun readBytes(file: File): ByteArray {
                threads += Thread.currentThread().name
                return file.readBytes()
            }

            override fun writeAndSync(file: File, bytes: ByteArray) {
                threads += Thread.currentThread().name
                RealCredentialFileOps().writeAndSync(file, bytes)
            }
        }
        try {
            val store = EncryptedCredentialStore(
                baseFile = primary(dir),
                crypto = AesGcmCredentialCrypto("test_alias", keys),
                encode = { it.toByteArray() },
                decode = { it.decodeToString() },
                fileOps = ops,
                ioDispatcher = ioDispatcher,
                tag = "TestCredentialStore",
            )
            store.save("state")
            store.load()
        } finally {
            ioDispatcher.close()
            executor.shutdownNow()
        }

        assertTrue(threads.isNotEmpty())
        assertTrue("threads=$threads", threads.all { it.startsWith("credential-io-thread") })
    }

    private suspend fun assertFailsWithCredentialWrite(block: suspend () -> Unit) {
        try {
            block()
            fail("expected CredentialWriteException")
        } catch (e: CredentialWriteException) {
            assertNotNull(e)
        }
    }

    private class FaultyFileOps(
        private val delegate: CredentialFileOps = RealCredentialFileOps(),
    ) : CredentialFileOps {
        var failWritesWhen: (File) -> Boolean = { false }
        var afterWrite: (File) -> Unit = {}
        var failAtomicReplaceWhen: (File, File) -> Boolean = { _, _ -> false }

        override fun exists(file: File): Boolean = delegate.exists(file)
        override fun readBytes(file: File): ByteArray = delegate.readBytes(file)

        override fun writeAndSync(file: File, bytes: ByteArray) {
            if (failWritesWhen(file)) throw IOException("injected write failure for ${file.name}")
            delegate.writeAndSync(file, bytes)
            afterWrite(file)
        }

        override fun atomicReplace(source: File, target: File) {
            if (failAtomicReplaceWhen(source, target)) {
                throw IOException("injected replace failure for ${target.name}")
            }
            delegate.atomicReplace(source, target)
        }

        override fun syncDirectory(dir: File) = delegate.syncDirectory(dir)
        override fun delete(file: File): Boolean = delegate.delete(file)
    }
}
