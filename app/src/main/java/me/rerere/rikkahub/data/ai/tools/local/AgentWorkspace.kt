package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import java.io.File

/**
 * Termux-style sandbox for the on-device agent.
 *
 * The agent's "home" lives in `${context.filesDir}/workspace/`. Tools that take a path
 * argument expand `~` and `~/foo` to that directory before validation, so the LLM can
 * write to a stable, OS-blessed location without knowing the absolute path:
 *
 *   write_text_file(path = "~/learnings/ERRORS.md", content = "...")
 *   list_files(path = "~/skill-cache/")
 *
 * Why this directory:
 *  - `/data/data/<own-package>/files/` has stayed open for app-private writes since
 *    Android 1; immune to scoped-storage tightening across releases.
 *  - PathSafetyGuard's OWN_APP_PREFIXES already allows it; no policy change needed.
 *  - Intentionally excluded from Android Auto Backup (`res/xml/backup_rules.xml` and
 *    `res/xml/data_extraction_rules.xml` deny-by-default, with explicit `workspace/` excludes)
 *    because this tree is large/device-bound and carries agent scratch state. The in-app
 *    backup/restore flow (`BackupManager`) is the supported path and does include `workspace/`
 *    (plus `upload/`, skills, artifacts, drafts and the Bot datastores).
 *
 * This is the agent equivalent of Termux's `$HOME = /data/data/com.termux/files/home/`:
 * private to the agent, no shared-storage permissions required, doesn't pollute
 * `/sdcard/Documents/` with internal scratch files. Files the user should *see* (saved
 * screenshots, exported reports) still belong on `/sdcard/...`.
 */
object AgentWorkspace {
    private const val DIR_NAME = "workspace"

    /** Scratch subdir inside `~`: `~/tmp`. Contents are cleared on app start. */
    const val TMP_DIR_NAME = "tmp"

    /** Runaway task-report dumps: `~/task-reports`, pruned by age on app start. */
    const val TASK_REPORTS_DIR_NAME = "task-reports"

    @Volatile
    private var workspaceDir: File? = null

    /** Wire up at app start (RikkaHubApp.onCreate) — idempotent. */
    fun init(context: Context) {
        val dir = File(context.filesDir, DIR_NAME)
        if (!dir.exists()) dir.mkdirs()
        File(dir, TMP_DIR_NAME).mkdirs()
        workspaceDir = dir
    }

    /** Absolute path of `~`. Throws if [init] hasn't been called yet. */
    fun rootPath(): String = workspaceDir?.absolutePath
        ?: error("AgentWorkspace not initialised — call AgentWorkspace.init(context) first")

    /** `~/tmp`: scratch space for the agent, cleared on every app start. */
    fun tmpDir(): File = File(rootPath(), TMP_DIR_NAME)

    /** `~/task-reports`: runaway task-report dumps, pruned by age on app start. */
    fun taskReportsDir(): File = File(rootPath(), TASK_REPORTS_DIR_NAME)

    /**
     * Expand a tilde-prefixed path to the workspace dir. No-op for everything else.
     *   "~"            → "/data/data/<pkg>/files/workspace"
     *   "~/learnings/" → "/data/data/<pkg>/files/workspace/learnings/"
     *   "/sdcard/x"    → "/sdcard/x"   (unchanged)
     */
    fun expand(raw: String): String {
        if (raw.isEmpty()) return raw
        if (raw == "~") return rootPath()
        if (raw.startsWith("~/")) return rootPath() + raw.removePrefix("~")
        return raw
    }
}
