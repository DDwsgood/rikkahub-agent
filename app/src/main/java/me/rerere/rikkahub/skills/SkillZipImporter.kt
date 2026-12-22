package me.rerere.rikkahub.skills

import android.util.Log
import me.rerere.rikkahub.data.files.SkillMetadataError
import me.rerere.rikkahub.data.files.SkillMetadataValidation
import me.rerere.rikkahub.data.files.readSkillFileBoundedNoFollow
import me.rerere.rikkahub.data.files.validateSkillMetadataContent
import me.rerere.workspace.WorkspaceSafeFiles
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.channels.Channels
import java.nio.charset.Charset
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.LinkedHashMap
import java.util.UUID
import java.util.zip.ZipInputStream

/**
 * Phase 19C — extract a `.zip` skill bundle into a destination directory under defensive
 * caps + path-traversal guards. Pure JVM (no Android Context required), so JVM unit tests
 * exercise the real extraction path without Robolectric.
 *
 * Caps:
 *  - **Entry count:** 200 maximum. Real-world skill zips are tiny (1–10 files); 200 is far
 *    beyond what any legitimate skill needs and is a hard ceiling against zip bombs.
 *  - **Total uncompressed bytes:** 20 MB. Stream-checked while extracting; abort + clean
 *    up if breached mid-stream.
 *  - **Spooled archive bytes:** 32 MB maximum while copying the caller's stream to a temp
 *    file, so an endless/oversized archive cannot fill the disk before extraction caps run.
 *
 * Path traversal: every entry name is split into validated single-segment components and
 * extracted through pinned `SecureDirectoryStream` handles from [destDir] with
 * `O_NOFOLLOW`, so pre-existing or concurrently planted symlinks are never followed.
 *
 * SKILL.md location: returned dir is the one that contains `SKILL.md` (case-insensitive in
 * the filename). Common shapes: flat zip (`SKILL.md` at root) or nested (`<name>/SKILL.md`).
 * The final SKILL.md frontmatter is validated with the same rules as
 * [me.rerere.rikkahub.data.files.scanSkillsDirectory] before success is reported.
 *
 * Failure semantics: on any error (cap breach, traversal, invalid metadata, IO), the
 * destination dir is deleted without following symlinks and a `Result.failure` is returned
 * with a typed [SkillZipError] cause.
 */
object SkillZipImporter {

    private const val TAG = "SkillZipImporter"
    private const val MAX_ENTRIES = 200
    private const val MAX_UNCOMPRESSED_BYTES = 20L * 1024 * 1024
    internal const val MAX_ARCHIVE_BYTES = 32L * 1024 * 1024
    private const val MAX_PATH_SEGMENTS = 16
    private const val COPY_BUF = 8 * 1024

    /** What zip tools on Chinese Windows write raw entry-name bytes as, without setting the
     *  UTF-8 general-purpose flag (bit 11). See [detectZipEntryNameCharset]. */
    private val GBK_CHARSET: Charset = Charset.forName("GBK")

    private class ZipTooLargeException(val limit: Long) : IOException("zip archive exceeds $limit bytes")
    private class UncompressedTooLargeException : IOException("uncompressed size cap exceeded")

