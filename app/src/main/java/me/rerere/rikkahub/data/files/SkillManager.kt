package me.rerere.rikkahub.data.files

import android.content.Context
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.workspace.WorkspaceSafeFiles

private const val SKILL_STAGING_PREFIX = ".rk_skill_tmp_"

class SkillManager(
    private val context: Context,
    private val settingsStore: SettingsStore,
) {
    companion object {
        private const val TAG = "SkillManager"

        /**
         * Upper bound on the size of a skill file we will read whole into memory and
         * cache. Skill bodies are prose/markdown meant to be inlined into the prompt;
         * a multi-megabyte file is either a mistake or an attempt to blow up the
         * context window / cache. Reads above this cap are refused (see [readCached]
         * and the `use_skill` read paths in SkillsTools) rather than silently loaded.
         */
        const val MAX_SKILL_FILE_BYTES: Long = 512L * 1024L

        /** Maximum real skill directories scanned from the skills root. */
        const val MAX_SKILL_DIRECTORIES = 500

        /** Maximum directory entries inspected while listing the skills root. */
        const val MAX_SKILL_DIRECTORY_ENTRIES = 2_000

        /** Bounds for recursive skill-tree hashing (used by bundled-skill seeding). */
        const val MAX_SKILL_TREE_DEPTH = 8
        const val MAX_SKILL_TREE_FILES = 500
        const val MAX_SKILL_TREE_BYTES: Long = 16L * 1024 * 1024
    }

    /** Thrown by [readCached] when a skill file exceeds [MAX_SKILL_FILE_BYTES]. */
    class SkillFileTooLargeException(val lengthBytes: Long) :
        java.io.IOException("Skill file is $lengthBytes bytes, over the ${MAX_SKILL_FILE_BYTES}-byte cap")

    fun getSkillsDir(): File {
        val dir = context.filesDir.resolve(FileFolders.SKILLS)
        val path = dir.toPath()
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            runCatching {
                val parent = dir.parentFile
                if (parent != null && !parent.exists()) parent.mkdirs()
                Files.createDirectory(path)
            }
        }
        return dir
    }

    fun listSkills(): List<SkillMetadata> = scanSkills().skills

    private fun scanSkills(): SkillScan = scanSkillsDirectoryDetailed(
        skillsDir = getSkillsDir(),
        onError = { file, error -> Log.w(TAG, "listSkills: Failed to parse ${file.absolutePath}", error) },
    )

    fun readSkillBody(skillName: String): String? {
        val skillDir = resolveSkillDir(skillName) ?: return null
        val skillFile = skillDir.resolve("SKILL.md")
        if (!isRegularFileNoFollow(skillFile)) return null
        return SkillFrontmatterParser.extractBody(readCached(skillFile))
    }

    fun readSkillContent(skillName: String): String? {
        val skillDir = resolveSkillDir(skillName) ?: return null
        val skillFile = skillDir.resolve("SKILL.md")
        if (!isRegularFileNoFollow(skillFile)) return null
        return readCached(skillFile)
    }

    /**
     * Phase 16 audit fix — read-only accessor backing the `skill_get_content` LLM tool.
     *
     * Returns the parsed frontmatter (name / description / format / source label) plus the
     * markdown body and an optional args schema, or null when [skillName] does not resolve
     * to a skill directory with a readable SKILL.md. Reads from the same on-disk location
     * the install tools write to — no new persistence layer.
     *
     * `format` and `sourceLabel` are pulled from the optional `format:` / `source-url:`
     * frontmatter keys the install path writes; both are absent on hand-authored skills.
     * `argsSchema` is the optional `args_schema:` frontmatter key, parsed as a flat JSON
     * object string (the frontmatter parser is line-oriented, so a skill author declares it
     * on a single line); malformed or non-object values are dropped rather than surfaced.
     */
    fun getContent(skillName: String): SkillContent? {
        val skillDir = resolveSkillDir(skillName) ?: return null
        val skillFile = skillDir.resolve("SKILL.md")
        if (!isRegularFileNoFollow(skillFile)) return null
        val raw = runCatching { readCached(skillFile) }.getOrNull() ?: return null
        return parseSkillContent(raw)
    }

    /**
     * Read the body of an arbitrary file inside [skillName]'s directory (e.g. an
     * `auto_load_path` such as `SOUL.md`). Returns null if the skill or relative path
     * does not resolve, or the file does not exist. Backed by the same mtime-aware cache
     * used by [readSkillBody] / [readSkillContent], so the per-turn auto-load reads in
     * `SkillsTools.systemPrompt` are O(stat) on cache hit, not O(read).
     */
    fun readSkillFileCached(skillName: String, relativePath: String): String? {
        val skillDir = resolveSkillDir(skillName) ?: return null
        val target = SkillPaths.resolveSkillFile(skillDir, relativePath) ?: return null
        if (!isRegularFileNoFollow(target)) return null
        return runCatching { readCached(target) }.getOrNull()
    }

    // ---- mtime-aware in-memory cache for SKILL.md and auto-loaded sidecars ----

    private data class CachedFile(val lastModifiedMs: Long, val length: Long, val text: String)

    private val bodyCache = java.util.concurrent.ConcurrentHashMap<String, CachedFile>()

    /**
     * Return [file]'s text, serving from [bodyCache] when both `lastModified` and
     * `length` match the cached values — invalidation falls out of the file system,
     * no explicit write hook needed (write paths necessarily change the mtime). Falls
     * back to a direct read on any cache miss / stat failure / anomalous length jump.
     */
    private fun readCached(file: File): String {
        val key = file.absolutePath
        val path = file.toPath()
        val attrs = try {
            Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (e: IOException) {
            bodyCache.remove(key)
            throw e
        }
        if (attrs.isSymbolicLink || !attrs.isRegularFile) {
            bodyCache.remove(key)
            throw IOException("Refusing to read non-regular or symlinked skill file: ${file.name}")
        }
        val mtime = attrs.lastModifiedTime().toMillis()
        val len = attrs.size()
        // Refuse oversized files before reading or caching them so a huge skill file
        // can never be loaded whole into memory or pinned in bodyCache. Checked on
        // every call (not just cache misses) so a file that grows past the cap after
        // a small initial read is caught on the next access.
        if (len > MAX_SKILL_FILE_BYTES) {
            bodyCache.remove(key)
            throw SkillFileTooLargeException(len)
        }
        val hit = bodyCache[key]
        if (hit != null && hit.lastModifiedMs == mtime && hit.length == len) {
            return hit.text
        }
        val text = readSkillFileBoundedNoFollow(file)
        bodyCache[key] = CachedFile(mtime, len, text)
        return text
    }

    fun saveSkill(name: String, content: String): SkillMetadata? {
        return saveSkillBytesAtomicallyInRoot(
            skillsRoot = getSkillsDir(),
            identifier = name,
            files = mapOf("SKILL.md" to content.toByteArray(Charsets.UTF_8)),
        )
    }

    suspend fun deleteSkill(name: String): Boolean = withContext(Dispatchers.IO) {
        val skillsRoot = getSkillsDir()
        val skillDir = resolveExistingSkillDirInRoot(skillsRoot, name) ?: return@withContext false
        val targetDirName = skillDir.name
        val metadataName = readSkillMetadataForDir(skillDir)?.name
        // Bundled-ness must be checked before deleting the directory: ownership is tracked
        // by the bundled asset directory name.
        val isBundled = targetDirName in bundledSkillNames()
        val deleted = deleteSkillDirectoryByNamePinned(skillsRoot, targetDirName)
        if (deleted) {
            settingsStore.update { settings ->
                val namesToRemove = listOfNotNull(name, targetDirName, metadataName).toSet()
                settings.copy(
                    assistants = settings.assistants.map { assistant ->
                        val remaining = assistant.enabledSkills - namesToRemove
                        if (remaining.size != assistant.enabledSkills.size) {
                            assistant.copy(enabledSkills = remaining)
                        } else {
                            assistant
                        }
                    },
                    // #84: record the deletion outside the (now-gone) skill directory so
                    // seedDefaultSkillsIfNeeded can tell "never seeded" apart from
                    // "seeded, then deleted" and does not silently re-create it.
                    deletedBundledSkills = deletedBundledSkillsAfterDelete(
                        current = settings.deletedBundledSkills,
                        deletedName = targetDirName,
                        isBundled = isBundled,
                    ),
                )
            }
        }
        deleted
    }

    /**
     * Clear [name]'s deletion record (if any) and reseed, so a deliberate reinstall from
     * the skill catalog restores a bundled skill the user previously deleted (#84). A no-op
     * data-wise for a skill that was never deleted; the reseed pass below is still safe to
     * run since [decideSeedAction] skips it when the bundled hash already matches.
     */
    suspend fun reinstallBundledSkill(name: String) {
        settingsStore.update { settings ->
            settings.copy(deletedBundledSkills = settings.deletedBundledSkills - name)
        }
        seedDefaultSkillsIfNeeded()
    }

    /**
     * 清理所有助手 enabledSkills 中已不存在于磁盘的技能名。
     *
     * 当用户在 App 外直接删除 /skills/ 目录下的技能时，不会走 [deleteSkill] 的清理逻辑，
     * 导致 enabledSkills 残留"幽灵"技能名，使扩展入口角标计数偏大。
     *
     * 扫描不完整时（目录或清单暂时不可读、达到扫描上限）无法区分"已删除"与"没扫到"，不做任何清理。
     */
    suspend fun pruneOrphanedEnabledSkills(): List<SkillMetadata> = withContext(Dispatchers.IO) {
        // Captured before the scan, so a skill installed while scanning is not taken for missing.
        val enabledBefore = settingsStore.awaitLoadedSettings().assistants.flatMapTo(HashSet()) { it.enabledSkills }
        val scan = scanSkills()
        val removed = confirmedRemovedSkills(enabledBefore, scan)
        if (removed.isNotEmpty()) {
            settingsStore.update { settings ->
                settings.copy(
                    assistants = settings.assistants.map { assistant ->
                        if (assistant.enabledSkills.none { it in removed }) assistant
                        else assistant.copy(enabledSkills = assistant.enabledSkills - removed)
                    }
                )
            }
        }
        scan.skills
    }

    /** Resolves either a skill's frontmatter display name or its on-disk directory name. */
    fun getSkillDir(skillName: String): File? = resolveSkillDir(skillName)

    /** Parsed metadata for [skillName], resolving either display name or directory name. */
    fun getSkillMetadata(skillName: String): SkillMetadata? {
        val skillDir = resolveSkillDir(skillName) ?: return null
        return parseSkillFile(skillDir.resolve("SKILL.md"), skillDir)
    }

    private val retiredLegacyCoreSkills = setOf("agent-core", "autonomous-agent")

    /**
     * Doctor support, read-only: the skill names currently bundled in
     * `assets/default-skills/`, so the Doctor can tell a "bundled" skill directory
     * (seeded from assets) apart from a user-added one without duplicating the seeding
     * logic in [seedDefaultSkillsIfNeeded].
     */
    fun bundledSkillNames(): Set<String> = runCatching {
        context.assets.list("default-skills").orEmpty()
            .filterNot { it in retiredLegacyCoreSkills }
            .toSet()
    }.getOrDefault(emptySet())

    /**
     * Doctor support, read-only: hash [skillName]'s currently-bundled assets the same
     * way [seedDefaultSkillsIfNeeded] does, so the Doctor can compare it against the
     * on-disk `.core-bundled-hash` sentinel without re-deriving the hashing algorithm.
     */
    fun bundledSkillAssetHash(skillName: String): String = computeBundledSkillHash("default-skills", skillName)

    fun saveSkillFile(skillName: String, relativePath: String, content: String): Boolean {
        return saveSkillFileInRoot(
            skillsRoot = getSkillsDir(),
            identifier = skillName,
            relativePath = relativePath,
            content = content,
        )
    }

    fun saveSkillFilesAtomically(skillName: String, files: Map<String, String>): Boolean {
        return saveSkillFileBytesAtomically(
            skillName = skillName,
            files = files.mapValues { it.value.toByteArray(Charsets.UTF_8) },
        )
    }

    fun saveSkillFileBytesAtomically(skillName: String, files: Map<String, ByteArray>): Boolean {
        return saveSkillBytesAtomicallyInRoot(
            skillsRoot = getSkillsDir(),
            identifier = skillName,
            files = files,
        ) != null
    }

    fun deleteSkillFile(skillName: String, relativePath: String): Boolean {
        return deleteSkillFileInRoot(
            skillsRoot = getSkillsDir(),
            identifier = skillName,
            relativePath = relativePath,
        )
    }

    /**
     * Copy any default skills bundled in `assets/default-skills/<name>/` into the user's
     * filesDir on first launch, but only if they have not already been installed before.
     * "Before" is tracked with a sentinel marker file inside each seeded skill so subsequent
     * launches skip the copy without checking individual file mtimes — and so the user can
     * delete a default skill and we will not silently re-install it.
     */
    suspend fun seedDefaultSkillsIfNeeded() {
        val assetRoot = "default-skills"
        val assetMgr = context.assets
        val skillNames = try {
            assetMgr.list(assetRoot).orEmpty()
        } catch (e: Exception) {
            Log.w(TAG, "seedDefaultSkillsIfNeeded: cannot list assets", e)
            return
        }
        // #84: names the user explicitly deleted. Read once per pass; deleteSkill() /
        // reinstallBundledSkill() are the only writers, both persisted before this can run.
        // Never seed against dummy/default settings on read failure: fail closed and retry on
        // the next startup rather than resurrecting user-deleted bundled skills.
        val loadedSettings = try {
            settingsStore.awaitLoadedSettings().takeIf { !it.init }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "seedDefaultSkillsIfNeeded: settings unavailable", t)
            null
        } ?: return
        val deletedBundledSkills = loadedSettings.deletedBundledSkills
        val skillsRoot = getSkillsDir()
        if (!isRealDirectoryNoFollow(skillsRoot)) {
            Log.w(TAG, "seedDefaultSkillsIfNeeded: skills root is not a real directory")
            return
        }
        // Clean up previously auto-seeded retired legacy single-agent core skills (`agent-core`),
        // ONLY when the on-disk directory is provably unmodified from the bundled hash so user
        // customizations are never lost on upgrade.
        for (retired in retiredLegacyCoreSkills) {
            val retiredDir = SkillPaths.resolveSkillDir(skillsRoot, retired) ?: continue
            if (!isRealDirectoryNoFollow(retiredDir)) continue
            val sentinel = retiredDir.resolve(".seeded")
            val hashFile = retiredDir.resolve(".core-bundled-hash")
            if (isRegularFileNoFollow(sentinel) && isRegularFileNoFollow(hashFile)) {
                val storedHash = readSkillTrackingText(hashFile).orEmpty()
                if (storedHash.isNotEmpty() && runCatching { installedSkillHash(retiredDir) }.getOrNull() == storedHash) {
                    deleteSkillDirectoryByNamePinned(skillsRoot, retired)
                }
            }
        }
        for (skillName in skillNames) {
            if (skillName in retiredLegacyCoreSkills) continue
            if (!SkillPaths.isValidSkillName(skillName)) continue
            val targetDir = SkillPaths.resolveSkillDir(skillsRoot, skillName) ?: continue
            val deletedByUser = skillName in deletedBundledSkills

            // Read the bundled SKILL.md once to decide what to do.
            val bundledSkillMd = runCatching {
                assetMgr.open("$assetRoot/$skillName/SKILL.md").bufferedReader().use { it.readText() }
            }.getOrNull()
            val isCoreSkill = bundledSkillMd?.let { content ->
                SkillFrontmatterParser.parse(content)["auto_load"]?.equals("true", ignoreCase = true) == true
            } == true

            val sentinel = targetDir.resolve(".seeded")
            val coreVersionFile = targetDir.resolve(".core-bundled-hash")
            val targetExists = Files.exists(targetDir.toPath(), LinkOption.NOFOLLOW_LINKS)
            val targetIsRealDir = isRealDirectoryNoFollow(targetDir)
            val targetNonEmpty = if (targetIsRealDir) {
                targetDir.listFiles()?.isNotEmpty() == true
            } else {
                targetExists
            }

            if (isCoreSkill) {
                // Core skills (auto_load=true) re-seed whenever the bundled content changes
                // — typically across an APK upgrade. This keeps SOUL/HEARTBEAT/TOOLS in
                // sync with the app version while still allowing the user to edit between
                // upgrades (their edits stick until we ship a new bundled version). Core
                // skills are always ours to manage, so the sentinel does not gate this.
                val bundledHash = computeBundledSkillHash(assetRoot, skillName)
                val currentHash = if (targetIsRealDir) readSkillTrackingText(coreVersionFile).orEmpty() else ""
                val decision = decideSeedAction(
                    ownedByUs = true,
                    targetDirExists = targetExists,
                    targetDirNonEmpty = false, // unused when ownedByUs is true
                    bundledHash = bundledHash,
                    storedHash = currentHash,
                    deletedByUser = deletedByUser,
                )
                if (decision == SeedDecision.SKIP) continue
                try {
                    if (targetIsRealDir && targetNonEmpty &&
                        (currentHash.isEmpty() || installedSkillHash(targetDir) != currentHash)
                    ) continue
                    if (!seedAssetSkillAtomically(assetRoot, skillName, bundledHash)) {
                        throw IOException("Could not stage/seeded skill directory")
                    }
                    Log.i(TAG, "seedDefaultSkillsIfNeeded: re-seeded core skill $skillName (hash=$bundledHash)")
                } catch (e: Exception) {
                    Log.w(TAG, "seedDefaultSkillsIfNeeded: failed to re-seed core skill $skillName", e)
                }
                continue
            }

            // Non-core (lazy) skills: seeded once, then re-seeded only when the bundled
            // content changes AND the directory is one we seeded ourselves (tracked by the
            // .seeded sentinel, reusing the same .core-bundled-hash file the core path uses).
            // A directory that exists with no sentinel is user-owned — the user may have
            // manually installed and then deleted the skill, or created a same-named one —
            // and is never overwritten, preserving the original "seed once, then leave
            // alone" contract for anything we did not create ourselves.
            val bundledHash = computeBundledSkillHash(assetRoot, skillName)
            val ownedByUs = targetIsRealDir && isRegularFileNoFollow(sentinel)
            val storedHash = if (ownedByUs && isRegularFileNoFollow(coreVersionFile)) {
                readSkillTrackingText(coreVersionFile).orEmpty()
            } else {
                ""
            }
            val decision = decideSeedAction(
                ownedByUs = ownedByUs,
                targetDirExists = targetExists,
                targetDirNonEmpty = targetNonEmpty,
                bundledHash = bundledHash,
                storedHash = storedHash,
                deletedByUser = deletedByUser,
            )
            if (decision == SeedDecision.SKIP) continue
            try {
                if (!seedAssetSkillAtomically(assetRoot, skillName, bundledHash)) {
                    throw IOException("Could not stage/seeded skill directory")
                }
                Log.i(TAG, "seedDefaultSkillsIfNeeded: seeded $skillName (hash=$bundledHash)")
            } catch (e: Exception) {
                Log.w(TAG, "seedDefaultSkillsIfNeeded: failed to seed $skillName", e)
            }
        }

        // Clean up orphaned bundled skills — previously seeded from assets but no longer
        // shipped (e.g., autonomous-agent was removed). Verify the on-disk hash matches the
        // bundled `.core-bundled-hash` so user customizations inside an orphaned skill are NEVER
        // deleted on upgrade.
        val entries = runCatching {
            Files.newDirectoryStream(skillsRoot.toPath()).use { stream ->
                stream.map { it.toFile() }.toList()
            }
        }.getOrElse { emptyList<File>() }
        for (dir in entries) {
            if (SkillPaths.isReservedDirName(dir.name)) continue
            if (!isRealDirectoryNoFollow(dir)) continue
            if (dir.name in skillNames) continue
            val sentinel = dir.resolve(".seeded")
            val hashFile = dir.resolve(".core-bundled-hash")
            if (isRegularFileNoFollow(sentinel) && isRegularFileNoFollow(hashFile)) {
                val storedHash = readSkillTrackingText(hashFile).orEmpty()
                if (storedHash.isNotEmpty() && runCatching { installedSkillHash(dir) }.getOrNull() == storedHash) {
                    if (deleteSkillDirectoryByNamePinned(skillsRoot, dir.name)) {
                        Log.i(TAG, "seedDefaultSkillsIfNeeded: removed unmodified orphaned bundled skill ${dir.name}")
                    } else {
                        Log.w(TAG, "seedDefaultSkillsIfNeeded: failed to remove orphaned skill ${dir.name}")
                    }
                }
            }
        }
    }

    /**
     * Compute a stable hash over every file in the bundled skill (recursively, in sorted
     * order so the result is deterministic across runs). Used as the "version" of the
     * bundled core skill so we know when to re-seed the user's local copy.
     *
     * Asset-read failures are mixed into the digest as a stable marker rather than
     * silently skipped so a transient read failure can't change the hash on a later
     * successful read (which would trigger a spurious re-seed and clobber user edits).
     */
    private fun computeBundledSkillHash(assetRoot: String, skillName: String): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        val readFailMarker = "<<read-failed>>".toByteArray()
        fun walk(path: String) {
            val children = context.assets.list(path).orEmpty().toList().sorted()
            for (child in children) {
                val childPath = "$path/$child"
                if (isAssetDirectory(childPath)) {
                    walk(childPath)
                } else {
                    md.update(child.toByteArray())  // include name so renames bump the hash
                    val ok = runCatching {
                        context.assets.open(childPath).use { input ->
                            val buf = ByteArray(8 * 1024)
                            while (true) {
                                val n = input.read(buf); if (n <= 0) break
                                md.update(buf, 0, n)
                            }
                        }
                    }.isSuccess
                    if (!ok) {
                        Log.w(TAG, "computeBundledSkillHash: read failed for $childPath; marker mixed into digest")
                        md.update(readFailMarker)
                    }
                }
            }
        }
        walk("$assetRoot/$skillName")
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    // Match computeBundledSkillHash's depth-first ordering and omit our two tracking files.
    private fun installedSkillHash(root: File): String = hashInstalledSkillTree(root)

    /**
     * Reliably distinguish an asset directory from an asset file. `AssetManager.list`
     * returns an empty array for both files and empty directories, which the previous
     * heuristic confused — any bundled skill shipping an empty placeholder subdir would
     * crash the seed when we later tried to `assetMgr.open` it as a file.
     *
     * The trick: try to open it as a file. Files succeed; directories throw. This is
     * the same approach AOSP's sample code recommends.
     */
    private fun isAssetDirectory(path: String): Boolean {
        return runCatching { context.assets.open(path).close() }.isFailure
    }

    private data class AssetSkillContents(
        val directories: List<String>,
        val files: LinkedHashMap<String, ByteArray>,
    )

    private fun collectAssetSkill(assetRoot: String, skillName: String): AssetSkillContents? {
        val assetMgr = context.assets
        val directories = ArrayList<String>()
        val files = LinkedHashMap<String, ByteArray>()
        fun walk(path: String, relDir: String) {
            val children = assetMgr.list(path).orEmpty().sorted()
            for (child in children) {
                val childPath = "$path/$child"
                val rel = if (relDir.isEmpty()) child else "$relDir/$child"
                if (isAssetDirectory(childPath)) {
                    directories += rel
                    walk(childPath, rel)
                } else {
                    files[rel] = assetMgr.open(childPath).use { it.readBytes() }
                }
            }
        }
        return runCatching {
            walk("$assetRoot/$skillName", "")
            AssetSkillContents(directories, files)
        }.getOrNull()
    }

    private fun stageAssetSkill(
        assetRoot: String,
        skillName: String,
        bundledHash: String,
    ): String? {
        val skillsRoot = getSkillsDir()
        if (!isRealDirectoryNoFollow(skillsRoot)) return null
        val contents = collectAssetSkill(assetRoot, skillName) ?: return null
        val stagingName = createRandomSkillStagingDir(skillsRoot) ?: return null
        try {
            for (dirRel in contents.directories) {
                val normalized = SkillPaths.parseStrictRelativePath(dirRel)
                    ?: throw IOException("Unsafe bundled skill directory path: $dirRel")
                WorkspaceSafeFiles.withPinnedDir(
                    root = skillsRoot,
                    dirSegments = listOf(stagingName) + normalized.split('/'),
                    createMissing = true,
                ) { _, _ -> }
            }
            for ((rel, bytes) in contents.files) {
                val normalized = SkillPaths.parseStrictRelativePath(rel)
                    ?: throw IOException("Unsafe bundled skill file path: $rel")
                WorkspaceSafeFiles.writeBytesNoFollowWithMeta(
                    root = skillsRoot,
                    relPath = "$stagingName/$normalized",
                    bytes = bytes,
                    overwrite = false,
                )
            }
            val trackingFiles = mapOf(
                ".seeded" to System.currentTimeMillis().toString().toByteArray(Charsets.UTF_8),
                ".core-bundled-hash" to bundledHash.toByteArray(Charsets.UTF_8),
            )
            for ((name, bytes) in trackingFiles) {
                WorkspaceSafeFiles.writeBytesNoFollowWithMeta(
                    root = skillsRoot,
                    relPath = "$stagingName/$name",
                    bytes = bytes,
                    overwrite = false,
                )
            }
            return stagingName
        } catch (e: Exception) {
            Log.w(TAG, "stageAssetSkill: failed to stage $skillName", e)
            deletePinnedChild(skillsRoot, stagingName, recursive = true)
            return null
        }
    }

    private fun seedAssetSkillAtomically(
        assetRoot: String,
        skillName: String,
        bundledHash: String,
    ): Boolean {
        val skillsRoot = getSkillsDir()
        val stagingName = stageAssetSkill(assetRoot, skillName, bundledHash) ?: return false
        return try {
            WorkspaceSafeFiles.moveNoFollow(
                root = skillsRoot,
                sourceRelPath = stagingName,
                targetRelPath = skillName,
                overwrite = true,
            )
            true
        } catch (e: Exception) {
            Log.w(TAG, "seedAssetSkillAtomically: failed to install $skillName", e)
            deletePinnedChild(skillsRoot, stagingName, recursive = true)
            false
        }
    }

    fun resolveSkillFile(skillName: String, relativePath: String): File? {
        return resolveSkillFileInRoot(getSkillsDir(), skillName, relativePath)
    }

    private fun resolveSkillDir(skillName: String): File? {
        return resolveExistingSkillDirInRoot(getSkillsDir(), skillName)
    }

    private fun parseSkillFile(skillFile: File, skillDir: File): SkillMetadata? {
        return runCatching {
            val content = readCached(skillFile)
            parseSkillMetadata(content, skillDir) ?: return null
        }.getOrElse {
            Log.w(TAG, "parseSkillFile: Failed to parse ${skillFile.absolutePath}", it)
            null
        }
    }
}

