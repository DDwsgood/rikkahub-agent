package me.rerere.rikkahub.ui.pages.extensions.workspace

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import androidx.core.net.toUri
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.workspace.RootfsPatchOptions
import me.rerere.workspace.RootfsPatcher
import me.rerere.workspace.WorkspaceBindMount
import me.rerere.workspace.WorkspaceTempDirs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap

/**
 * Tracks active interactive PRoot terminal sessions AND a monotonic mount-policy generation
 * per workspace ID.
 *
 * Whenever a mount policy changes (disabling `/shared`, downgrading `/sdcard`, revoking OS
 * storage permissions, or deleting the workspace), [bumpGenerationAndFinishAll] atomically
 * increments the generation and finishes all live PTYs. Any in-flight session built from a
 * stale mount snapshot fails the generation check inside [registerAndStart] and is terminated
 * immediately instead of escaping teardown.
 */
object WorkspaceTerminalRegistry {
    private class WorkspaceTermState {
        var generation: Long = 0L
        val generationFlow = MutableStateFlow(0L)
        val sessions = LinkedHashMap<Any, () -> Unit>()
    }

    private val states = ConcurrentHashMap<String, WorkspaceTermState>()

    private fun stateFor(workspaceId: String): WorkspaceTermState =
        states.computeIfAbsent(workspaceId) { WorkspaceTermState() }

    fun currentGeneration(workspaceId: String): Long {
        val state = stateFor(workspaceId)
        return synchronized(state) { state.generation }
    }

    fun generationFlow(workspaceId: String): StateFlow<Long> =
        stateFor(workspaceId).generationFlow.asStateFlow()

    /**
     * Registers and starts the PTY only if the mount generation still matches. An
     * uninitialized Termux session cannot be attached to a View before this check.
     */
    internal fun registerAndStart(
        workspaceId: String,
        session: TerminalSession,
        expectedGeneration: Long,
        start: () -> Unit,
    ): Boolean = registerAndStartKeyed(
        workspaceId = workspaceId,
        sessionKey = session,
        expectedGeneration = expectedGeneration,
        start = start,
        onFinish = { session.finishIfRunning() },
    )

    /**
     * Keyed variant of [registerAndStart] used by JVM tests to verify generation fencing and
     * finish callbacks without constructing a native [TerminalSession].
     */
    internal fun registerAndStartKeyed(
        workspaceId: String,
        sessionKey: Any,
        expectedGeneration: Long,
        start: () -> Unit,
        onFinish: () -> Unit,
    ): Boolean {
        val state = stateFor(workspaceId)
        return synchronized(state) {
            if (state.generation != expectedGeneration) return@synchronized false
            state.sessions[sessionKey] = onFinish
            start()
            true
        }
    }

    fun unregister(workspaceId: String, session: TerminalSession) {
        unregisterKeyed(workspaceId, session)
    }

    internal fun unregisterKeyed(workspaceId: String, sessionKey: Any) {
        val state = states[workspaceId] ?: return
        synchronized(state) {
            state.sessions.remove(sessionKey)
        }
    }

    /**
     * Atomically advances the mount generation for [workspaceId] and terminates all live
     * sessions registered under previous generations.
     */
    fun bumpGenerationAndFinishAll(workspaceId: String): Long {
        val state = stateFor(workspaceId)
        val toFinish: List<() -> Unit>
        val newGen: Long
        synchronized(state) {
            state.generation += 1L
            newGen = state.generation
            toFinish = state.sessions.values.toList()
            state.sessions.clear()
        }
        state.generationFlow.value = newGen
        for (finish in toFinish) {
            runCatching { finish() }
        }
        return newGen
    }

    fun finishAll(workspaceId: String) {
        bumpGenerationAndFinishAll(workspaceId)
    }

    internal fun resetForTest(workspaceId: String) {
        states.remove(workspaceId)
    }
}