    /**
     * Extract [input] into [destDir]. The destination directory MUST already exist and be
     * writable; [destDir] should be a freshly-created empty temp dir owned by the caller.
     *
     * @return success: the directory that contains `SKILL.md` (could be [destDir] itself or
     *   a single nested subdirectory). failure: a [SkillZipError] describing what went wrong.
     */
    fun extractZipToDir(
        input: InputStream,
        destDir: File,
        maxArchiveBytes: Long = MAX_ARCHIVE_BYTES,
    ): Result<File> {
        val destPath = destDir.toPath()
        if (!Files.exists(destPath, LinkOption.NOFOLLOW_LINKS) ||
            Files.isSymbolicLink(destPath) ||
            !Files.isDirectory(destPath, LinkOption.NOFOLLOW_LINKS)
        ) {
            return Result.failure(SkillZipError.IoError("destination is not an existing directory"))
        }

        // Spool the archive to a temp file first: entry names need to be read twice (once to
        // decide UTF-8 vs. GBK, see detectZipEntryNameCharset, once for the real extraction
        // below), and the caller's InputStream is single-use / not resettable. Placed next to
        // destDir rather than inside it so it never shows up in the locateSkillRoot search
        // below, and is always removed in the finally regardless of outcome. The spool copy is
        // bounded so an oversized/endless archive stream cannot fill the disk before the
        // uncompressed-size/entry caps get a chance to run.
        val spooledZip = try {
            val file = File.createTempFile("skill-import-", ".zip", destDir.parentFile ?: destDir)
            try {
                var total = 0L
                val spoolPath = file.toPath()
                if (Files.isSymbolicLink(spoolPath) || !Files.isRegularFile(spoolPath, LinkOption.NOFOLLOW_LINKS)) {
                    throw IOException("temporary spool file is not a regular file")
                }
                Files.newOutputStream(
                    spoolPath,
                    StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING,
                    LinkOption.NOFOLLOW_LINKS,
                ).use { out ->
                    val buf = ByteArray(COPY_BUF)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n == 0) continue
                        total += n
                        if (total > maxArchiveBytes) {
                            throw ZipTooLargeException(maxArchiveBytes)
                        }
                        out.write(buf, 0, n)
                    }
                }
                file
            } catch (t: Throwable) {
                runCatching { file.delete() }
                throw t
            }
        } catch (e: ZipTooLargeException) {
            cleanup(destDir)
            return Result.failure(SkillZipError.TooLarge("zip archive exceeds ${e.limit} bytes"))
        } catch (e: IOException) {
            cleanup(destDir)
            return Result.failure(SkillZipError.IoError(e.message ?: "failed to read zip"))
        } catch (e: Throwable) {
            cleanup(destDir)
            return Result.failure(SkillZipError.IoError(e.message ?: "failed to read zip"))
        }
        val entryNameCharset = runCatching { detectZipEntryNameCharset(spooledZip) }
            .getOrDefault(Charsets.UTF_8)

        var entryCount = 0
        var totalBytes = 0L
        try {
            ZipInputStream(spooledZip.inputStream(), entryNameCharset).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    entryCount++
                    if (entryCount > MAX_ENTRIES) {
                        cleanup(destDir)
                        return Result.failure(SkillZipError.TooLarge("zip exceeds $MAX_ENTRIES entries"))
                    }
                    val name = entry.name
                    val segments = parseZipEntrySegments(name)
                    if (segments == null) {
                        cleanup(destDir)
                        return Result.failure(SkillZipError.PathTraversal(name))
                    }
                    val isDirectory = entry.isDirectory || name.endsWith("/")
                    if (isDirectory) {
                        try {
                            WorkspaceSafeFiles.withPinnedDir(
                                root = destDir,
                                dirSegments = segments,
                                createMissing = true,
                            ) { _, _ -> }
                        } catch (e: Exception) {
                            cleanup(destDir)
                            return Result.failure(SkillZipError.IoError(e.message ?: "failed to create directory for $name"))
                        }
                        zis.closeEntry()
                        continue
                    }

                    val channel = try {
                        WorkspaceSafeFiles.openChannelNoFollow(
                            root = destDir,
                            dirSegments = segments.dropLast(1),
                            leaf = segments.last(),
                            openOptions = setOf(
                                StandardOpenOption.CREATE,
                                StandardOpenOption.TRUNCATE_EXISTING,
                                StandardOpenOption.WRITE,
                            ),
                            createMissingDirs = true,
                            displayPath = segments.joinToString("/"),
                        )
                    } catch (e: Exception) {
                        cleanup(destDir)
                        return Result.failure(SkillZipError.IoError(e.message ?: "failed to open $name"))
                    }
                    try {
                        channel.use { ch ->
                            Channels.newOutputStream(ch).use { out ->
                                val buf = ByteArray(COPY_BUF)
                                while (true) {
                                    val n = zis.read(buf)
                                    if (n <= 0) break
                                    totalBytes += n
                                    if (totalBytes > MAX_UNCOMPRESSED_BYTES) {
                                        throw UncompressedTooLargeException()
                                    }
                                    out.write(buf, 0, n)
                                }
                                out.flush()
                            }
                        }
                    } catch (_: UncompressedTooLargeException) {
                        cleanup(destDir)
                        return Result.failure(
                            SkillZipError.TooLarge(
                                "uncompressed size exceeds ${MAX_UNCOMPRESSED_BYTES / 1024 / 1024} MB"
                            )
                        )
                    } catch (e: Exception) {
                        cleanup(destDir)
                        return Result.failure(SkillZipError.IoError(e.message ?: "zip write failed"))
                    }
                    zis.closeEntry()
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "extractZipToDir: failed for ${destDir.absolutePath}", e)
            cleanup(destDir)
            return Result.failure(SkillZipError.IoError(e.message ?: "zip read failed"))
        } finally {
            spooledZip.delete()
        }

        // Locate SKILL.md (case-insensitive). Prefer root, then a single nested subdir.
        val skillRoot = locateSkillRoot(destDir)
        if (skillRoot == null) {
            cleanup(destDir)
            return Result.failure(SkillZipError.MissingSkillMd)
        }
        val skillMd = findSkillMdNoFollow(skillRoot)
        if (skillMd == null) {
            cleanup(destDir)
            return Result.failure(SkillZipError.MissingSkillMd)
        }
        val skillMdText = try {
            readSkillFileBoundedNoFollow(skillMd)
        } catch (e: Exception) {
            cleanup(destDir)
            return Result.failure(SkillZipError.IoError(e.message ?: "failed to read SKILL.md"))
        }
        val validation = validateSkillMetadataContent(skillMdText, skillRoot)
        val metadata = (validation as? SkillMetadataValidation.Valid)?.metadata
        if (metadata == null) {
            cleanup(destDir)
            val error = (validation as SkillMetadataValidation.Invalid).error
            return Result.failure(SkillZipError.InvalidMetadata(error))
        }
        return Result.success(skillRoot)
    }

    /**
     * Splits a zip entry name into validated path segments. `.`/duplicate slashes are
     * normalized away; empty names, absolute paths, backslashes, `..`, NUL/control bytes
     * and overly deep paths are rejected.
     */
    private fun parseZipEntrySegments(rawName: String): List<String>? {
        if (rawName.isEmpty() || rawName.contains('\u0000')) return null
        if (rawName.startsWith("/") || rawName.startsWith("\\")) return null
        if (rawName.contains('\\')) return null
        val trimmed = rawName.trimEnd('/')
        if (trimmed.isEmpty()) return null
        val rawSegments = trimmed.split('/')
        if (rawSegments.any { it == ".." }) return null
        if (rawSegments.any { segment -> segment.any { it.isISOControl() } }) return null
        val segments = rawSegments.filter { it.isNotEmpty() && it != "." }
        if (segments.isEmpty() || segments.size > MAX_PATH_SEGMENTS) return null
        return segments
    }

    private fun findSkillMdNoFollow(dir: File): File? {
        if (!Files.exists(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) return null
        if (Files.isSymbolicLink(dir.toPath()) || !Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            return null
        }
        return try {
            Files.newDirectoryStream(dir.toPath()).use { stream ->
                for (entry in stream) {
                    val name = entry.fileName.toString()
                    if (!name.equals("SKILL.md", ignoreCase = true)) continue
                    if (Files.isSymbolicLink(entry)) continue
                    if (Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                        return entry.toFile()
                    }
                }
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun locateSkillRoot(dir: File): File? {
        if (Files.isSymbolicLink(dir.toPath()) || !Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            return null
        }
        // 1. Root directly contains SKILL.md.
        if (findSkillMdNoFollow(dir) != null) return dir
        // 2. Walk all real subdirectories without following symlinks — return the first dir
        // that contains SKILL.md. Most GitHub-shaped zips nest exactly one level.
        var found: File? = null
        try {
            Files.walkFileTree(dir.toPath(), object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(d: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (d == dir.toPath()) return FileVisitResult.CONTINUE
                    if (attrs.isSymbolicLink || !attrs.isDirectory) return FileVisitResult.SKIP_SUBTREE
                    val candidate = d.toFile()
                    if (findSkillMdNoFollow(candidate) != null) {
                        found = candidate
                        return FileVisitResult.TERMINATE
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult =
                    FileVisitResult.CONTINUE
            })
        } catch (_: Exception) {
            return null
        }
        return found
    }

    /**
     * Creates a fresh, unpredictable extraction directory under pinned
     * `[cacheDir]/skill-zip-import/` without following a planted symlink at either level.
     */
    internal fun createSecureExtractDirectory(cacheDir: File): File? {
        val cachePath = cacheDir.toPath()
        if (!Files.exists(cachePath, LinkOption.NOFOLLOW_LINKS)) return null
        if (Files.isSymbolicLink(cachePath) || !Files.isDirectory(cachePath, LinkOption.NOFOLLOW_LINKS)) {
            return null
        }
        val container = "skill-zip-import"
        val created = runCatching {
            WorkspaceSafeFiles.withPinnedDirAndRoot(cacheDir, listOf(container), createMissing = true) {
                    rootSds, rootPath, containerSds, _, _ ->
                var candidateName: String? = null
                var attempts = 0
                while (candidateName == null && attempts < 100) {
                    attempts++
                    val candidate = "extract-${UUID.randomUUID().toString().replace("-", "")}"
                    try {
                        WorkspaceSafeFiles.createDirectoryInPinnedDir(
                            rootSds = rootSds,
                            rootPath = rootPath,
                            parentSds = containerSds,
                            childName = candidate,
                            failIfExists = true,
                        )
                        candidateName = candidate
                    } catch (_: java.nio.file.FileAlreadyExistsException) {
                        // Retry with a fresh name.
                    }
                }
                candidateName
            }
        }.getOrNull() ?: return null
        return File(cacheDir, "$container/$created")
    }

    /**
     * Collects all regular files under [rootDir] for a skill import without following any
     * symlink directory or file. Symlinks are rejected with [SkillZipError.PathTraversal]
     * instead of being traversed, and each file is read through pinned NOFOLLOW handles.
     */
    internal fun collectSkillFilesNoFollow(rootDir: File): Result<LinkedHashMap<String, ByteArray>> {
        val rootPath = rootDir.toPath()
        if (!Files.exists(rootPath, LinkOption.NOFOLLOW_LINKS)) {
            return Result.failure(SkillZipError.IoError("skill directory does not exist"))
        }
        if (Files.isSymbolicLink(rootPath) || !Files.isDirectory(rootPath, LinkOption.NOFOLLOW_LINKS)) {
            return Result.failure(SkillZipError.IoError("skill path is not a real directory"))
        }
        val files = LinkedHashMap<String, ByteArray>()
        var totalBytes = 0L
        var fileCount = 0
        return try {
            Files.walkFileTree(rootPath, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (dir != rootPath && (attrs.isSymbolicLink || !attrs.isDirectory)) {
                        return FileVisitResult.SKIP_SUBTREE
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    val rel = rootPath.relativize(file).toString().replace(File.separatorChar, '/')
                    if (attrs.isSymbolicLink) throw SkillZipError.PathTraversal(rel)
                    if (!attrs.isRegularFile) return FileVisitResult.CONTINUE
                    fileCount++
                    if (fileCount > MAX_ENTRIES) {
                        throw SkillZipError.TooLarge("skill contains too many files")
                    }
                    if (attrs.size() > MAX_UNCOMPRESSED_BYTES - totalBytes) {
                        throw SkillZipError.TooLarge("skill contains too many bytes")
                    }
                    val bytes = WorkspaceSafeFiles.openInputStreamNoFollow(rootDir, rel).use { it.readBytes() }
                    totalBytes += bytes.size
                    if (totalBytes > MAX_UNCOMPRESSED_BYTES) {
                        throw SkillZipError.TooLarge("skill contains too many bytes")
                    }
                    files[rel] = bytes
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                    throw exc
                }
            })
            Result.success(files)
        } catch (e: SkillZipError) {
            Result.failure(e)
        } catch (e: Exception) {
            Result.failure(SkillZipError.IoError(e.message ?: "failed to read skill files"))
        }
    }

    /**
     * Decide which charset to decode [file]'s zip entry names with (#66: zip tools on Chinese
     * Windows write raw GBK bytes without setting the UTF-8 general-purpose flag, bit 11).
     * Reads names with UTF-8 first -- correct both for ordinary UTF-8 archives and for any
     * entry with that flag set, which the JDK zip coder honours per entry regardless of the
     * charset argument here -- and retries with GBK only if a name comes back malformed. GBK
     * is not used unconditionally, because Info-ZIP on Linux commonly writes real UTF-8 names
     * *without* setting the flag either, and those would become mojibake decoded as GBK.
     * "Malformed" is checked three ways, because the JDK zip coder's behavior for an invalid
     * name has varied across versions and code paths: it may substitute U+FFFD, throw
     * [IllegalArgumentException], or -- confirmed empirically by the GBK fixture test on the
     * JDK this project builds with -- throw [java.util.zip.ZipException] ("invalid CEN header
     * (bad entry name or comment)"). A [java.util.zip.ZipException] here is not necessarily a
     * charset problem (it also covers genuine corruption), but that is harmless: mis-guessing
     * GBK for a truly corrupt archive just means the real pass below hits the same exception
     * again and reports the same [SkillZipError.IoError] as it did before this change.
     */
    private fun detectZipEntryNameCharset(file: File): Charset {
        val malformed = try {
            java.util.zip.ZipFile(file, Charsets.UTF_8).use { zf ->
                zf.entries().asSequence().any { it.name.contains('\uFFFD') }
            }
        } catch (e: IllegalArgumentException) {
            true
        } catch (e: java.util.zip.ZipException) {
            true
        }
        return if (malformed) GBK_CHARSET else Charsets.UTF_8
    }

    private fun cleanup(dir: File) {
        runCatching { WorkspaceSafeFiles.deleteRecursivelyNoFollow(dir) }
    }
}

sealed class SkillZipError(message: String) : Exception(message) {
    object MissingSkillMd : SkillZipError("zip does not contain a SKILL.md file")
    class PathTraversal(val entryName: String) : SkillZipError("entry path is unsafe: $entryName")
    class TooLarge(reason: String) : SkillZipError(reason)
    class IoError(reason: String) : SkillZipError(reason)
    class InvalidMetadata(val error: SkillMetadataError) : SkillZipError("SKILL.md metadata is invalid: $error")
}