private fun readSkillTrackingText(file: File): String? = runCatching {
    readSkillFileBoundedNoFollow(file, maxBytes = 4 * 1024).trim()
}.getOrNull()

private fun deletePinnedChild(skillsRoot: File, relPath: String, recursive: Boolean): Boolean = runCatching {
    WorkspaceSafeFiles.deleteChildInRootNoFollow(
        root = skillsRoot,
        relPath = relPath,
        recursive = recursive,
        allowEmptyDirectory = true,
    )
}.getOrDefault(false)

private fun createRandomSkillStagingDir(skillsRoot: File): String? {
    if (!isRealDirectoryNoFollow(skillsRoot)) return null
    return runCatching {
        WorkspaceSafeFiles.withPinnedDirAndRoot(skillsRoot, emptyList()) { rootSds, rootPath, _, _, _ ->
            var created: String? = null
            var attempts = 0
            while (created == null && attempts < 100) {
                attempts++
                val candidate = "$SKILL_STAGING_PREFIX${UUID.randomUUID().toString().replace("-", "")}"
                try {
                    WorkspaceSafeFiles.createDirectoryInPinnedDir(
                        rootSds = rootSds,
                        rootPath = rootPath,
                        parentSds = rootSds,
                        childName = candidate,
                        failIfExists = true,
                    )
                    created = candidate
                } catch (_: FileAlreadyExistsException) {
                    // Retry with a fresh unpredictable name.
                }
            }
            created
        }
    }.getOrNull()
}

