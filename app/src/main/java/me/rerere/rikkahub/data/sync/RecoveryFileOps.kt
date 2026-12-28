package me.rerere.rikkahub.data.sync

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID

/**
 * Small, Android-free file helpers for recovery/export paths. Every operation either uses
 * NOFOLLOW semantics or operates on freshly created private paths so a symlink cannot redirect
 * recovery reads/writes/deletes outside the intended directory.
 */
internal object RecoveryFileOps {
    private const val BUFFER_SIZE = 32 * 1024

    fun existsNoFollow(file: File): Boolean =
        Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)

    fun isRegularFileNoFollow(file: File): Boolean = runCatching {
        val attrs = Files.readAttributes(
            file.toPath(),
            BasicFileAttributes::class.java,
            LinkOption.NOFOLLOW_LINKS,
        )
        !attrs.isSymbolicLink && attrs.isRegularFile
    }.getOrDefault(false)

    fun isDirectoryNoFollow(file: File): Boolean = runCatching {
        val attrs = Files.readAttributes(
            file.toPath(),
            BasicFileAttributes::class.java,
            LinkOption.NOFOLLOW_LINKS,
        )
        !attrs.isSymbolicLink && attrs.isDirectory
    }.getOrDefault(false)

    fun requireRegularFile(file: File, label: String) {
        val path = file.toPath()
        require(!Files.isSymbolicLink(path)) { "$label must not be a symbolic link" }
        require(isRegularFileNoFollow(file)) { "$label not found" }
    }

    /** Creates a unique path that is guaranteed not to exist yet (no placeholder file). */
    fun createUniqueNonExistentFile(directory: File, prefix: String, suffix: String): File {
        repeat(64) {
            val candidate = File(directory, prefix + UUID.randomUUID().toString() + suffix)
            val path = candidate.toPath()
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(path)) {
                return candidate
            }
        }
        error("Cannot allocate a unique temporary file path")
    }

    /** Atomically creates a new uniquely named directory with owner-only permissions. */
    fun createUniqueDirectory(directory: File, prefix: String): File {
        repeat(64) {
            val candidate = File(directory, prefix + UUID.randomUUID().toString().take(8))
            try {
                Files.createDirectory(candidate.toPath())
                runCatching {
                    candidate.setReadable(true, true)
                    candidate.setWritable(true, true)
                    candidate.setExecutable(true, true)
                }
                return candidate
            } catch (_: FileAlreadyExistsException) {
                // Retry with another random suffix.
            }
        }
        error("Cannot allocate a unique temporary directory")
    }

    /**
     * Copies a regular non-symlink source into a destination that must not exist yet. The
     * destination is created with CREATE_NEW (O_EXCL) so a dangling symlink cannot be followed.
     */
    fun copyFileNoFollow(source: File, destination: File, sync: Boolean = false) {
        requireRegularFile(source, "Source file")
        val destinationPath = destination.toPath()
        require(!Files.exists(destinationPath, LinkOption.NOFOLLOW_LINKS)) {
            "Destination already exists"
        }
        val readOptions: Set<OpenOption> =
            setOf(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
        val writeOptions: Set<OpenOption> =
            setOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
        val sourceChannel = Files.newByteChannel(source.toPath(), readOptions)
        sourceChannel.use { input ->
            FileChannel.open(destinationPath, writeOptions).use { output ->
                val buffer = ByteBuffer.allocate(BUFFER_SIZE)
                while (true) {
                    buffer.clear()
                    val read = input.read(buffer)
                    if (read < 0) break
                    buffer.flip()
                    while (buffer.hasRemaining()) output.write(buffer)
                }
                if (sync) output.force(true)
            }
        }
    }

    /**
     * Deletes a file or directory tree without following symlinks; symlinks inside the tree are
     * unlinked themselves and directory symlinks at the root are never traversed.
     */
    fun deleteRecursivelyNoFollow(target: File): Boolean {
        val path = target.toPath()
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return true
        return runCatching {
            if (Files.isSymbolicLink(path) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                Files.deleteIfExists(path)
            } else {
                Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        Files.deleteIfExists(file)
                        return FileVisitResult.CONTINUE
                    }

                    override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                        if (exc != null) throw exc
                        Files.deleteIfExists(dir)
                        return FileVisitResult.CONTINUE
                    }
                })
            }
            !Files.exists(path, LinkOption.NOFOLLOW_LINKS)
        }.getOrDefault(false)
    }
}
