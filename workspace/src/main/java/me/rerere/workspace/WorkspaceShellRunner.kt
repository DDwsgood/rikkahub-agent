package me.rerere.workspace

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit

interface WorkspaceShellRunner {
    fun execute(context: WorkspaceShellContext): WorkspaceCommandResult

    /**
     * Launch [context.command] as a live process for background use. The returned
     * Process is NOT waited on and NOT timed out; the caller owns draining and
     * lifecycle. [context.timeoutMillis] and [context.stdin] are ignored.
     * Throws IllegalStateException on setup failure (rootfs / proot / loader missing).
     */
    fun start(context: WorkspaceShellContext): Process

    /**
     * Launch [context.command] (the executable) with a structured argv list — no shell
     * evaluation — merging [extraEnv] into the process environment. Used by long-lived
     * duplex processes (e.g. stdio MCP servers) where the parent reads/writes the
     * child's stdin/stdout as a byte channel. [context.command] must resolve either as
     * an absolute path or via the child's PATH. Throws IllegalStateException on setup
     * failure (rootfs / proot / loader missing).
     *
     * The default implementation execs the command directly on the host.
     * [ProotShellRunner] overrides it to run inside the proot rootfs.
     */
    fun startStructured(
        context: WorkspaceShellContext,
        args: List<String>,
        extraEnv: Map<String, String>,
    ): Process =
        ProcessBuilder(listOf(context.command) + args)
            .directory(context.workingDir)
            .redirectErrorStream(false)
            .apply { extraEnv.forEach { (k, v) -> environment()[k] = v } }
            .start()
}

data class WorkspaceShellContext(
    val root: String,
    val command: String,
    val cwd: String,
    val filesDir: File,
    val linuxDir: File,
    /** 宿主暂存目录 `<workspace>/tmp` (proot 的 PROOT_TMP_DIR); 客机 `/tmp` 默认绑定其下的 `guest/`。 */
    val tempDir: File,
    val workingDir: File,
    val timeoutMillis: Long,
    val stdin: ByteArray? = null,
    val bindMounts: List<WorkspaceBindMount> = emptyList(),
    val shellCompatibilityMode: Boolean = false,
    /** 为 false 时不挂载 `/workspace`，客机工作目录基准切到 `/tmp`。 */
    val mountWorkspace: Boolean = true,
    /** 可选覆盖客机 `/tmp` 的宿主机目录（用于按任务隔离的受限 Shell）。 */
    val guestTempDirOverride: File? = null,
    /**
     * When true, the runner must NOT run [RootfsPatcher] against the shared rootfs before
     * launch. Restricted task shells overlay a task-private `/etc` and patch that instead.
     */
    val skipRootfsPatch: Boolean = false,
    /** When true, bind guest `/tmp` with `!` so a symlinked rootfs `/tmp` is not dereferenced. */
    val noDerefGuestTempBind: Boolean = false,
    /**
     * Trusted task-private host root that must contain non-device restricted bind sources.
     * When null, restricted launches use the parent of the validated guest temp directory
     * (the task layout base) as the allowed source root.
     */
    val allowedSourceRoot: File? = null,
    /** Explicitly share the ordinary rootfs, kernel mounts and /tmp, omitting worker data mounts. */
    val sharedWorker: Boolean = false,
) {
    init {
        if (sharedWorker) {
            require(!mountWorkspace && !skipRootfsPatch && guestTempDirOverride == null)
            require(bindMounts.none { it.isWorkerDataMount() })
        }
    }
}

internal fun WorkspaceBindMount.isWorkerDataMount(): Boolean {
    val path = File(target.removeSuffix("!")).toPath().normalize().toString()
    return path == "/workspace" || path.startsWith("/workspace/") || path == "/sdcard" || path.startsWith("/sdcard/")
}

class HostShellRunner : WorkspaceShellRunner {
    override fun execute(context: WorkspaceShellContext): WorkspaceCommandResult {
        val process = newProcessBuilder(context).start()
        return process.readResult(context.timeoutMillis, context.stdin)
    }

    override fun start(context: WorkspaceShellContext): Process =
        newProcessBuilder(context).start()

    private fun newProcessBuilder(context: WorkspaceShellContext): ProcessBuilder =
        ProcessBuilder(defaultShell(), "-c", context.command)
            .directory(context.workingDir)
            .redirectErrorStream(false)

    private fun defaultShell(): String =
        if (File("/system/bin/sh").exists()) "/system/bin/sh" else "/bin/sh"
}

// 单个流保留的最大 UTF-8 字节数, 防止命令疯狂输出导致 OOM 或撑爆 LLM 上下文
const val MAX_OUTPUT_CHARS = 128 * 1024
const val MAX_OUTPUT_BYTES = 128 * 1024