private fun readPinnedLimitedText(skillsRoot: File, relPath: String, maxBytes: Long): String {
    WorkspaceSafeFiles.openInputStreamNoFollow(skillsRoot, relPath).use { stream ->
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0L
        while (true) {
            val n = stream.read(buffer)
            if (n < 0) break
            total += n
            if (total > maxBytes) {
                throw SkillManager.SkillFileTooLargeException(total)
            }
            out.write(buffer, 0, n)
        }
        return out.toString(Charsets.UTF_8.name())
    }
}

enum class SkillMetadataError {
    MISSING_NAME,
    INVALID_NAME,
    MISSING_DESCRIPTION,
}

internal sealed interface SkillMetadataValidation {
    data class Valid(val metadata: SkillMetadata) : SkillMetadataValidation
    data class Invalid(val error: SkillMetadataError) : SkillMetadataValidation
}

/**
 * Shared validator used by imports, Add Skill and the detail editor. Mirrors the metadata
 * rules enforced by [scanSkillsDirectory] so a skill that passes validation is guaranteed to
 * appear in [SkillManager.listSkills].
 */
internal fun validateSkillMetadataContent(
    content: String,
    skillDir: File,
): SkillMetadataValidation {
    val frontmatter = SkillFrontmatterParser.parse(content)
    val name = frontmatter["name"]?.takeIf { it.isNotBlank() }
        ?: return SkillMetadataValidation.Invalid(SkillMetadataError.MISSING_NAME)
    if (name != name.trim() || !SkillPaths.isValidSkillName(name)) {
        return SkillMetadataValidation.Invalid(SkillMetadataError.INVALID_NAME)
    }
    val description = frontmatter["description"]?.takeIf { it.isNotBlank() }
        ?: return SkillMetadataValidation.Invalid(SkillMetadataError.MISSING_DESCRIPTION)
    return SkillMetadataValidation.Valid(
        SkillMetadata(
            name = name,
            description = description,
            compatibility = frontmatter["compatibility"],
            autoLoad = frontmatter["auto_load"]?.equals("true", ignoreCase = true) == true,
            autoLoadPath = frontmatter["auto_load_path"]?.takeIf { it.isNotBlank() },
            skillDir = skillDir,
        )
    )
}

