package me.rerere.rikkahub.data.ai.tools

/**
 * Deliberately permissive path-aware guard for shell tools (`workspace_shell`,
 * `workspace_run_background`, `termux_run_command`).
 *
 * Design principle: **zero false positives on legitimate or user-authorized work**.
 * Normal workspace files (`/workspace`, `/skills`, `/upload`, `/tool_outputs`), temporary
 * files (`/tmp`), Termux `$HOME`, and mounted `/sdcard` operations (governed separately by
 * [WorkspaceSdcardGuard]) are ALWAYS allowed.
 *
 * Inside RikkaHub's own Android private app data directory (`/data/data/excp.rikkahub*` or
 * `/data/user/<n>/excp.rikkahub*`), ONLY explicitly safe non-secret subtrees are permitted
 * (`files/workspaces`, `files/skills`, `files/upload`, `files/tool_outputs`, `cache`).
 * Bare package-root access (e.g. `tar`, `grep -r`, `cd` into the app root) and all secret
 * stores (`databases`, `shared_prefs`, `files/datastore`, `files/chat_drafts`,
 * `files/browser-profile`, `no_backup`, globs) are blocked even across shell quoting,
 * backslash escaping, variable assignments, or `..` traversal.
 */
object WorkspacePathGuard {

    private val APP_PACKAGE_ROOT_REGEX = Regex(
        """^/data/(?:data|user/\d+)/excp\.rikkahub(?:\.bot)?(?:\.debug)?(?:/(.*))?$""",
        RegexOption.IGNORE_CASE,
    )

    private val ALLOWED_APP_PRIVATE_SUBTREES = listOf(
        "files/workspaces",
        "files/skills",
        "files/upload",
        "files/tool_outputs",
        "cache",
    )

    /**
     * Inspects a shell command string and returns a block reason ONLY if any shell word
     * references RikkaHub's own private app directory outside [ALLOWED_APP_PRIVATE_SUBTREES].
     * Returns `null` for all normal workspace / sdcard / tmp / Termux commands.
     */
    fun checkShellCommand(command: String?): String? {
        if (command.isNullOrBlank()) return null
        for (word in extractUnquotedShellWords(command)) {
            checkShellWord(word)?.let { return it }
        }
        return null
    }

    private val RESTRICTED_MAGIC_PATH_REGEX = Regex(
        """(?i)(?:^|/)(?:proc/(?:(?:self|thread-self|\d+)/(?:root|cwd|fd|exe)|(?:root|cwd|fd|exe))(?:/|$)|dev/(?:fd|stdin|stdout|stderr|core)(?:/|$))""",
    )

    /**
     * Defense-in-depth check for restricted task shells (not a security boundary by itself;
     * PRoot hides host `/proc`, `/sys`, and magic `/dev` links). Blocks explicit or relative
     * references to procfs/devfs magic-link escape paths after POSIX-normalizing each shell word
     * (collapsing repeated slashes, dropping `.`, resolving `..` with a segment stack); this may
     * also match a plain URL containing such a path, which is acceptable. The top-level
     * `/proc/<magic>` alternative catches paths whose magic ancestor was collapsed by `..`.
     * The lightweight word splitter decodes POSIX quotes/backslash escapes but does not decode
     * ANSI-C `$'...'` quoting; this guard stays defense-in-depth only.
     */
    fun checkRestrictedShellCommand(command: String?): String? {
        checkShellCommand(command)?.let { return it }
        if (command.isNullOrBlank()) return null
        for (word in extractUnquotedShellWords(command)) {
            val normalized = normalizePathTextForGuard(word)
            val dotCollapsed = collapseSlashesAndDotsForGuard(word)
            if (RESTRICTED_MAGIC_PATH_REGEX.containsMatchIn(normalized) ||
                RESTRICTED_MAGIC_PATH_REGEX.containsMatchIn(dotCollapsed)
            ) {
                return "hardline:restricted_proc_magic_link_access ($word is unavailable in the restricted shell)"
            }
        }
        return null
    }

    private fun normalizePathTextForGuard(text: String): String {
        val absolute = text.startsWith("/")
        val segments = ArrayDeque<String>()
        for (segment in text.split('/')) {
            when (segment) {
                "", "." -> continue
                ".." -> if (segments.isNotEmpty()) segments.removeLast()
                else -> segments.addLast(segment)
            }
        }
        val joined = segments.joinToString("/")
        return if (absolute) "/$joined" else joined
    }