fun Process.readResult(
    timeoutMillis: Long,
    stdin: ByteArray? = null,
    maxStdoutBytes: Int = MAX_OUTPUT_BYTES,
    maxStderrBytes: Int = MAX_OUTPUT_BYTES,
): WorkspaceCommandResult {
    val stdout = StreamCollector(inputStream, maxBytes = maxStdoutBytes.coerceAtLeast(1))
    val stderr = StreamCollector(errorStream, maxBytes = maxStderrBytes.coerceAtLeast(1))
    val stdinWriter = stdin?.let { bytes -> StreamWriter(outputStream, bytes) }
    if (stdinWriter == null) {
        // 没有 stdin 输入时立即关闭管道, 让子进程读到 EOF;
        // 否则 cat/gh/kubectl 等按 isatty 判断的工具会把这根永不写入的管道当成待输入流而永久阻塞
        try {
            outputStream.close()
        } catch (_: IOException) {
            // 子进程已提前退出导致管道关闭, 忽略
        }
    }
    try {
        val finished = waitFor(timeoutMillis, TimeUnit.MILLISECONDS)
        if (!finished) {
            // 只杀直接子进程会让 proot/孙进程逃逸, 统一走进程树终止
            terminateProcessTree(this)
        }
        stdinWriter?.join(1_000)
        stdout.join(1_000)
        stderr.join(1_000)
        return WorkspaceCommandResult(
            exitCode = if (finished) exitValue() else -1,
            stdout = stdout.text(),
            stderr = stderr.text(),
            timedOut = !finished,
            truncated = stdout.truncated || stderr.truncated,
        )
    } catch (e: InterruptedException) {
        // 调用方线程被中断（如协程取消时的 runInterruptible），杀掉进程避免命令继续执行
        terminateProcessTree(this)
        // 进程被杀后 stdout/stderr 会关闭, 这里 join 回收两个采集线程, 避免每次取消泄漏一对线程
        stdinWriter?.join(1_000)
        stdout.join(1_000)
        stderr.join(1_000)
        throw e
    }
}

private class StreamWriter(
    private val stream: java.io.OutputStream,
    private val bytes: ByteArray,
) {
    private val thread = Thread {
        try {
            stream.use { output ->
                output.write(bytes)
                output.flush()
            }
        } catch (_: IOException) {
            // 子进程提前退出或被强杀时 stdin 可能关闭, 忽略即可, 退出状态会由进程本身返回
        }
    }.apply {
        isDaemon = true
        start()
    }

    fun join(millis: Long) = thread.join(millis)
}

private class StreamCollector(
    stream: InputStream,
    private val maxBytes: Int = MAX_OUTPUT_BYTES,
) {
    private val builder = StringBuilder()
    private var usedBytes = 0

    @Volatile
    var truncated = false
        private set

    private fun utf8Bytes(codePoint: Int): Int = when {
        codePoint <= 0x7F -> 1
        codePoint <= 0x7FF -> 2
        codePoint <= 0xFFFF -> 3
        else -> 4
    }

    private val thread = Thread {
        try {
            stream.bufferedReader(Charsets.UTF_8).use { reader ->
                val buffer = CharArray(4096)
                var pendingHighSurrogate: Char? = null
                while (true) {
                    val read = reader.read(buffer)
                    if (read < 0) break
                    // 超出上限后继续读到 EOF 并丢弃，否则管道写满会阻塞子进程导致其无法退出
                    if (truncated) continue
                    synchronized(builder) {
                        var i = 0
                        while (i < read && !truncated) {
                            val ch = buffer[i++]
                            val pending = pendingHighSurrogate
                            if (pending != null) {
                                pendingHighSurrogate = null
                                if (ch.isLowSurrogate()) {
                                    if (usedBytes + 4 <= maxBytes) {
                                        builder.append(pending)
                                        builder.append(ch)
                                        usedBytes += 4
                                    } else {
                                        truncated = true
                                    }
                                    continue
                                } else {
                                    // Unpaired high surrogate (3 bytes in UTF-8 replacement)
                                    if (usedBytes + 3 <= maxBytes) {
                                        builder.append(pending)
                                        usedBytes += 3
                                    } else {
                                        truncated = true
                                        break
                                    }
                                }
                            }
                            if (ch.isHighSurrogate()) {
                                pendingHighSurrogate = ch
                                continue
                            }
                            val need = utf8Bytes(ch.code)
                            if (usedBytes + need <= maxBytes) {
                                builder.append(ch)
                                usedBytes += need
                            } else {
                                truncated = true
                            }
                        }
                    }
                }
                val dangling = pendingHighSurrogate
                if (dangling != null && !truncated) {
                    synchronized(builder) {
                        if (usedBytes + 3 <= maxBytes) {
                            builder.append(dangling)
                            usedBytes += 3
                        } else {
                            truncated = true
                        }
                    }
                }
            }
        } catch (_: IOException) {
            // 进程被强杀（超时/取消）时流会被关闭，阻塞中的 read 会抛 InterruptedIOException 等，
            // 保留已读取的内容即可；不能让异常逃逸，否则会触发线程默认异常处理导致应用崩溃
        }
    }.apply {
        // 设为 daemon: 即使 proot grandchild 残留 fd 导致 read() 永久阻塞, 也不会阻止 JVM 退出
        isDaemon = true
        start()
    }

    fun join(millis: Long) = thread.join(millis)

    fun text(): String = synchronized(builder) { builder.toString() }
}