internal fun parseSkillMetadata(content: String, skillDir: File): SkillMetadata? =
    (validateSkillMetadataContent(content, skillDir) as? SkillMetadataValidation.Valid)?.metadata

internal fun parseSkillContent(raw: String): SkillContent? {
    val frontmatter = SkillFrontmatterParser.parse(raw)
    val name = frontmatter["name"]?.takeIf { it.isNotBlank() } ?: return null
    if (name != name.trim() || !SkillPaths.isValidSkillName(name)) return null
    val description = frontmatter["description"]?.takeIf { it.isNotBlank() } ?: return null
    val argsSchema = frontmatter["args_schema"]?.takeIf { it.isNotBlank() }?.let { rawSchema ->
        runCatching {
            kotlinx.serialization.json.Json.parseToJsonElement(rawSchema)
        }.getOrNull() as? kotlinx.serialization.json.JsonObject
    }
    return SkillContent(
        name = name,
        description = description,
        format = frontmatter["format"]?.takeIf { it.isNotBlank() },
        sourceLabel = frontmatter["source-url"]?.takeIf { it.isNotBlank() },
        contentMd = SkillFrontmatterParser.extractBody(raw),
        argsSchema = argsSchema,
    )
}

private fun readSkillMetadataForDir(dir: File): SkillMetadata? {
    if (!isRealDirectoryNoFollow(dir)) return null
    val skillFile = dir.resolve("SKILL.md")
    if (!isRegularFileNoFollow(skillFile)) return null
    return runCatching {
        parseSkillMetadata(readSkillFileBoundedNoFollow(skillFile), dir)
    }.getOrNull()
}