    /**
     * Preserves the historical fail-closed match for paths that contain a magic-link prefix
     * followed by later `..` segments (e.g. `/proc/self/cwd/../../files`) even though POSIX
     * resolution would pop the magic component.
     */
    private fun collapseSlashesAndDotsForGuard(text: String): String {
        var normalized = text.replace(Regex("/{2,}"), "/")
        normalized = normalized.replace(Regex("/\\.(?=/|$)"), "/")
        return normalized.replace(Regex("/{2,}"), "/")
    }

    /**
     * Checks a single absolute path after normalizing `.` and `..` segments.
     */
    fun checkPath(path: String?): String? {
        if (path.isNullOrBlank() || !path.startsWith("/")) return null
        val normalized = normalizePosixPath(path)
        val match = APP_PACKAGE_ROOT_REGEX.matchEntire(normalized) ?: return null
        val subPath = match.groupValues[1].trimStart('/').lowercase()
        if (subPath.isEmpty()) {
            return "hardline:app_private_store_access (bare app-private data root is protected)"
        }
        val allowed = ALLOWED_APP_PRIVATE_SUBTREES.any { safe ->
            subPath == safe || subPath.startsWith("$safe/")
        }
        if (allowed) return null
        return "hardline:app_private_store_access ($subPath is inside RikkaHub's protected app-private directory)"
    }

    private fun checkShellWord(word: String): String? {
        val cleaned = word.trimEnd(',', ':', ';', ')', ']', '}')
        if (cleaned.startsWith("/")) {
            checkPath(cleaned)?.let { return it }
        }
        // Handle assignments (`P=/data/data/excp.rikkahub`), flags (`--dir=/data/...`),
        // or tar/rsync prefixes (`file:/data/...`).
        val eqIdx = cleaned.indexOf('=')
        if (eqIdx in 0 until cleaned.length - 1) {
            val rhs = cleaned.substring(eqIdx + 1)
            if (rhs.startsWith("/")) {
                checkPath(rhs)?.let { return it }
            }
        }
        val slashIdx = cleaned.indexOf("/data/")
        if (slashIdx > 0) {
            checkPath(cleaned.substring(slashIdx))?.let { return it }
        }
        return null
    }

    /**
     * Parses shell words while stripping POSIX single quotes, double quotes, and backslash
     * escapes (`data\bases` -> `databases`, `"/data/.../""databases"` -> `/data/.../databases`).
     */
    internal fun extractUnquotedShellWords(command: String): List<String> {
        val words = mutableListOf<String>()
        val current = StringBuilder()
        var inSingle = false
        var inDouble = false
        var i = 0

        fun flush() {
            if (current.isNotEmpty()) {
                words += current.toString()
                current.setLength(0)
            }
        }

        while (i < command.length) {
            val c = command[i]
            when {
                inSingle -> {
                    if (c == '\'') {
                        inSingle = false
                    } else {
                        current.append(c)
                    }
                    i++
                }
                inDouble -> {
                    when {
                        c == '"' -> {
                            inDouble = false
                            i++
                        }
                        c == '\\' && i + 1 < command.length -> {
                            current.append(command[i + 1])
                            i += 2
                        }
                        else -> {
                            current.append(c)
                            i++
                        }
                    }
                }
                else -> {
                    when {
                        c == '\'' -> {
                            inSingle = true
                            i++
                        }
                        c == '"' -> {
                            inDouble = true
                            i++
                        }
                        c == '\\' && i + 1 < command.length -> {
                            current.append(command[i + 1])
                            i += 2
                        }
                        c.isWhitespace() || c in charArrayOf(';', '|', '&', '(', ')', '<', '>', '`') -> {
                            flush()
                            i++
                        }
                        else -> {
                            current.append(c)
                            i++
                        }
                    }
                }
            }
        }
        flush()
        return words
    }

    internal fun normalizePosixPath(raw: String): String {
        val parts = ArrayDeque<String>()
        for (segment in raw.split('/')) {
            when (segment) {
                "", "." -> continue
                ".." -> if (parts.isNotEmpty()) parts.removeLast()
                else -> parts.addLast(segment)
            }
        }
        return "/" + parts.joinToString("/")
    }
}