internal fun createWorkspaceTerminalSession(
    context: Context,
    root: String,
    client: TerminalSessionClient,
    bindMounts: List<WorkspaceBindMount> = emptyList(),
    shellCompatibilityMode: Boolean,
): TerminalSession {
    val appContext = context.applicationContext
    val workspaceDir = File(File(appContext.filesDir, "workspaces"), root)
    val filesDir = File(workspaceDir, "files")
    val linuxDir = File(workspaceDir, "linux")
    val tempDir = File(workspaceDir, "tmp")
    val guestTempDir = WorkspaceTempDirs.ensureGuestTempDir(workspaceDir)
    val nativeLibraryDir = File(appContext.applicationInfo.nativeLibraryDir)
    val proot = File(nativeLibraryDir, "libproot_exec.so")
    val loader = File(nativeLibraryDir, "libproot_loader.so")

    val args = mutableListOf(
        "--root-id",
        "--link2symlink",
        "--kill-on-exit",
        "-r",
        linuxDir.absolutePath,
        "-w",
        WORKSPACE_DIR,
        "-b",
        "${filesDir.absolutePath}:$WORKSPACE_DIR",
        // 客机 /tmp -> <workspace>/tmp/guest (与 proot 自身的 PROOT_TMP_DIR 隔离)
        "-b",
        "${guestTempDir.absolutePath}:${WorkspaceTempDirs.GUEST_MOUNT_PATH}",
    )
    if (bindMounts.isNotEmpty()) {
        bindMounts.forEach { mount ->
            if (mount.source.exists()) {
                args += "-b"
                args += "${mount.source.absolutePath}:${mount.target}"
            }
        }
    } else {
        val skillsDir = File(appContext.filesDir, FileFolders.SKILLS).apply { mkdirs() }
        args += "-b"
        args += "${skillsDir.absolutePath}:$SKILLS_DIR"
    }
    listOf("/dev", "/proc", "/sys").forEach { path ->
        if (File(path).exists()) {
            args += "-b"
            args += path
        }
    }
    val hasBinBash = Files.exists(File(linuxDir, "bin/bash").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
    val hasUsrBinBash = Files.exists(File(linuxDir, "usr/bin/bash").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
    val interactiveShell = when {
        hasBinBash -> "/bin/bash"
        hasUsrBinBash -> "/usr/bin/bash"
        else -> "/bin/sh"
    }
    val envBin = if (Files.exists(File(linuxDir, "usr/bin/env").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
        "/usr/bin/env"
    } else if (Files.exists(File(linuxDir, "bin/env").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
        "/bin/env"
    } else {
        "/usr/bin/env"
    }
    args += listOf(
        envBin,
        "-i",
        "HOME=/root",
        "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
        "TERM=xterm-256color",
        "LANG=C.UTF-8",
        "LC_ALL=C.UTF-8",
        "USER=root",
        "SHELL=$interactiveShell",
        // env -i 清空了宿主环境, 交互式 shell 也需要客机内的临时目录约定
        "TMPDIR=${WorkspaceTempDirs.GUEST_MOUNT_PATH}",
        "TEMP=${WorkspaceTempDirs.GUEST_MOUNT_PATH}",
        "TMP=${WorkspaceTempDirs.GUEST_MOUNT_PATH}",
        "XDG_CACHE_HOME=${WorkspaceTempDirs.GUEST_MOUNT_PATH}/${WorkspaceTempDirs.GUEST_CACHE_DIR}",
        "XDG_RUNTIME_DIR=${WorkspaceTempDirs.GUEST_MOUNT_PATH}/${WorkspaceTempDirs.GUEST_RUNTIME_DIR}",
        interactiveShell,
    )

    val env = mutableListOf(
        "PROOT_LOADER=${loader.absolutePath}",
        "PROOT_TMP_DIR=${tempDir.absolutePath}",
        "TMPDIR=${tempDir.absolutePath}",
    )

    if (shellCompatibilityMode) {
        env += "PROOT_NO_SECCOMP=1"
    }

    return TerminalSession(
        proot.absolutePath,
        filesDir.absolutePath,
        args.toTypedArray(),
        env.toTypedArray(),
        2_000,
        client,
    ).apply {
        mSessionName = root
    }
}

internal fun prepareWorkspaceTerminalSession(context: Context, root: String) {
    val appContext = context.applicationContext
    val workspaceDir = File(File(appContext.filesDir, "workspaces"), root)
    val linuxDir = File(workspaceDir, "linux")
    File(workspaceDir, "files").mkdirs()
    WorkspaceTempDirs.ensureGuestTempDir(workspaceDir)
    File(appContext.filesDir, FileFolders.SKILLS).mkdirs()
    RootfsPatcher().patch(
        linuxDir,
        RootfsPatchOptions(nameservers = appContext.activeDnsServers())
    )
}

internal fun workspaceRootfsReady(context: Context, root: String): Boolean {
    val linuxDir = File(File(File(context.applicationContext.filesDir, "workspaces"), root), "linux")
    val sh = File(linuxDir, "bin/sh").toPath()
    return linuxDir.isDirectory && (Files.isRegularFile(sh) || Files.isSymbolicLink(sh))
}

internal class WorkspaceTerminalSessionClient(
    private val context: Context,
    private val onTitleUpdated: (String?) -> Unit,
    private val onFinished: () -> Unit,
) : TerminalSessionClient {
    var terminalView: TerminalView? = null

    override fun onTextChanged(changedSession: TerminalSession) {
        terminalView?.onScreenUpdated()
    }

    override fun onTitleChanged(changedSession: TerminalSession) {
        onTitleUpdated(changedSession.title)
    }

    override fun onSessionFinished(finishedSession: TerminalSession) {
        terminalView?.onScreenUpdated()
        onFinished()
    }

    override fun onCopyTextToClipboard(session: TerminalSession, text: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("terminal", text))
    }

    override fun onPasteTextFromClipboard(session: TerminalSession) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = clipboard.primaryClip
            ?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)
            ?.coerceToText(context)
            ?.toString()
            ?: return
        val bytes = text.toByteArray()
        session.write(bytes, 0, bytes.size)
    }

    override fun onBell(session: TerminalSession) = Unit

    override fun onColorsChanged(session: TerminalSession) {
        terminalView?.invalidate()
    }

    override fun onTerminalCursorStateChange(state: Boolean) {
        terminalView?.invalidate()
    }

    override fun getTerminalCursorStyle(): Int =
        TerminalEmulator.DEFAULT_TERMINAL_CURSOR_STYLE

    override fun logError(tag: String, message: String) {
        Log.e(tag, message)
    }

    override fun logWarn(tag: String, message: String) {
        Log.w(tag, message)
    }

    override fun logInfo(tag: String, message: String) {
        Log.i(tag, message)
    }

    override fun logDebug(tag: String, message: String) {
        Log.d(tag, message)
    }

    override fun logVerbose(tag: String, message: String) {
        Log.v(tag, message)
    }

    override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) {
        Log.e(tag, message, e)
    }

    override fun logStackTrace(tag: String, e: Exception) {
        Log.e(tag, "Terminal error", e)
    }
}