/**
 * Resolves a skill identifier to its existing on-disk directory. Accepts either the
 * frontmatter display name (e.g. "Display Name") or the actual directory name
 * (e.g. "directory-name"). Returns null when neither names a real, non-symlink skill
 * directory under [skillsRoot].
 */
internal fun resolveExistingSkillDirInRoot(skillsRoot: File, identifier: String): File? {
    if (identifier.isBlank() || identifier.contains('\u0000')) return null
    if (!isRealDirectoryNoFollow(skillsRoot)) return null
    val direct = SkillPaths.resolveSkillDir(skillsRoot, identifier)
    if (direct != null && isRealDirectoryNoFollow(direct)) {
        val directMetadata = readSkillMetadataForDir(direct)
        if (directMetadata?.name == identifier) return direct
        val mapped = scanSkillsDirectory(skillsRoot).firstOrNull { it.name == identifier }
        return mapped?.skillDir ?: direct
    }
    val mapped = scanSkillsDirectory(skillsRoot).firstOrNull { it.name == identifier }
    return mapped?.skillDir
}

private fun resolveSkillDirForWriteInRoot(skillsRoot: File, identifier: String): File? {
    if (identifier.isBlank() || identifier.contains('\u0000')) return null
    if (!isRealDirectoryNoFollow(skillsRoot)) return null
    resolveExistingSkillDirInRoot(skillsRoot, identifier)?.let { return it }
    return SkillPaths.resolveSkillDir(skillsRoot, identifier)
}

