package me.rerere.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 客机临时目录约定的 argv 回归测试: proot 前缀里必须把 `<workspace>/tmp/guest` 绑定到客机
 * `/tmp`, 并且 `env -i` 之后必须重新声明 TMPDIR/TEMP/TMP 与 XDG 变量 (env -i 会清空宿主环境)。
 */
class ProotTempMountTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun newContext(): WorkspaceShellContext {
        val workspaceDir = File(tempFolder.root, "ws").apply { mkdirs() }
        val filesDir = File(workspaceDir, "files").apply { mkdirs() }
        val linuxDir = File(workspaceDir, "linux").apply { mkdirs() }
        val tempDir = File(workspaceDir, "tmp").apply { mkdirs() }
        return WorkspaceShellContext(
            root = "ws",
            command = "echo hi",
            cwd = "",
            filesDir = filesDir,
            linuxDir = linuxDir,
            tempDir = tempDir,
            workingDir = filesDir,
            timeoutMillis = 5_000L,
        )
    }

    private fun runner() = ProotShellRunner(File(tempFolder.root, "native-lib"))

    private fun proot() = File(tempFolder.root, "native-lib/libproot_exec.so")

    @Test
    fun `shell command binds guest tmp and exports temp env after env -i`() {
        val context = newContext()
        val command = runner().buildCommand(context, proot())

        val guestTmp = File(context.tempDir, WorkspaceTempDirs.GUEST_DIR).absolutePath
        assertTrue(
            "expected -b <workspace>/tmp/guest:/tmp in $command",
            command.contains("$guestTmp:${WorkspaceTempDirs.GUEST_MOUNT_PATH}"),
        )

        val envIndex = command.indexOf("-i")
        assertTrue(envIndex > 0)
        listOf(
            "TMPDIR=/tmp",
            "TEMP=/tmp",
            "TMP=/tmp",
            "XDG_CACHE_HOME=/tmp/.cache",
            "XDG_RUNTIME_DIR=/tmp/.runtime",
        ).forEach { assignment ->
            assertTrue("missing $assignment", command.indexOf(assignment) > envIndex)
        }
    }

    @Test
    fun `bind mount target root is rejected`() {
        val source = tempFolder.newFolder("bind-src")
        val error = org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            WorkspaceBindMount(source = source, target = "/")
        }
        assertTrue(error.message.orEmpty().contains("root"))
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            WorkspaceBindMount(source = source, target = "///")
        }
    }

    @Test
    fun `proot cwd normalizes dotdot and rejects escape`() {
        val context = newContext()
        val normalized = context.copy(cwd = "a/../b")
        val command = runner().buildCommand(normalized, proot())
        val wIndex = command.indexOf("-w")
        assertTrue(wIndex >= 0)
        assertEquals("/workspace/b", command[wIndex + 1])
        assertTrue(command.contains("cd -- \"\$1\" && eval \"\$2\""))
        assertEquals("/workspace/b", command[command.size - 2])

        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            runner().buildCommand(context.copy(cwd = "../etc"), proot())
        }
    }

    @Test
    fun `workspace is mounted by default and absent when disabled`() {
        val context = newContext()
        val workspaceBind = "${context.filesDir.absolutePath}:/workspace"
        val default = runner().buildCommand(context, proot())
        assertEquals("-b", default[default.indexOf(workspaceBind) - 1])
        assertEquals("/workspace", default[default.indexOf("-w") + 1])

        val scratch = ProotShellRunner(
            nativeLibraryDir = File(tempFolder.root, "native-lib"),
            mountWorkspace = false,
        ).buildCommand(context, proot())
        val guestTmp = File(context.tempDir, WorkspaceTempDirs.GUEST_DIR).absolutePath
        assertEquals("-b", scratch[scratch.indexOf("$guestTmp:/tmp") - 1])
        assertEquals("/tmp", scratch[scratch.indexOf("-w") + 1])
        assertEquals("/tmp", scratch[scratch.size - 2])
        assertTrue(scratch.none { it.contains("/workspace") || it.contains(context.filesDir.absolutePath) })
    }

    @Test
    fun `structured command exports temp env and keeps user overrides last`() {
        val context = newContext()
        val command = runner().buildStructuredCommand(
            context = context,
            proot = proot(),
            args = listOf("--stdio"),
            extraEnv = mapOf("TMPDIR" to "/custom-tmp"),
        )

        assertEquals(1, command.count { it.startsWith("TMPDIR=/tmp") })
        assertEquals(1, command.count { it.startsWith("TMPDIR=/custom-tmp") })
        assertTrue(command.indexOf("TMPDIR=/custom-tmp") > command.indexOf("TMPDIR=/tmp"))
        assertTrue(command.contains("XDG_RUNTIME_DIR=/tmp/.runtime"))

        val guestTmp = File(context.tempDir, WorkspaceTempDirs.GUEST_DIR).absolutePath
        assertTrue(command.contains("$guestTmp:${WorkspaceTempDirs.GUEST_MOUNT_PATH}"))
    }

    @Test
    fun `context mountWorkspace false overrides guest tmp and allows shadowing workspace plus runtime dirs`() {
        val context = newContext()
        val taskTmp = tempFolder.newFolder("task-guest-tmp")
        val denyDir = tempFolder.newFolder("task-deny")
        val varLog = tempFolder.newFolder("task-var-log")
        val homeDir = tempFolder.newFolder("task-home")
        val restricted = context.copy(
            mountWorkspace = false,
            guestTempDirOverride = taskTmp,
            bindMounts = listOf(
                WorkspaceBindMount(source = denyDir, target = "/workspace"),
                WorkspaceBindMount(source = homeDir, target = "/root"),
                WorkspaceBindMount(source = varLog, target = "/var/log"),
            ),
        )
        val command = runner().buildCommand(restricted, proot())

        assertTrue(command.contains("${taskTmp.absolutePath}:/tmp"))
        assertTrue(command.contains("${denyDir.absolutePath}:/workspace"))
        assertTrue(command.contains("${homeDir.absolutePath}:/root"))
        assertTrue(command.contains("${varLog.absolutePath}:/var/log"))
        assertEquals("/tmp", command[command.indexOf("-w") + 1])
        assertEquals("/tmp", command[command.size - 2])
        assertTrue(command.none { it.contains(context.filesDir.absolutePath) })
    }

    @Test
    fun `restricted no-deref mode suffixes guest bind targets with bang`() {
        val context = newContext()
        val taskTmp = tempFolder.newFolder("task-guest-tmp-nd")
        val denyDir = tempFolder.newFolder("task-deny-nd")
        val restricted = context.copy(
            mountWorkspace = false,
            guestTempDirOverride = taskTmp,
            noDerefGuestTempBind = true,
            bindMounts = listOf(
                WorkspaceBindMount(
                    source = denyDir,
                    target = "/workspace",
                    noDerefGuestTarget = true,
                ),
            ),
        )
        val command = runner().buildCommand(restricted, proot())
        assertTrue(command.contains("${taskTmp.absolutePath}:/tmp!"))
        assertTrue(command.contains("${denyDir.absolutePath}:/workspace!"))
    }
}