internal class WorkspaceTerminalViewClient(
    private val context: Context,
) : TerminalViewClient {
    var terminalView: TerminalView? = null
    var controlDown: Boolean = false
    var altDown: Boolean = false

    override fun onScale(scale: Float): Float = scale.coerceIn(0.8f, 1.25f)

    override fun onSingleTapUp(e: MotionEvent) {
        if (openUrlAtTap(e)) return
        focusAndShowKeyboard()
    }

    /**
     * 检测点击位置是否落在一个 URL 上, 是则用浏览器打开并返回 true.
     * TerminalView 0.118.0 没有内置链接点击, 这里基于 getColumnAndRow() + 屏幕缓冲文本自行实现,
     * 并通过 getLineWrap() 还原被软换行拆开的长 URL.
     */
    private fun openUrlAtTap(e: MotionEvent): Boolean {
        val view = terminalView ?: return false
        if (view.isSelectingText) return false
        val emulator = view.mEmulator ?: return false
        val screen = emulator.getScreen()
        val columns = emulator.mColumns
        val columnAndRow = view.getColumnAndRow(e, true)
        val column = columnAndRow[0]
        val row = columnAndRow[1]
        val rows = emulator.mRows
        val minAccessibleRow = -screen.activeTranscriptRows
        val maxAccessibleRow = rows - 1
        if (column < 0 || column >= columns) return false
        if (row < minAccessibleRow || row > maxAccessibleRow) return false

        // 向上/向下扩展到完整逻辑行(被软换行拆开的行 mLineWrap 为 true).
        // 限制最多扩展 URL_MAX_WRAP_ROWS 行: 真实 URL 跨不了这么多行, 同时避免连续无换行的
        // 长输出导致单次点击遍历整个 transcript.
        val minRow = (row - URL_MAX_WRAP_ROWS).coerceAtLeast(minAccessibleRow)
        val maxRow = (row + URL_MAX_WRAP_ROWS).coerceAtMost(maxAccessibleRow)
        var startRow = row
        while (startRow > minRow && screen.getLineWrap(startRow - 1)) startRow--
        var endRow = row
        while (endRow < maxRow && screen.getLineWrap(endRow)) endRow++

        val line = StringBuilder()
        var tapIndex = -1
        for (r in startRow..endRow) {
            if (r == row) {
                // 用 [0, column] 这段文本的长度精确换算点击字符在本行内的下标, 避免宽字符错位
                tapIndex = line.length + (screen.getSelectedText(0, r, column, r).length - 1).coerceAtLeast(0)
            }
            line.append(screen.getSelectedText(0, r, columns - 1, r))
        }
        if (tapIndex < 0) return false

        val match = URL_REGEX.findAll(line).firstOrNull { tapIndex in it.range } ?: return false
        val url = match.value.trimEnd(*URL_TRAILING_TRIM)
        return runCatching {
            val intent = Intent(Intent.ACTION_VIEW, url.toUri())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        }.getOrElse {
            Log.w("WorkspaceTerminal", "Failed to open url: $url", it)
            false
        }
    }

    fun focusAndShowKeyboard() {
        val view = terminalView ?: return
        val inputMethodManager = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        view.post {
            view.requestFocus()
            inputMethodManager.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    override fun shouldBackButtonBeMappedToEscape(): Boolean = false

    override fun shouldEnforceCharBasedInput(): Boolean = true

    override fun shouldUseCtrlSpaceWorkaround(): Boolean = false

    override fun isTerminalViewSelected(): Boolean = true

    override fun copyModeChanged(copyMode: Boolean) = Unit

    override fun onKeyDown(keyCode: Int, e: KeyEvent, session: TerminalSession): Boolean = false

    override fun onKeyUp(keyCode: Int, e: KeyEvent): Boolean = false

    override fun onLongPress(event: MotionEvent): Boolean = false

    override fun readControlKey(): Boolean = controlDown

    override fun readAltKey(): Boolean = altDown

    override fun readShiftKey(): Boolean = false

    override fun readFnKey(): Boolean = false

    override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession): Boolean = false

    override fun onEmulatorSet() = Unit

    override fun logError(tag: String, message: String) {
        Log.e(tag, message)
    }

    override fun logWarn(tag: String, message: String) {
        Log.w(tag, message)
    }

    override fun logInfo(tag: String, message: String) {
        Log.i(tag, message)
    }

    override fun logDebug(tag: String, message: String) {
        Log.d(tag, message)
    }

    override fun logVerbose(tag: String, message: String) {
        Log.v(tag, message)
    }

    override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) {
        Log.e(tag, message, e)
    }

    override fun logStackTrace(tag: String, e: Exception) {
        Log.e(tag, "Terminal view error", e)
    }
}

private const val WORKSPACE_DIR = "/workspace"
private const val SKILLS_DIR = "/skills"

// 一个 URL 最多还原跨越的软换行行数(向上/向下各算), 足够覆盖任意真实 URL
private const val URL_MAX_WRAP_ROWS = 50

private val URL_REGEX =
    Regex("""(https?|ftp)://[\w\-._~:/?#\[\]@!$&'()*+,;=%]+""", RegexOption.IGNORE_CASE)

// 终端里 URL 后面常跟标点(行尾句号、被括号包裹等), 打开前去掉这些结尾字符
private val URL_TRAILING_TRIM = charArrayOf('.', ',', ';', ':', '!', '?', ')', ']', '}', '\'', '"')

private fun Context.activeDnsServers(): List<String> {
    val connectivityManager =
        getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return emptyList()
    val network = connectivityManager.activeNetwork ?: return emptyList()
    return connectivityManager.getLinkProperties(network)
        ?.dnsServers
        ?.mapNotNull { it.hostAddress }
        .orEmpty()
}