internal fun resolveSkillFileInRoot(skillsRoot: File, identifier: String, relativePath: String): File? {
    val skillDir = resolveExistingSkillDirInRoot(skillsRoot, identifier) ?: return null
    return SkillPaths.resolveSkillFile(skillDir, relativePath)
}

internal fun getSkillMetadataInRoot(skillsRoot: File, identifier: String): SkillMetadata? {
    val skillDir = resolveExistingSkillDirInRoot(skillsRoot, identifier) ?: return null
    return readSkillMetadataForDir(skillDir)
}

internal fun readSkillBodyInRoot(skillsRoot: File, identifier: String): String? {
    val skillDir = resolveExistingSkillDirInRoot(skillsRoot, identifier) ?: return null
    val skillFile = skillDir.resolve("SKILL.md")
    if (!isRegularFileNoFollow(skillFile)) return null
    return SkillFrontmatterParser.extractBody(readSkillFileBoundedNoFollow(skillFile))
}

internal fun readSkillContentInRoot(skillsRoot: File, identifier: String): SkillContent? {
    val skillDir = resolveExistingSkillDirInRoot(skillsRoot, identifier) ?: return null
    val skillFile = skillDir.resolve("SKILL.md")
    if (!isRegularFileNoFollow(skillFile)) return null
    val raw = runCatching { readSkillFileBoundedNoFollow(skillFile) }.getOrNull() ?: return null
    return parseSkillContent(raw)
}

internal fun saveSkillInRoot(
    skillsRoot: File,
    name: String,
    content: String,
): SkillMetadata? = saveSkillBytesAtomicallyInRoot(
    skillsRoot = skillsRoot,
    identifier = name,
    files = mapOf("SKILL.md" to content.toByteArray(Charsets.UTF_8)),
)

internal fun saveSkillBytesAtomicallyInRoot(
    skillsRoot: File,
    identifier: String,
    files: Map<String, ByteArray>,
): SkillMetadata? {
    val targetDir = resolveSkillDirForWriteInRoot(skillsRoot, identifier) ?: return null
    val targetName = targetDir.name
    if (!SkillPaths.isValidSkillName(targetName)) return null

    val normalizedFiles = LinkedHashMap<String, ByteArray>()
    for ((rawRel, content) in files) {
        val normalized = SkillPaths.parseStrictRelativePath(rawRel) ?: return null
        if (normalized in normalizedFiles) return null
        normalizedFiles[normalized] = content
    }
    if ("SKILL.md" !in normalizedFiles) return null

    val stagingName = createRandomSkillStagingDir(skillsRoot) ?: return null
    var moved = false
    try {
        for ((rel, content) in normalizedFiles) {
            WorkspaceSafeFiles.writeBytesNoFollowWithMeta(
                root = skillsRoot,
                relPath = "$stagingName/$rel",
                bytes = content,
                overwrite = false,
            )
        }
        val rawSkillMd = readPinnedLimitedText(
            skillsRoot = skillsRoot,
            relPath = "$stagingName/SKILL.md",
            maxBytes = SkillManager.MAX_SKILL_FILE_BYTES,
        )
        val validation = validateSkillMetadataContent(rawSkillMd, targetDir)
        val metadata = (validation as? SkillMetadataValidation.Valid)?.metadata ?: return null
        WorkspaceSafeFiles.moveNoFollow(
            root = skillsRoot,
            sourceRelPath = stagingName,
            targetRelPath = targetName,
            overwrite = true,
        )
        moved = true
        return metadata
    } catch (e: Exception) {
        Log.w("SkillManager", "saveSkillFilesAtomically: Failed to save $identifier", e)
        return null
    } finally {
        // A failure leaves the staging tree untouched under the pinned root and it must be
        // cleaned without following any symlink a PRoot process might have swapped in.
        if (!moved) {
            deletePinnedChild(skillsRoot, stagingName, recursive = true)
        }
    }
}

internal fun saveSkillFileInRoot(
    skillsRoot: File,
    identifier: String,
    relativePath: String,
    content: String,
): Boolean {
    val targetDir = resolveExistingSkillDirInRoot(skillsRoot, identifier) ?: return false
    val normalizedRel = SkillPaths.parseStrictRelativePath(relativePath) ?: return false
    if (SkillPaths.resolveSkillFile(targetDir, normalizedRel) == null) return false
    if (normalizedRel == "SKILL.md") {
        val validation = validateSkillMetadataContent(content, targetDir)
        val metadata = (validation as? SkillMetadataValidation.Valid)?.metadata ?: return false
        val existing = readSkillMetadataForDir(targetDir)
        if (existing != null && existing.name != metadata.name) return false
    }
    return runCatching {
        WorkspaceSafeFiles.writeBytesNoFollowWithMeta(
            root = skillsRoot,
            relPath = "${targetDir.name}/$normalizedRel",
            bytes = content.toByteArray(Charsets.UTF_8),
            overwrite = true,
        )
        true
    }.getOrElse {
        Log.w("SkillManager", "saveSkillFile: Failed to save $identifier/$normalizedRel", it)
        false
    }
}

internal fun deleteSkillFileInRoot(
    skillsRoot: File,
    identifier: String,
    relativePath: String,
): Boolean {
    val targetDir = resolveExistingSkillDirInRoot(skillsRoot, identifier) ?: return false
    val normalizedRel = SkillPaths.parseStrictRelativePath(relativePath) ?: return false
    if (normalizedRel == "SKILL.md") return false
    if (SkillPaths.resolveSkillFile(targetDir, normalizedRel) == null) return false
    return runCatching {
        WorkspaceSafeFiles.deleteChildInRootNoFollow(
            root = skillsRoot,
            relPath = "${targetDir.name}/$normalizedRel",
            recursive = false,
            allowEmptyDirectory = true,
        )
    }.getOrDefault(false)
}

