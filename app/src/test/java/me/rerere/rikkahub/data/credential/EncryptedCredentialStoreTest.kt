package me.rerere.rikkahub.data.credential

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import java.io.SyncFailedException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.security.KeyStoreException
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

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
        var failExistingOnce: Boolean = false
        var failExistingOnCall: Int? = null

        override fun existingKeyOrNull(): SecretKey? {
            existingCalls++
            if (failExistingOnce) {
                failExistingOnce = false
                throw KeyStoreException("injected transient key failure")
            }
            if (existingCalls == failExistingOnCall) {
                throw KeyStoreException("injected transient key failure")
            }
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
    fun `revocation survives primary loss and retires interrupted backups`() = runBlocking {
        val dir = newDir()
        val store = newStore(primary(dir))
        store.save("A,B")
        primary(dir).copyTo(File(dir, "creds.enc.tmp"))
        primary(dir).copyTo(File(dir, "creds.enc.bak.old-1"))
        store.saveRevocation("B")
        assertFalse(File(dir, "creds.enc.tmp").exists())
        assertFalse(File(dir, "creds.enc.bak.old-1").exists())
        assertTrue(primary(dir).delete())
        assertEquals("B", (store.load() as CredentialLoadResult.Loaded).state)
    }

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
        assertFalse(File(dir, "creds.enc.new").exists())
    }

    @Test
    fun `unsupported primary format is not rolled back to an older backup`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val crypto = AesGcmCredentialCrypto("test_alias", keys)
        val store = newStore(primary(dir), keys)
        store.save("v1")
        store.save("v2")
        val newer = crypto.encrypt("v3".toByteArray())
        newer[CredentialEnvelope.MAGIC_SIZE] = 99
        primary(dir).writeBytes(newer)
        val before = primary(dir).readBytes()

        val result = store.load() as CredentialLoadResult.Unreadable

        assertEquals(CredentialFailure.UNSUPPORTED_FORMAT, result.failure)
        assertNull(result.quarantinedPath)
        assertArrayEquals(before, primary(dir).readBytes())
        assertTrue(dir.listFiles().orEmpty().none { it.name.contains(".corrupt-") })
        assertTrue(backup(dir).exists())
    }

    @Test
    fun `io failure reading primary is unreadable without quarantine or rollback`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val ops = FaultyFileOps()
        val store = newStore(primary(dir), keys, fileOps = ops)
        store.save("v1")
        store.save("v2")
        val before = primary(dir).readBytes()
        ops.failReadsWhen = { it.name == "creds.enc" }

        val result = store.load() as CredentialLoadResult.Unreadable

        assertEquals(CredentialFailure.IO, result.failure)
        assertNull(result.quarantinedPath)
        assertArrayEquals(before, primary(dir).readBytes())
        assertTrue(dir.listFiles().orEmpty().none { it.name.contains(".corrupt-") })
    }

    @Test
    fun `transient key unavailability on primary does not roll back to backup`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val store = newStore(primary(dir), keys)
        store.save("v1")
        store.save("v2")
        val before = primary(dir).readBytes()
        keys.createCount = 0
        keys.failExistingOnce = true

        val result = store.load() as CredentialLoadResult.Unreadable

        assertEquals(CredentialFailure.KEY_UNAVAILABLE, result.failure)
        assertNull(result.quarantinedPath)
        assertArrayEquals(before, primary(dir).readBytes())
        assertTrue(dir.listFiles().orEmpty().none { it.name.contains(".corrupt-") })
        assertEquals(0, keys.createCount)
    }

    @Test
    fun `corrupt primary does not fall back past a newer backup that fails with io`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val crypto = AesGcmCredentialCrypto("test_alias", keys)
        val ops = FaultyFileOps()
        val store = newStore(primary(dir), keys, fileOps = ops)
        store.save("v1")
        store.save("v2")
        val backupBefore = backup(dir).readBytes()
        val tmp = File(dir, "creds.enc.tmp").apply {
            writeBytes(crypto.encrypt("older-tmp".toByteArray()))
            setLastModified(backup(dir).lastModified() - 10_000)
        }
        val corrupt = primary(dir).readBytes().copyOf(10)
        primary(dir).writeBytes(corrupt)
        ops.failReadsWhen = { it.name == "creds.enc.bak" }

        val result = store.load() as CredentialLoadResult.Unreadable

        assertEquals(CredentialFailure.IO, result.failure)
        assertNotNull(result.quarantinedPath)
        assertArrayEquals(corrupt, primary(dir).readBytes())
        assertArrayEquals(backupBefore, backup(dir).readBytes())
        assertTrue(tmp.exists())
        assertEquals("older-tmp", crypto.decrypt(tmp.readBytes()).plaintext.decodeToString())
    }

    @Test
    fun `corrupt primary does not fall back past a newer backup on transient key failure`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val crypto = AesGcmCredentialCrypto("test_alias", keys)
        val store = newStore(primary(dir), keys)
        store.save("v1")
        store.save("v2")
        val backupBefore = backup(dir).readBytes()
        val tmp = File(dir, "creds.enc.tmp").apply {
            writeBytes(crypto.encrypt("older-tmp".toByteArray()))
            setLastModified(backup(dir).lastModified() - 10_000)
        }
        val corrupt = primary(dir).readBytes().copyOf(10)
        primary(dir).writeBytes(corrupt)
        keys.createCount = 0
        keys.failExistingOnce = true

        val result = store.load() as CredentialLoadResult.Unreadable

        assertEquals(CredentialFailure.KEY_UNAVAILABLE, result.failure)
        assertNotNull(result.quarantinedPath)
        assertArrayEquals(corrupt, primary(dir).readBytes())
        assertArrayEquals(backupBefore, backup(dir).readBytes())
        assertTrue(tmp.exists())
        assertEquals(0, keys.createCount)
    }

    @Test
    fun `corrupt primary does not fall back past a newer backup in unsupported format`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val crypto = AesGcmCredentialCrypto("test_alias", keys)
        val store = newStore(primary(dir), keys)
        store.save("v1")
        store.save("v2")
        val unsupported = backup(dir).readBytes().copyOf().also {
            it[CredentialEnvelope.MAGIC_SIZE] = 99
        }
        backup(dir).writeBytes(unsupported)
        val tmp = File(dir, "creds.enc.tmp").apply {
            writeBytes(crypto.encrypt("older-tmp".toByteArray()))
            setLastModified(backup(dir).lastModified() - 10_000)
        }
        val corrupt = primary(dir).readBytes().copyOf(10)
        primary(dir).writeBytes(corrupt)

        val result = store.load() as CredentialLoadResult.Unreadable

        assertEquals(CredentialFailure.UNSUPPORTED_FORMAT, result.failure)
        assertNotNull(result.quarantinedPath)
        assertArrayEquals(corrupt, primary(dir).readBytes())
        assertArrayEquals(unsupported, backup(dir).readBytes())
        assertTrue(tmp.exists())
    }

    @Test
    fun `corrupt newer backup candidate is skipped in favor of older valid tmp`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val crypto = AesGcmCredentialCrypto("test_alias", keys)
        val store = newStore(primary(dir), keys)
        store.save("v1")
        store.save("v2")
        backup(dir).writeBytes(byteArrayOf(1, 2, 3))
        val tmp = File(dir, "creds.enc.tmp").apply {
            writeBytes(crypto.encrypt("from-older-tmp".toByteArray()))
            setLastModified(backup(dir).lastModified() - 10_000)
        }
        primary(dir).writeBytes(primary(dir).readBytes().copyOf(10))

        val recovered = store.load() as CredentialLoadResult.Loaded

        assertEquals("from-older-tmp", recovered.state)
        assertEquals(CredentialRecoverySource.LEGACY_TMP, recovered.recoveredFrom)
        assertFalse(tmp.exists())
    }

    @Test
    fun `newer staging wins over rotated backup and is consumed after recovery`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val crypto = AesGcmCredentialCrypto("test_alias", keys)
        val store = newStore(primary(dir), keys)
        store.save("v1")
        store.save("v2")
        primary(dir).writeBytes(primary(dir).readBytes().copyOf(10))
        val staging = File(dir, "creds.enc.new")
        staging.writeBytes(crypto.encrypt("v3".toByteArray()))
        // Rotating the backup happens after staging is written, so backup mtime may be newer.
        backup(dir).setLastModified(staging.lastModified() + 1_000)

        val recovered = store.load() as CredentialLoadResult.Loaded

        assertEquals("v3", recovered.state)
        assertEquals(CredentialRecoverySource.STAGING, recovered.recoveredFrom)
        assertFalse(staging.exists())
        assertTrue(backup(dir).exists())
        val reloaded = store.load() as CredentialLoadResult.Loaded
        assertEquals("v3", reloaded.state)
        assertNull(reloaded.recoveredFrom)
    }

    @Test
    fun `newer legacy tmp beats older backup and older tmp does not beat backup`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val crypto = AesGcmCredentialCrypto("test_alias", keys)
        val store = newStore(primary(dir), keys)
        store.save("v1")
        store.save("v2")
        val tmp = File(dir, "creds.enc.tmp")
        tmp.writeBytes(crypto.encrypt("tmp-new".toByteArray()))
        tmp.setLastModified(backup(dir).lastModified() + 5_000)
        primary(dir).writeBytes(primary(dir).readBytes().copyOf(10))

        val recovered = store.load() as CredentialLoadResult.Loaded
        assertEquals("tmp-new", recovered.state)
        assertEquals(CredentialRecoverySource.LEGACY_TMP, recovered.recoveredFrom)
        assertFalse(tmp.exists())

        // Recreate an older legacy tmp: the newer backup must win and the stale tmp is removed.
        val dir2 = newDir()
        val keys2 = TestKeyProvider()
        val crypto2 = AesGcmCredentialCrypto("test_alias", keys2)
        val store2 = newStore(primary(dir2), keys2)
        store2.save("v1")
        store2.save("v2")
        val oldTmp = File(dir2, "creds.enc.tmp")
        oldTmp.writeBytes(crypto2.encrypt("tmp-old".toByteArray()))
        oldTmp.setLastModified(1L)
        primary(dir2).writeBytes(primary(dir2).readBytes().copyOf(10))

        val fromBackup = store2.load() as CredentialLoadResult.Loaded
        assertEquals("v1", fromBackup.state)
        assertEquals(CredentialRecoverySource.BACKUP, fromBackup.recoveredFrom)
        assertFalse(oldTmp.exists())
    }

    @Test
    fun `stale staging tmp and recover files are cleaned when primary is valid`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val crypto = AesGcmCredentialCrypto("test_alias", keys)
        val store = newStore(primary(dir), keys)
        store.save("v1")
        val staging = File(dir, "creds.enc.new").apply {
            writeBytes(crypto.encrypt("stale".toByteArray()))
        }
        val tmp = File(dir, "creds.enc.tmp").apply {
            writeBytes(crypto.encrypt("legacy-stale".toByteArray()))
        }
        val recover = File(dir, "creds.enc.recover").apply {
            writeBytes(crypto.encrypt("recover-stale".toByteArray()))
        }

        val loaded = store.load() as CredentialLoadResult.Loaded

        assertEquals("v1", loaded.state)
        assertFalse(staging.exists())
        assertFalse(tmp.exists())
        assertFalse(recover.exists())
        // Corrupting the primary later must not resurrect the removed stale candidates.
        primary(dir).writeBytes(primary(dir).readBytes().copyOf(10))
        val unreadable = store.load() as CredentialLoadResult.Unreadable
        assertEquals(CredentialFailure.CORRUPT, unreadable.failure)
    }

    @Test
    fun `orphan old primary files are recovered and cleaned`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val crypto = AesGcmCredentialCrypto("test_alias", keys)
        val store = newStore(primary(dir), keys)
        store.save("v1")
        val oldBytes = primary(dir).readBytes()
        primary(dir).delete()
        val old = File(dir, "creds.enc.old-1111").apply { writeBytes(oldBytes) }
        File(dir, "creds.enc.new").writeBytes(crypto.encrypt("v2".toByteArray()))

        val recovered = store.load() as CredentialLoadResult.Loaded
        assertEquals("v2", recovered.state)
        assertEquals(CredentialRecoverySource.STAGING, recovered.recoveredFrom)
        assertFalse(old.exists())
        assertFalse(File(dir, "creds.enc.new").exists())
        assertTrue(primary(dir).exists())

        // Only an orphan `.old-*` file remains after a fallback replacement crash.
        val dir2 = newDir()
        val keys2 = TestKeyProvider()
        val store2 = newStore(primary(dir2), keys2)
        store2.save("only")
        val onlyBytes = primary(dir2).readBytes()
        primary(dir2).delete()
        val orphan = File(dir2, "creds.enc.old-2222").apply { writeBytes(onlyBytes) }

        val restored = store2.load() as CredentialLoadResult.Loaded
        assertEquals("only", restored.state)
        assertEquals(CredentialRecoverySource.PRIMARY_OLD, restored.recoveredFrom)
        assertFalse(orphan.exists())
        assertTrue(primary(dir2).exists())
    }

    @Test
    fun `orphan old backup is recovered and promoted back to backup`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val crypto = AesGcmCredentialCrypto("test_alias", keys)
        val store = newStore(primary(dir), keys)
        store.save("v1")
        store.save("v2")
        val backupOld = File(dir, "creds.enc.bak.old-3333")
        backup(dir).copyTo(backupOld)
        backup(dir).delete()
        primary(dir).writeBytes(byteArrayOf(1, 2, 3))

        val recovered = store.load() as CredentialLoadResult.Loaded

        assertEquals("v1", recovered.state)
        assertEquals(CredentialRecoverySource.BACKUP_OLD, recovered.recoveredFrom)
        assertFalse(backupOld.exists())
        assertTrue(backup(dir).exists())
        assertEquals("v1", crypto.decrypt(backup(dir).readBytes()).plaintext.decodeToString())
        assertEquals("v1", (store.load() as CredentialLoadResult.Loaded).state)
    }

    @Test
    fun `valid backup staging recovers missing primary and is promoted to backup`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val crypto = AesGcmCredentialCrypto("test_alias", keys)
        val store = newStore(primary(dir), keys)
        val candidate = File(dir, "creds.enc.bak.new").apply {
            writeBytes(crypto.encrypt("from-bak-new".toByteArray()))
        }

        val recovered = store.load() as CredentialLoadResult.Loaded

        assertEquals("from-bak-new", recovered.state)
        assertEquals(CredentialRecoverySource.BACKUP_STAGING, recovered.recoveredFrom)
        assertTrue(primary(dir).exists())
        assertTrue(backup(dir).exists())
        assertEquals(
            "from-bak-new",
            crypto.decrypt(backup(dir).readBytes()).plaintext.decodeToString(),
        )
        assertFalse(candidate.exists())
        assertEquals("from-bak-new", (store.load() as CredentialLoadResult.Loaded).state)
    }

    @Test
    fun `valid backup is not overwritten by an older backup variant`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val crypto = AesGcmCredentialCrypto("test_alias", keys)
        val store = newStore(primary(dir), keys)
        store.save("v1")
        store.save("v2")
        store.save("v3")
        val backupBefore = backup(dir).readBytes()
        val old = File(dir, "creds.enc.bak.old-1111").apply {
            writeBytes(crypto.encrypt("v1".toByteArray()))
            setLastModified(backup(dir).lastModified() - 10_000)
        }

        val loaded = store.load() as CredentialLoadResult.Loaded

        assertEquals("v3", loaded.state)
        assertArrayEquals(backupBefore, backup(dir).readBytes())
        assertEquals("v2", crypto.decrypt(backup(dir).readBytes()).plaintext.decodeToString())
        assertFalse(old.exists())
    }

    @Test
    fun `backup io failure leaves backup and variants untouched`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val crypto = AesGcmCredentialCrypto("test_alias", keys)
        val ops = FaultyFileOps()
        val store = newStore(primary(dir), keys, fileOps = ops)
        store.save("v1")
        store.save("v2")
        store.save("v3")
        val backupBefore = backup(dir).readBytes()
        val old = File(dir, "creds.enc.bak.old-2222").apply {
            writeBytes(crypto.encrypt("v1".toByteArray()))
            setLastModified(backup(dir).lastModified() - 10_000)
        }
        val oldBefore = old.readBytes()
        val staging = File(dir, "creds.enc.bak.new").apply {
            writeBytes(crypto.encrypt("v4".toByteArray()))
            setLastModified(backup(dir).lastModified() + 10_000)
        }
        val stagingBefore = staging.readBytes()
        ops.failReadsWhen = { it.name == "creds.enc.bak" }

        val loaded = store.load() as CredentialLoadResult.Loaded

        assertEquals("v3", loaded.state)
        assertArrayEquals(backupBefore, backup(dir).readBytes())
        assertTrue(old.exists())
        assertArrayEquals(oldBefore, old.readBytes())
        assertTrue(staging.exists())
        assertArrayEquals(stagingBefore, staging.readBytes())
    }

    @Test
    fun `backup transient key failure leaves backup and variants untouched`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val crypto = AesGcmCredentialCrypto("test_alias", keys)
        val store = newStore(primary(dir), keys)
        store.save("v1")
        store.save("v2")
        store.save("v3")
        val backupBefore = backup(dir).readBytes()
        val old = File(dir, "creds.enc.bak.old-3333").apply {
            writeBytes(crypto.encrypt("v1".toByteArray()))
            setLastModified(backup(dir).lastModified() - 10_000)
        }
        val oldBefore = old.readBytes()
        // The valid primary read consumes key lookup #1; the backup read fails transiently on #2.
        keys.existingCalls = 0
        keys.failExistingOnCall = 2

        val loaded = store.load() as CredentialLoadResult.Loaded

        assertEquals("v3", loaded.state)
        assertArrayEquals(backupBefore, backup(dir).readBytes())
        assertTrue(old.exists())
        assertArrayEquals(oldBefore, old.readBytes())
    }

    @Test
    fun `unsupported backup format is preserved with its variants`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val crypto = AesGcmCredentialCrypto("test_alias", keys)
        val store = newStore(primary(dir), keys)
        store.save("v1")
        store.save("v2")
        store.save("v3")
        val unsupported = backup(dir).readBytes().copyOf().also {
            it[CredentialEnvelope.MAGIC_SIZE] = 99
        }
        backup(dir).writeBytes(unsupported)
        val old = File(dir, "creds.enc.bak.old-4444").apply {
            writeBytes(crypto.encrypt("v1".toByteArray()))
            setLastModified(backup(dir).lastModified() - 10_000)
        }
        val oldBefore = old.readBytes()

        val loaded = store.load() as CredentialLoadResult.Loaded

        assertEquals("v3", loaded.state)
        assertArrayEquals(unsupported, backup(dir).readBytes())
        assertTrue(old.exists())
        assertArrayEquals(oldBefore, old.readBytes())
    }

    @Test
    fun `variant read failure preserves the only backup candidate`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val crypto = AesGcmCredentialCrypto("test_alias", keys)
        val ops = FaultyFileOps()
        val store = newStore(primary(dir), keys, fileOps = ops)
        store.save("v1")
        val candidate = File(dir, "creds.enc.bak.new").apply {
            writeBytes(crypto.encrypt("v2".toByteArray()))
        }
        val candidateBefore = candidate.readBytes()
        ops.failReadsWhen = { it.name == "creds.enc.bak.new" }

        val loaded = store.load() as CredentialLoadResult.Loaded

        assertEquals("v1", loaded.state)
        assertTrue(candidate.exists())
        assertArrayEquals(candidateBefore, candidate.readBytes())
        assertFalse(backup(dir).exists())
    }

    @Test
    fun `newer valid backup staging is promoted over backup and then cleaned`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val crypto = AesGcmCredentialCrypto("test_alias", keys)
        val store = newStore(primary(dir), keys)
        store.save("v1")
        store.save("v2")
        store.save("v3")
        val staging = File(dir, "creds.enc.bak.new").apply {
            writeBytes(crypto.encrypt("v3".toByteArray()))
            setLastModified(backup(dir).lastModified() + 10_000)
        }

        val loaded = store.load() as CredentialLoadResult.Loaded

        assertEquals("v3", loaded.state)
        assertEquals("v3", crypto.decrypt(backup(dir).readBytes()).plaintext.decodeToString())
        assertFalse(staging.exists())
    }

    @Test
    fun `promoting older backup variant preserves mtime so newer candidate survives next load`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val crypto = AesGcmCredentialCrypto("test_alias", keys)
        val ops = FaultyFileOps()
        val store = newStore(primary(dir), keys, fileOps = ops)
        store.save("v1")
        store.save("v2")
        store.save("v3")
        val now = System.currentTimeMillis()
        val backupMtime = now - 300_000
        val olderMtime = now - 200_000
        val newerMtime = now - 100_000
        backup(dir).setLastModified(backupMtime)
        val older = File(dir, "creds.enc.bak.old-1111").apply {
            writeBytes(crypto.encrypt("older-backup".toByteArray()))
            setLastModified(olderMtime)
        }
        val newer = File(dir, "creds.enc.bak.new").apply {
            writeBytes(crypto.encrypt("newer-backup".toByteArray()))
            setLastModified(newerMtime)
        }
        val newerBytes = newer.readBytes()
        ops.failReadsWhen = { it.name == "creds.enc.bak.new" }

        val first = store.load() as CredentialLoadResult.Loaded
        assertEquals("v3", first.state)
        assertEquals("older-backup", crypto.decrypt(backup(dir).readBytes()).plaintext.decodeToString())
        assertEquals(olderMtime, backup(dir).lastModified())
        assertTrue(newer.exists())
        assertArrayEquals(newerBytes, newer.readBytes())

        ops.failReadsWhen = { false }
        val second = store.load() as CredentialLoadResult.Loaded
        assertEquals("v3", second.state)
        assertEquals("newer-backup", crypto.decrypt(backup(dir).readBytes()).plaintext.decodeToString())
        assertEquals(newerMtime, backup(dir).lastModified())
        assertFalse(newer.exists())
        assertFalse(older.exists())
        assertTrue(dir.listFiles().orEmpty().none { it.name.contains(".old-") })

        primary(dir).writeBytes(primary(dir).readBytes().copyOf(10))
        val recovered = store.load() as CredentialLoadResult.Loaded
        assertEquals("newer-backup", recovered.state)
        assertEquals(CredentialRecoverySource.BACKUP, recovered.recoveredFrom)
    }

    @Test
    fun `missing backup promotes older variant with its mtime and preserves newer candidate for next load`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val crypto = AesGcmCredentialCrypto("test_alias", keys)
        val ops = FaultyFileOps()
        val store = newStore(primary(dir), keys, fileOps = ops)
        store.save("v1")
        store.save("v2")
        backup(dir).delete()
        val now = System.currentTimeMillis()
        val olderMtime = now - 200_000
        val newerMtime = now - 100_000
        val older = File(dir, "creds.enc.bak.old-2222").apply {
            writeBytes(crypto.encrypt("older-backup".toByteArray()))
            setLastModified(olderMtime)
        }
        val newer = File(dir, "creds.enc.bak.new").apply {
            writeBytes(crypto.encrypt("newer-backup".toByteArray()))
            setLastModified(newerMtime)
        }
        val newerBytes = newer.readBytes()
        ops.failReadsWhen = { it.name == "creds.enc.bak.new" }

        val first = store.load() as CredentialLoadResult.Loaded
        assertEquals("v2", first.state)
        assertEquals("older-backup", crypto.decrypt(backup(dir).readBytes()).plaintext.decodeToString())
        assertEquals(olderMtime, backup(dir).lastModified())
        assertTrue(newer.exists())
        assertArrayEquals(newerBytes, newer.readBytes())

        ops.failReadsWhen = { false }
        val second = store.load() as CredentialLoadResult.Loaded
        assertEquals("v2", second.state)
        assertEquals("newer-backup", crypto.decrypt(backup(dir).readBytes()).plaintext.decodeToString())
        assertEquals(newerMtime, backup(dir).lastModified())
        assertFalse(newer.exists())
        assertFalse(older.exists())
    }

    @Test
    fun `missing backup is repaired from valid backup staging and cleaned`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val crypto = AesGcmCredentialCrypto("test_alias", keys)
        val store = newStore(primary(dir), keys)
        store.save("v1")
        val candidate = File(dir, "creds.enc.bak.new").apply {
            writeBytes(crypto.encrypt("v1".toByteArray()))
        }

        val loaded = store.load() as CredentialLoadResult.Loaded

        assertEquals("v1", loaded.state)
        assertTrue(backup(dir).exists())
        assertEquals("v1", crypto.decrypt(backup(dir).readBytes()).plaintext.decodeToString())
        assertFalse(candidate.exists())
    }

    @Test
    fun `failed backup promotion keeps the valid variant and previous backup`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val crypto = AesGcmCredentialCrypto("test_alias", keys)
        val ops = FaultyFileOps()
        val store = newStore(primary(dir), keys, fileOps = ops)
        store.save("v1")
        store.save("v2")
        store.save("v3")
        val backupBefore = backup(dir).readBytes()
        val staging = File(dir, "creds.enc.bak.new").apply {
            writeBytes(crypto.encrypt("v3".toByteArray()))
            setLastModified(backup(dir).lastModified() + 10_000)
        }
        val stagingBefore = staging.readBytes()
        ops.failAtomicReplaceWhen = { _, target -> target.name == "creds.enc.bak" }

        val loaded = store.load() as CredentialLoadResult.Loaded

        assertEquals("v3", loaded.state)
        assertArrayEquals(backupBefore, backup(dir).readBytes())
        assertTrue(staging.exists())
        assertArrayEquals(stagingBefore, staging.readBytes())
        assertFalse(File(dir, "creds.enc.bak.repair").exists())
    }

    @Test
    fun `replaceAfterUnreadable with missing primary writes new state and preserves backup`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val crypto = AesGcmCredentialCrypto("test_alias", keys)
        val store = newStore(primary(dir), keys)
        store.save("v1")
        store.save("v2")
        primary(dir).delete()

        store.replaceAfterUnreadable("fresh")

        assertEquals("fresh", (store.load() as CredentialLoadResult.Loaded).state)
        assertEquals("v1", crypto.decrypt(backup(dir).readBytes()).plaintext.decodeToString())
        assertTrue(dir.listFiles().orEmpty().none { it.name.contains(".corrupt-") })
    }

    @Test
    fun `quarantine failure prevents save from overwriting unreadable primary`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val ops = FaultyFileOps()
        val store = newStore(primary(dir), keys, fileOps = ops)
        store.save("v1")
        val corrupt = primary(dir).readBytes().copyOf(10)
        primary(dir).writeBytes(corrupt)
        ops.failWritesWhen = { it.name.contains(".corrupt-") }

        val error = assertFailsWithCredentialWrite(
            "Could not preserve unreadable credentials before replacing them",
        ) { store.save("v2") }
        assertNull(error.cause)

        assertArrayEquals(corrupt, primary(dir).readBytes())
        assertFalse(File(dir, "creds.enc.new").exists())
        assertTrue(dir.listFiles().orEmpty().none { it.name.contains(".corrupt-") })
    }

    @Test
    fun `load refuses to restore when corrupt primary cannot be quarantined`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val ops = FaultyFileOps()
        val store = newStore(primary(dir), keys, fileOps = ops)
        store.save("v1")
        store.save("v2")
        val backupBefore = backup(dir).readBytes()
        val corrupt = primary(dir).readBytes().copyOf(10)
        primary(dir).writeBytes(corrupt)
        ops.failWritesWhen = { it.name.contains(".corrupt-") }

        val result = store.load() as CredentialLoadResult.Unreadable

        assertEquals(CredentialFailure.CORRUPT, result.failure)
        assertNull(result.quarantinedPath)
        assertArrayEquals(corrupt, primary(dir).readBytes())
        assertArrayEquals(backupBefore, backup(dir).readBytes())
        assertTrue(dir.listFiles().orEmpty().none { it.name.contains(".corrupt-") })
    }

    @Test
    fun `replaceAfterUnreadable fails closed when primary cannot be preserved`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val ops = FaultyFileOps()
        val store = newStore(primary(dir), keys, fileOps = ops)
        store.save("v1")
        val original = primary(dir).readBytes()

        ops.failReadsWhen = { it.name == "creds.enc" }
        val readFailure = assertFailsWithCredentialWrite(
            "Could not read unreadable credentials before replacing them",
        ) { store.replaceAfterUnreadable("fresh") }
        assertTrue(readFailure.cause is IOException)
        assertEquals("injected read failure for creds.enc", readFailure.cause?.message)
        assertArrayEquals(original, primary(dir).readBytes())

        ops.failReadsWhen = { false }
        ops.failWritesWhen = { it.name.contains(".corrupt-") }
        val quarantineFailure = assertFailsWithCredentialWrite(
            "Could not preserve unreadable credentials before replacing them",
        ) { store.replaceAfterUnreadable("fresh") }
        assertNull(quarantineFailure.cause)
        assertArrayEquals(original, primary(dir).readBytes())
        assertFalse(File(dir, "creds.enc.new").exists())
    }

    @Test
    fun `quarantine copies are deduplicated and capped`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val store = newStore(primary(dir), keys)
        store.save("initial")
        primary(dir).writeBytes(primary(dir).readBytes().copyOf(10))

        val first = store.load() as CredentialLoadResult.Unreadable
        val firstPath = requireNotNull(first.quarantinedPath)
        assertTrue(File(firstPath).exists())
        store.load() as CredentialLoadResult.Unreadable
        assertEquals(1, dir.listFiles().orEmpty().count { it.name.startsWith("creds.enc.corrupt-") })

        repeat(5) { index ->
            primary(dir).writeBytes(ByteArray(20 + index) { ((it * 31 + index) and 0xFF).toByte() })
            store.load() as CredentialLoadResult.Unreadable
        }
        val quarantines = dir.listFiles().orEmpty().filter { it.name.startsWith("creds.enc.corrupt-") }
        assertEquals("quarantines=${quarantines.map { it.name }}", 3, quarantines.size)
    }

    @Test
    fun `primary restore failure keeps candidates intact and reports unreadable`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val ops = FaultyFileOps()
        val store = newStore(primary(dir), keys, fileOps = ops)
        store.save("v1")
        store.save("v2")
        val corrupt = primary(dir).readBytes().copyOf(10)
        primary(dir).writeBytes(corrupt)
        ops.failAtomicReplaceWhen = { _, target -> target.name == "creds.enc" }

        val result = store.load() as CredentialLoadResult.Unreadable

        assertEquals(CredentialFailure.CORRUPT, result.failure)
        assertNotNull(result.quarantinedPath)
        assertArrayEquals(corrupt, primary(dir).readBytes())
        assertTrue(backup(dir).exists())
    }

    @Test
    fun `cancellation during an in-flight save still commits the durable write`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val ops = FaultyFileOps()
        val store = newStore(primary(dir), keys, fileOps = ops)
        store.save("v1")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        ops.afterWrite = { file ->
            if (file.name == "creds.enc.new") {
                entered.countDown()
                assertTrue(release.await(5, TimeUnit.SECONDS))
            }
        }
        val completedNormally = AtomicBoolean(false)
        val job = launch(Dispatchers.Default) {
            store.save("v2")
            completedNormally.set(true)
        }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        job.cancel()
        release.countDown()
        job.join()

        assertTrue(completedNormally.get())
        assertEquals("v2", (store.load() as CredentialLoadResult.Loaded).state)
        assertFalse(File(dir, "creds.enc.new").exists())
    }

    @Test
    fun `cancelled save does not write and propagates cancellation`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val store = newStore(primary(dir), keys)
        store.save("v1")
        val primaryBefore = primary(dir).readBytes()

        val error = runPreCancelled { store.save("v2") }

        assertTrue("error=$error", error is CancellationException)
        assertArrayEquals(primaryBefore, primary(dir).readBytes())
        assertFalse(File(dir, "creds.enc.new").exists())
    }

    @Test
    fun `cancelled replaceAfterUnreadable does not quarantine or write`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val store = newStore(primary(dir), keys)
        store.save("v1")
        val corrupt = primary(dir).readBytes().copyOf(10)
        primary(dir).writeBytes(corrupt)

        val error = runPreCancelled { store.replaceAfterUnreadable("v2") }

        assertTrue("error=$error", error is CancellationException)
        assertArrayEquals(corrupt, primary(dir).readBytes())
        assertFalse(File(dir, "creds.enc.new").exists())
        assertTrue(dir.listFiles().orEmpty().none { it.name.contains(".corrupt-") })
    }

    @Test
    fun `cancellation while waiting for store lock does not write`() = runBlocking {
        val dir = newDir()
        val keys = TestKeyProvider()
        val ops = FaultyFileOps()
        val storeA = newStore(primary(dir), keys, fileOps = ops)
        val storeB = newStore(primary(dir), keys, fileOps = ops)
        storeA.save("v1")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        ops.afterWrite = { file ->
            if (file.name == "creds.enc.new") {
                entered.countDown()
                assertTrue(release.await(5, TimeUnit.SECONDS))
            }
        }
        val first = launch(Dispatchers.Default) { storeA.save("v2") }
        assertTrue(entered.await(5, TimeUnit.SECONDS))

        val caught = AtomicReference<Throwable?>(null)
        // UNDISPATCHED runs storeB.save until its first suspension point. storeA holds the
        // shared per-file mutex, so that suspension must be inside the mutex wait.
        val second = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                storeB.save("v3")
            } catch (t: Throwable) {
                caught.set(t)
            }
        }
        assertTrue("second save must be suspended waiting for the store lock", !second.isCompleted)
        assertNull("second save must not fail before cancellation", caught.get())
        second.cancel()
        withTimeout(5_000) { second.join() }
        release.countDown()
        first.join()
        ops.afterWrite = {}

        assertTrue("caught=${caught.get()}", caught.get() is CancellationException)
        assertEquals("v2", (storeA.load() as CredentialLoadResult.Loaded).state)
        assertFalse(File(dir, "creds.enc.new").exists())

        // Cancelling a waiter must leave the shared per-file lock usable.
        storeB.save("v3-after-release")
        assertEquals("v3-after-release", (storeA.load() as CredentialLoadResult.Loaded).state)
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
        val stagingFailure = assertFailsWithCredentialWrite("Failed to persist credentials") {
            store.save("v3")
        }
        assertTrue(stagingFailure.cause is IOException)
        assertEquals("injected write failure for creds.enc.new", stagingFailure.cause?.message)
        assertArrayEquals(primaryBefore, primary(dir).readBytes())
        assertArrayEquals(backupBefore, backup(dir).readBytes())
        assertFalse(File(dir, "creds.enc.new").exists())
        assertFalse(File(dir, "creds.enc.bak.new").exists())
        assertEquals("v2", (store.load() as CredentialLoadResult.Loaded).state)

        ops.failWritesWhen = { it.name.endsWith(".bak.new") }
        val backupStagingFailure = assertFailsWithCredentialWrite("Failed to persist credentials") {
            store.save("v3")
        }
        assertTrue(backupStagingFailure.cause is IOException)
        assertEquals("injected write failure for creds.enc.bak.new", backupStagingFailure.cause?.message)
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
            if (file.name.endsWith(".new")) throw SyncFailedException("injected sync failure")
        }
        val syncFailure = assertFailsWithCredentialWrite("Failed to persist credentials") {
            store.save("v2")
        }
        assertTrue(syncFailure.cause is SyncFailedException)
        assertEquals("injected sync failure", syncFailure.cause?.message)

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
        val replaceFailure = assertFailsWithCredentialWrite("Failed to persist credentials") {
            store.save("v3")
        }
        assertTrue(replaceFailure.cause is IOException)
        assertEquals("injected replace failure for creds.enc", replaceFailure.cause?.message)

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
    fun `custom validator rejection is classified as corrupt`() = runBlocking {
        // The shared store surfaces any validator rejection as corrupt. Real Codex/Gemini/Grok
        // validator rules (blank/duplicate ids, negative rotation index) are tested in each
        // provider's account test suite.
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

    private suspend fun assertFailsWithCredentialWrite(
        expectedMessage: String,
        block: suspend () -> Unit,
    ): CredentialWriteException {
        try {
            block()
            throw AssertionError("expected CredentialWriteException")
        } catch (e: CredentialWriteException) {
            assertEquals(expectedMessage, e.message)
            // kotlinx.coroutines debug stack-trace recovery may copy the exception at the
            // withContext(NonCancellable + ioDispatcher) boundary and attach the original as its
            // cause. Unwrap those same-message recovery copies so callers can assert the real
            // persistence cause (IOException/SyncFailedException/null) of the production throw.
            var original = e
            while (true) {
                val cause = original.cause
                if (cause is CredentialWriteException && cause.message == original.message) {
                    original = cause
                } else {
                    break
                }
            }
            assertEquals(expectedMessage, original.message)
            return original
        }
    }

    private suspend fun runPreCancelled(block: suspend () -> Unit): Throwable? = coroutineScope {
        val suspended = CountDownLatch(1)
        val continuationRef = AtomicReference<Continuation<Unit>?>(null)
        val caught = AtomicReference<Throwable?>(null)
        val job = launch(Dispatchers.Default) {
            suspendCoroutine<Unit> { continuation ->
                continuationRef.set(continuation)
                suspended.countDown()
            }
            try {
                block()
            } catch (t: Throwable) {
                caught.set(t)
            }
        }
        assertTrue(suspended.await(5, TimeUnit.SECONDS))
        job.cancel()
        continuationRef.get()!!.resume(Unit)
        job.join()
        caught.get()
    }

    private class FaultyFileOps(
        private val delegate: CredentialFileOps = RealCredentialFileOps(),
    ) : CredentialFileOps {
        var failWritesWhen: (File) -> Boolean = { false }
        var failReadsWhen: (File) -> Boolean = { false }
        var afterWrite: (File) -> Unit = {}
        var failAtomicReplaceWhen: (File, File) -> Boolean = { _, _ -> false }

        override fun exists(file: File): Boolean = delegate.exists(file)
        override fun listFiles(dir: File): List<File> = delegate.listFiles(dir)

        override fun readBytes(file: File): ByteArray {
            if (failReadsWhen(file)) throw IOException("injected read failure for ${file.name}")
            return delegate.readBytes(file)
        }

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
