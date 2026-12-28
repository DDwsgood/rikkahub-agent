package me.rerere.rikkahub.data.credential

import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID

internal interface CredentialFileOps {
    fun exists(file: File): Boolean
    fun listFiles(dir: File): List<File>
    fun readBytes(file: File): ByteArray
    fun writeAndSync(file: File, bytes: ByteArray)
    fun atomicReplace(source: File, target: File)
    fun syncDirectory(dir: File)
    fun delete(file: File): Boolean
}

internal open class RealCredentialFileOps : CredentialFileOps {
    override fun exists(file: File): Boolean = file.exists()

    override fun listFiles(dir: File): List<File> = dir.listFiles()?.toList().orEmpty()

    override fun readBytes(file: File): ByteArray = file.readBytes()

    override fun writeAndSync(file: File, bytes: ByteArray) {
        val parent = file.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
            throw IOException("Cannot create credential directory: ${parent.name}")
        }
        try {
            FileOutputStream(file).use { output ->
                output.write(bytes)
                output.flush()
                output.fd.sync()
            }
        } catch (e: Throwable) {
            runCatching { file.delete() }
            throw e
        }
        restrictToOwner(file)
    }

    override fun atomicReplace(source: File, target: File) {
        atomicReplaceFile(source, target)
    }

    override fun syncDirectory(dir: File) {
        syncDirectoryBestEffort(dir)
    }

    override fun delete(file: File): Boolean =
        runCatching { Files.deleteIfExists(file.toPath()) }.getOrDefault(false)
}

private fun restrictToOwner(file: File) {
    runCatching {
        Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rw-------"))
    }
}

private fun syncDirectoryBestEffort(dir: File) {
    var fd: FileDescriptor? = null
    try {
        val opened = Os.open(dir.path, OsConstants.O_RDONLY, 0)
        fd = opened
        Os.fsync(opened)
        return
    } catch (_: Throwable) {
        // Fall through to NIO; also keeps JVM unit tests (unmocked android.system.Os) working.
    } finally {
        fd?.let { opened -> runCatching { Os.close(opened) } }
    }
    try {
        FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { channel ->
            channel.force(true)
        }
    } catch (e: Exception) {
        CredentialLog.warn("CredentialFileOps", "Directory fsync unavailable (${e.javaClass.simpleName})")
    }
}

/**
 * Replaces [target] with [source] without ever intentionally leaving the previous target missing.
 *
 * Prefers an atomic move. Some file systems reject `ATOMIC_MOVE + REPLACE_EXISTING` when the target
 * exists (or do not support atomic moves at all), so the fallback moves the old target aside, places
 * the new file and restores the old file if placement fails. If restoration itself fails, the old
 * file is left intact under its temporary name and the exception reports that path.
 */
internal fun atomicReplaceFile(
    source: File,
    target: File,
    move: (Path, Path, Array<StandardCopyOption>) -> Unit = { from, to, options ->
        Files.move(from, to, *options)
    },
    delete: (Path) -> Boolean = { path ->
        runCatching { Files.deleteIfExists(path) }.getOrDefault(false)
    },
) {
    val sourcePath = source.toPath()
    val targetPath = target.toPath()
    val parent = target.parentFile ?: throw IOException("Target has no parent directory: ${target.name}")
    if (!Files.exists(sourcePath)) throw IOException("Source file does not exist: ${source.name}")

    try {
        move(
            sourcePath,
            targetPath,
            arrayOf(StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING),
        )
        return
    } catch (_: AtomicMoveNotSupportedException) {
        // Fall back to backup swap below.
    } catch (_: UnsupportedOperationException) {
        // Fall back to backup swap below.
    } catch (_: IOException) {
        // Some providers reject ATOMIC_MOVE when the target already exists; fall back.
    }

    val old = File(parent, "${target.name}.old-${UUID.randomUUID()}")
    val hadTarget = Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)
    if (hadTarget) {
        try {
            move(targetPath, old.toPath(), emptyArray())
        } catch (t: Throwable) {
            throw IOException("Could not move existing file aside while replacing ${target.name}", t)
        }
    }
    try {
        move(sourcePath, targetPath, emptyArray())
    } catch (t: Throwable) {
        if (hadTarget) {
            val restored = runCatching { move(old.toPath(), targetPath, emptyArray()) }.isSuccess
            if (!restored) {
                throw IOException(
                    "Could not replace ${target.name}; previous file preserved at ${old.name}",
                    t,
                )
            }
        }
        if (t is IOException) throw t
        throw IOException("Could not replace ${target.name}", t)
    }
    if (hadTarget) delete(old.toPath())
}