internal fun deleteSkillDirectoryInRoot(skillsRoot: File, identifier: String): Boolean {
    val targetDir = resolveExistingSkillDirInRoot(skillsRoot, identifier) ?: return false
    return deleteSkillDirectoryByNamePinned(skillsRoot, targetDir.name)
}

private fun deleteSkillDirectoryByNamePinned(skillsRoot: File, dirName: String): Boolean {
    if (!SkillPaths.isValidSkillName(dirName) || SkillPaths.isReservedDirName(dirName)) return false
    if (!isRealDirectoryNoFollow(skillsRoot)) return false
    return runCatching {
        WorkspaceSafeFiles.deleteChildInRootNoFollow(
            root = skillsRoot,
            relPath = dirName,
            recursive = true,
            allowEmptyDirectory = true,
        )
    }.getOrDefault(false)
}

/**
 * Recursive delete that never follows symlinks (unlike File.deleteRecursively): links
 * inside a PRoot-writable skill directory are unlinked themselves, never traversed.
 */
internal fun deleteSkillTreeNoFollow(root: File): Boolean = runCatching {
    WorkspaceSafeFiles.deleteRecursivelyNoFollow(root)
}.getOrDefault(false)

/** True only for a regular file accessed without following a final symlink. */
internal fun isRegularFileNoFollow(file: File): Boolean = runCatching {
    val attrs = Files.readAttributes(
        file.toPath(),
        BasicFileAttributes::class.java,
        LinkOption.NOFOLLOW_LINKS,
    )
    !attrs.isSymbolicLink && attrs.isRegularFile
}.getOrDefault(false)

/** True only for a real directory accessed without following a final symlink. */
internal fun isRealDirectoryNoFollow(dir: File): Boolean = runCatching {
    val attrs = Files.readAttributes(
        dir.toPath(),
        BasicFileAttributes::class.java,
        LinkOption.NOFOLLOW_LINKS,
    )
    !attrs.isSymbolicLink && attrs.isDirectory
}.getOrDefault(false)

/**
 * Bounded, NOFOLLOW UTF-8 read for files in the agent-writable `/skills` tree. Rejects
 * symlinks, FIFOs/devices/directories, and files larger than [maxBytes] before opening
 * and while streaming.
 */
internal fun readSkillFileBoundedNoFollow(
    file: File,
    maxBytes: Long = SkillManager.MAX_SKILL_FILE_BYTES,
): String {
    val path = file.toPath()
    val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    if (attrs.isSymbolicLink) {
        throw IOException("Refusing to read symbolic link: ${file.name}")
    }
    if (!attrs.isRegularFile) {
        throw IOException("Not a regular skill file: ${file.name}")
    }
    if (attrs.size() > maxBytes) {
        throw SkillManager.SkillFileTooLargeException(attrs.size())
    }
    val input = Files.newInputStream(
        path,
        StandardOpenOption.READ,
        LinkOption.NOFOLLOW_LINKS,
    )
    return input.use { stream ->
        val out = ByteArrayOutputStream(minOf(attrs.size(), 64L * 1024L).toInt().coerceAtLeast(0))
        val buffer = ByteArray(8192)
        var total = 0L
        while (true) {
            val n = stream.read(buffer)
            if (n < 0) break
            total += n
            if (total > maxBytes) {
                throw SkillManager.SkillFileTooLargeException(total)
            }
            out.write(buffer, 0, n)
        }
        out.toString(Charsets.UTF_8.name())
    }
}

/**
 * Lists real (non-symlink) skill directories with bounded directory-entry and directory
 * counts, reading each SKILL.md through [readSkillFileBoundedNoFollow].
 */
internal fun scanSkillsDirectory(
    skillsDir: File,
    maxSkillDirs: Int = SkillManager.MAX_SKILL_DIRECTORIES,
    maxEntries: Int = SkillManager.MAX_SKILL_DIRECTORY_ENTRIES,
    onError: (File, Throwable) -> Unit = { _, _ -> },
): List<SkillMetadata> = scanSkillsDirectoryDetailed(skillsDir, maxSkillDirs, maxEntries, onError).skills

/** [complete] is false when a skill may exist on disk without being listed in [skills]. */
internal data class SkillScan(val skills: List<SkillMetadata>, val complete: Boolean)

/** Enabled names that are certainly gone from disk; empty when the scan could have missed some. */
internal fun confirmedRemovedSkills(enabled: Set<String>, scan: SkillScan): Set<String> =
    if (!scan.complete) emptySet() else enabled - scan.skills.mapTo(HashSet()) { it.name }

internal fun scanSkillsDirectoryDetailed(
    skillsDir: File,
    maxSkillDirs: Int = SkillManager.MAX_SKILL_DIRECTORIES,
    maxEntries: Int = SkillManager.MAX_SKILL_DIRECTORY_ENTRIES,
    onError: (File, Throwable) -> Unit = { _, _ -> },
): SkillScan {
    if (!isRealDirectoryNoFollow(skillsDir)) return SkillScan(emptyList(), complete = false)
    var complete = true
    val paths = try {
        Files.newDirectoryStream(skillsDir.toPath()).use { stream ->
            val collected = ArrayList<java.nio.file.Path>()
            for (entry in stream) {
                if (collected.size >= maxEntries) {
                    complete = false
                    break
                }
                collected.add(entry)
            }
            collected.sortedBy { it.fileName.toString() }
        }
    } catch (_: Exception) {
        return SkillScan(emptyList(), complete = false)
    }
    val result = ArrayList<SkillMetadata>()
    var scannedDirs = 0
    for (path in paths) {
        val dir = path.toFile()
        if (SkillPaths.isReservedDirName(dir.name)) continue
        val isDir = try {
            Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).isDirectory
        } catch (_: NoSuchFileException) {
            false
        } catch (_: Exception) {
            complete = false
            false
        }
        if (!isDir) continue
        if (scannedDirs >= maxSkillDirs) {
            complete = false
            break
        }
        scannedDirs++
        val skillFile = dir.resolve("SKILL.md")
        try {
            val isFile = try {
                Files.readAttributes(
                    skillFile.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS,
                ).isRegularFile
            } catch (_: NoSuchFileException) {
                false
            }
            if (!isFile) continue
            val metadata = parseSkillMetadata(readSkillFileBoundedNoFollow(skillFile), dir)
            if (metadata != null) result.add(metadata) else complete = false
        } catch (t: Throwable) {
            complete = false
            onError(skillFile, t)
        }
    }
    return SkillScan(result, complete)
}

/**
 * Deterministic SHA-256 over a skill tree, with depth/file/byte caps and NOFOLLOW
 * symlink rejection. Used to decide whether seeded bundled skills were modified.
 */
internal fun hashInstalledSkillTree(
    root: File,
    maxDepth: Int = SkillManager.MAX_SKILL_TREE_DEPTH,
    maxFiles: Int = SkillManager.MAX_SKILL_TREE_FILES,
    maxBytes: Long = SkillManager.MAX_SKILL_TREE_BYTES,
): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    var fileCount = 0
    var totalBytes = 0L
    val tracking = setOf(".seeded", ".core-bundled-hash")

    fun walk(dir: File, depth: Int) {
        if (depth > maxDepth) throw IOException("Skill tree exceeds max depth $maxDepth")
        val entries = Files.newDirectoryStream(dir.toPath()).use { stream ->
            val list = ArrayList<File>()
            for (entry in stream) {
                if (list.size >= maxFiles) throw IOException("Skill tree exceeds max files $maxFiles")
                list.add(entry.toFile())
            }
            list.sortedBy { it.name }
        }
        for (entry in entries) {
            if (dir == root && entry.name in tracking) continue
            val attrs = Files.readAttributes(
                entry.toPath(),
                BasicFileAttributes::class.java,
                LinkOption.NOFOLLOW_LINKS,
            )
            if (attrs.isSymbolicLink) throw IOException("Custom skill link")
            if (attrs.isDirectory) {
                walk(entry, depth + 1)
                continue
            }
            if (!attrs.isRegularFile) throw IOException("Non-regular skill tree entry: ${entry.name}")
            fileCount++
            if (fileCount > maxFiles) throw IOException("Skill tree exceeds max files $maxFiles")
            if (attrs.size() > maxBytes - totalBytes) {
                throw IOException("Skill tree exceeds max size $maxBytes")
            }
            digest.update(entry.name.toByteArray())
            Files.newInputStream(entry.toPath(), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { stream ->
                val buffer = ByteArray(8192)
                while (true) {
                    val n = stream.read(buffer)
                    if (n < 0) break
                    totalBytes += n
                    if (totalBytes > maxBytes) throw IOException("Skill tree exceeds max size $maxBytes")
                    digest.update(buffer, 0, n)
                }
            }
        }
    }
    walk(root, 0)
    return digest.digest().joinToString("") { "%02x".format(it) }
}

internal enum class SeedDecision { SKIP, SEED }

/**
 * #84: the deletedBundledSkills set after [SkillManager.deleteSkill] deletes [deletedName].
 * Only a bundled skill's name is ever recorded — deleting a user-created or otherwise
 * non-bundled skill leaves [current] untouched, since [decideSeedAction] only consults this
 * set for names that actually appear in `assets/default-skills/`. Extracted out of
 * [SkillManager] so it is testable without a [android.content.Context]. Pure.
 */
internal fun deletedBundledSkillsAfterDelete(
    current: Set<String>,
    deletedName: String,
    isBundled: Boolean,
): Set<String> = if (isBundled) current + deletedName else current

/**
 * Pure decision for whether a bundled skill directory should be (re)written from assets.
 * Shared by both the core (`auto_load: true`) and non-core seeding branches of
 * [SkillManager.seedDefaultSkillsIfNeeded] so they cannot drift apart, and extracted out of
 * [SkillManager] itself so it is testable without a [android.content.Context] /
 * `AssetManager`.
 *
 * @param ownedByUs whether this directory is ours to overwrite: always `true` for core
 * skills (they are unconditionally ours to manage), or `sentinel.exists()` for non-core
 * skills (a directory that exists with no `.seeded` sentinel was never created by us and is
 * user-owned).
 * @param targetDirNonEmpty ignored when [ownedByUs] is `true`.
 * @param deletedByUser #84: `true` when this skill's name is in [me.rerere.rikkahub.data.datastore.Settings.deletedBundledSkills]
 * (the user explicitly deleted it via [SkillManager.deleteSkill]). Checked first and skips
 * unconditionally, in both the core and non-core branches, so a deliberate delete is never
 * mistaken for "never seeded" and silently re-created.
 */
internal fun decideSeedAction(
    ownedByUs: Boolean,
    targetDirExists: Boolean,
    targetDirNonEmpty: Boolean,
    bundledHash: String,
    storedHash: String,
    deletedByUser: Boolean = false,
): SeedDecision {
    if (deletedByUser) return SeedDecision.SKIP
    if (!ownedByUs) {
        // Never touch a directory we did not create ourselves.
        return if (targetDirExists && targetDirNonEmpty) SeedDecision.SKIP else SeedDecision.SEED
    }
    return if (bundledHash == storedHash) SeedDecision.SKIP else SeedDecision.SEED
}

/**
 * @property autoLoad If true, the skill's body (or [autoLoadPath] file if set) is injected
 * directly into the system prompt every turn instead of being lazy-loaded via the `use_skill`
 * tool. Use this for "core persona" skills like agent-core where the model needs the content
 * unconditionally — see SkillsTools.kt for where the injection happens. Frontmatter:
 * `auto_load: true`.
 * @property autoLoadPath Relative path inside the skill directory of the file to auto-load
 * (e.g. "SOUL.md"). Defaults to SKILL.md if not set. Frontmatter: `auto_load_path: SOUL.md`.
 */
data class SkillMetadata(
    val name: String,
    val description: String,
    val compatibility: String? = null,
    // NOTE: the `allowed-tools:` frontmatter key is intentionally NOT parsed. It was
    // never enforced anywhere (the tool set offered to the model is built from the
    // assistant's enabled tools/skills in ChatService, with no per-skill filtering),
    // so surfacing it as a field implied a sandbox boundary that did not exist. There
    // is no clean seam to enforce it: skills are loaded lazily mid-turn via use_skill,
    // while the tool list is fixed for the whole turn. Dropped rather than faked.
    val autoLoad: Boolean = false,
    val autoLoadPath: String? = null,
    val skillDir: File,
) {
    val skillFile: File get() = skillDir.resolve("SKILL.md")
    val skillDirName: String get() = skillDir.name
}

/**
 * Phase 16 audit fix — read-only view of a skill's SKILL.md, returned by
 * [SkillManager.getContent] and surfaced to the LLM via the `skill_get_content` tool.
 *
 * @property contentMd the markdown body with the YAML frontmatter stripped.
 * @property argsSchema optional structured arg description from the `args_schema:`
 * frontmatter key; null when the skill doesn't declare one.
 */
data class SkillContent(
    val name: String,
    val description: String,
    val format: String? = null,
    val sourceLabel: String? = null,
    val contentMd: String,
    val argsSchema: kotlinx.serialization.json.JsonObject? = null,
)
