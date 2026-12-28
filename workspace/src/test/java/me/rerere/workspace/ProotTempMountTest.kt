package me.rerere.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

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

    private data class RestrictedShellFixture(
        val context: WorkspaceShellContext,
        val procDir: File,
        val sysDir: File,
        val devDir: File,
    )

    private fun restrictedFixture(
        context: WorkspaceShellContext,
        extraMounts: List<WorkspaceBindMount> = emptyList(),
    ): RestrictedShellFixture {
        if (context.guestTempDirOverride == null) {
            File(context.tempDir, WorkspaceTempDirs.GUEST_DIR).mkdirs()
        }
        val procDir = tempFolder.newFolder("shadow-proc-${System.nanoTime()}")
        val sysDir = tempFolder.newFolder("shadow-sys-${System.nanoTime()}")
        val devDir = tempFolder.newFolder("shadow-dev-${System.nanoTime()}")
        val etcDir = tempFolder.newFolder("shadow-etc-${System.nanoTime()}")
        val rootDir = tempFolder.newFolder("shadow-root-${System.nanoTime()}")
        val homeDir = tempFolder.newFolder("shadow-home-${System.nanoTime()}")
        val varDir = tempFolder.newFolder("shadow-var-${System.nanoTime()}")
        val workspaceDir = tempFolder.newFolder("shadow-workspace-${System.nanoTime()}")
        // Mirror production ScratchDirLayout: allowed host device nodes are the only host
        // sources permitted in restricted mode; all other sources are task-private dirs.
        val deviceMounts = listOf("null", "zero", "random", "urandom").map { name ->
            val source = File("/dev", name)
            check(source.exists()) { "Test host must provide ${source.absolutePath}" }
            WorkspaceBindMount(
                source = source,
                target = "/dev/$name",
                noDerefGuestTarget = true,
                required = true,
                sourceMustBeDirectory = false,
            )
        }
        val mountsByTarget = linkedMapOf<String, WorkspaceBindMount>()
        fun addMount(mount: WorkspaceBindMount) {
            mountsByTarget[mount.target] = mount
        }
        listOf(
            WorkspaceBindMount(procDir, "/proc", noDerefGuestTarget = true, required = true),
            WorkspaceBindMount(sysDir, "/sys", noDerefGuestTarget = true, required = true),
            WorkspaceBindMount(devDir, "/dev", noDerefGuestTarget = true, required = true),
            WorkspaceBindMount(etcDir, "/etc", noDerefGuestTarget = true, required = true),
            WorkspaceBindMount(rootDir, "/root", noDerefGuestTarget = true, required = true),
            WorkspaceBindMount(homeDir, "/home", noDerefGuestTarget = true, required = true),
            WorkspaceBindMount(varDir, "/var", noDerefGuestTarget = true, required = true),
            WorkspaceBindMount(workspaceDir, "/workspace", noDerefGuestTarget = true, required = true),
        ).forEach(::addMount)
        deviceMounts.forEach(::addMount)
        extraMounts.forEach(::addMount)
        val restricted = context.copy(
            mountWorkspace = false,
            bindMounts = mountsByTarget.values.toList(),
            allowedSourceRoot = tempFolder.root,
        )
        return RestrictedShellFixture(
            context = restricted,
            procDir = procDir,
            sysDir = sysDir,
            devDir = devDir,
        )
    }

    private fun restrictedContext(
        context: WorkspaceShellContext,
        extraMounts: List<WorkspaceBindMount> = emptyList(),
    ): WorkspaceShellContext = restrictedFixture(context, extraMounts).context

    private fun bindSpecs(command: List<String>): List<String> =
        command.windowed(2).filter { it[0] == "-b" }.map { it[1] }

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
        // Normal workspace shells bind host kernel dirs with no-deref targets so a rootfs
        // symlink at /dev, /proc, or /sys cannot redirect them.
        val defaultSpecs = bindSpecs(default)
        for (kernelPath in WorkspaceManager.KERNEL_FS_MOUNTS) {
            if (File(kernelPath).exists()) {
                assertTrue("expected noDeref kernel bind for $kernelPath in $defaultSpecs",
                    defaultSpecs.contains("$kernelPath:$kernelPath!"))
            }
        }

        val scratchContext = restrictedContext(context)
        val scratch = ProotShellRunner(
            nativeLibraryDir = File(tempFolder.root, "native-lib"),
            mountWorkspace = false,
        ).buildCommand(scratchContext, proot())
        val guestTmp = File(context.tempDir, WorkspaceTempDirs.GUEST_DIR).absolutePath
        assertEquals("-b", scratch[scratch.indexOf("$guestTmp:/tmp!") - 1])
        assertEquals("/tmp", scratch[scratch.indexOf("-w") + 1])
        assertEquals("/tmp", scratch[scratch.size - 2])
        assertTrue(scratch.none { it.contains(context.filesDir.absolutePath) })
        assertTrue(scratch.none { it.contains("${context.filesDir.absolutePath}:/workspace") })
        val scratchSpecs = bindSpecs(scratch)
        assertTrue("restricted shell must not bind host /proc: $scratchSpecs",
            scratchSpecs.none { it == "/proc" || it.startsWith("/proc:") })
        assertTrue("restricted shell must not bind host /sys: $scratchSpecs",
            scratchSpecs.none { it == "/sys" || it.startsWith("/sys:") })
        assertTrue("restricted shell must not bind host /dev dir: $scratchSpecs",
            scratchSpecs.none { it == "/dev" || it == "/dev:/dev!" || it.startsWith("/dev:/") })
        assertTrue("restricted shell must shadow /proc,/sys,/dev with noDeref",
            scratchSpecs.any { it.endsWith(":/proc!") } &&
                scratchSpecs.any { it.endsWith(":/sys!") } &&
                scratchSpecs.any { it.endsWith(":/dev!") })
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
        val restricted = restrictedContext(
            context.copy(guestTempDirOverride = taskTmp),
            extraMounts = listOf(
                WorkspaceBindMount(source = denyDir, target = "/workspace"),
                WorkspaceBindMount(source = homeDir, target = "/root"),
                WorkspaceBindMount(source = varLog, target = "/var/log"),
            ),
        )
        val command = runner().buildCommand(restricted, proot())

        assertTrue(command.contains("${taskTmp.absolutePath}:/tmp!"))
        assertTrue(command.contains("${denyDir.absolutePath}:/workspace!"))
        assertTrue(command.contains("${homeDir.absolutePath}:/root!"))
        assertTrue(command.contains("${varLog.absolutePath}:/var/log!"))
        assertEquals("/tmp", command[command.indexOf("-w") + 1])
        assertEquals("/tmp", command[command.size - 2])
        assertTrue(command.none { it.contains(context.filesDir.absolutePath) })
    }

    @Test
    fun `restricted no-deref mode suffixes guest bind targets with bang`() {
        val context = newContext()
        val taskTmp = tempFolder.newFolder("task-guest-tmp-nd")
        val denyDir = tempFolder.newFolder("task-deny-nd")
        val fixture = restrictedFixture(
            context.copy(guestTempDirOverride = taskTmp),
            extraMounts = listOf(
                WorkspaceBindMount(
                    source = denyDir,
                    target = "/workspace",
                    noDerefGuestTarget = true,
                ),
            ),
        )
        val command = runner().buildCommand(fixture.context, proot())
        val specs = bindSpecs(command)
        assertTrue(command.contains("${taskTmp.absolutePath}:/tmp!"))
        assertTrue(command.contains("${denyDir.absolutePath}:/workspace!"))
        assertTrue(
            "expected task-private /proc shadow bind in $specs",
            specs.contains("${fixture.procDir.absolutePath}:/proc!"),
        )
        assertTrue(
            "expected task-private /sys shadow bind in $specs",
            specs.contains("${fixture.sysDir.absolutePath}:/sys!"),
        )
        assertTrue(
            "expected task-private /dev shadow bind in $specs",
            specs.contains("${fixture.devDir.absolutePath}:/dev!"),
        )
        for (name in listOf("null", "zero", "random", "urandom")) {
            assertTrue(
                "expected allowed safe device file-bind /dev/$name in $specs",
                specs.contains("/dev/$name:/dev/$name!"),
            )
        }
        assertTrue(
            "restricted shell must not bind host /proc,/sys,/dev dirs: $specs",
            specs.none {
                it == "/proc" || it.startsWith("/proc:") ||
                    it == "/sys" || it.startsWith("/sys:") ||
                    it == "/dev" || it == "/dev:/dev!" || it.startsWith("/dev:/")
            },
        )
        assertTrue(
            "all restricted bind targets must be noDeref-suffixed with bang: $specs",
            specs.all { spec ->
                val target = spec.substringAfter(':', "")
                target.isNotEmpty() && target.endsWith("!")
            },
        )
    }

    @Test
    fun `restricted launch refuses missing or symlinked required bind sources`() {
        val context = newContext()
        val taskTmp = tempFolder.newFolder("task-guest-tmp-sec")
        val missing = File(tempFolder.root, "missing-required-dir")
        val missingContext = restrictedContext(
            context.copy(guestTempDirOverride = taskTmp),
            extraMounts = listOf(
                WorkspaceBindMount(source = missing, target = "/etc", noDerefGuestTarget = true, required = true),
            ),
        )
        org.junit.Assert.assertThrows(WorkspaceShellSecurityException::class.java) {
            runner().buildCommand(missingContext, proot())
        }

        val outside = tempFolder.newFolder("outside-target")
        val link = File(tempFolder.root, "symlink-required-dir")
        java.nio.file.Files.createSymbolicLink(link.toPath(), outside.toPath())
        val symlinkContext = restrictedContext(
            context.copy(guestTempDirOverride = taskTmp),
            extraMounts = listOf(
                WorkspaceBindMount(source = link, target = "/var", noDerefGuestTarget = true, required = true),
            ),
        )
        org.junit.Assert.assertThrows(WorkspaceShellSecurityException::class.java) {
            runner().buildCommand(symlinkContext, proot())
        }
    }

    @Test
    fun `restricted launch refuses to start without task-private proc sys dev shadows`() {
        val context = newContext()
        val taskTmp = tempFolder.newFolder("task-guest-tmp-no-shadow")
        val denyDir = tempFolder.newFolder("task-deny-no-shadow")
        val restricted = context.copy(
            mountWorkspace = false,
            guestTempDirOverride = taskTmp,
            bindMounts = listOf(
                WorkspaceBindMount(denyDir, "/workspace", noDerefGuestTarget = true, required = true),
            ),
        )
        val error = org.junit.Assert.assertThrows(WorkspaceShellSecurityException::class.java) {
            runner().buildCommand(restricted, proot())
        }
        assertTrue(error.message.orEmpty().contains("/proc"))
    }

    @Test
    fun `restricted launch rejects host proc sys and unsafe dev bind sources`() {
        val context = newContext()
        val taskTmp = tempFolder.newFolder("task-guest-tmp-host-kernel")
        for (badSource in listOf("/proc", "/sys", "/dev/fd")) {
            val restricted = restrictedContext(
                context.copy(guestTempDirOverride = taskTmp),
                extraMounts = listOf(
                    WorkspaceBindMount(
                        source = File(badSource),
                        target = "/etc",
                        noDerefGuestTarget = true,
                        required = true,
                        sourceMustBeDirectory = badSource != "/dev/fd",
                    ),
                ),
            )
            org.junit.Assert.assertThrows(WorkspaceShellSecurityException::class.java) {
                runner().buildCommand(restricted, proot())
            }
        }
    }

    @Test
    fun `restricted launch rejects malformed and normalized bind targets`() {
        val context = newContext()
        val taskTmp = tempFolder.newFolder("task-guest-tmp-bad-target")
        val base = restrictedFixture(context.copy(guestTempDirOverride = taskTmp)).context
        val source = tempFolder.newFolder("bad-target-source")
        for (badTarget in listOf("/tmp/../proc", "/proc//", "/proc/./self", "/dev//fd", "/dev/fd/3")) {
            val restricted = base.copy(
                bindMounts = base.bindMounts + WorkspaceBindMount(
                    source = source,
                    target = badTarget,
                    noDerefGuestTarget = true,
                    required = true,
                ),
            )
            org.junit.Assert.assertThrows(WorkspaceShellSecurityException::class.java) {
                runner().buildCommand(restricted, proot())
            }
        }
    }

    @Test
    fun `restricted launch rejects bind source with symlink ancestor or outside task root`() {
        val context = newContext()
        val taskTmp = tempFolder.newFolder("task-guest-tmp-src-link")
        val base = restrictedFixture(context.copy(guestTempDirOverride = taskTmp)).context
        val linkToProc = File(tempFolder.root, "link-to-proc")
        Files.createSymbolicLink(linkToProc.toPath(), File("/proc").toPath())
        val procSymlinkedSource = File(linkToProc, "sys")
        assertTrue("test host must provide /proc/sys", File("/proc/sys").isDirectory)
        val symlinkAncestorContext = base.copy(
            bindMounts = base.bindMounts + WorkspaceBindMount(
                source = procSymlinkedSource,
                target = "/etc",
                noDerefGuestTarget = true,
                required = true,
            ),
        )
        org.junit.Assert.assertThrows(WorkspaceShellSecurityException::class.java) {
            runner().buildCommand(symlinkAncestorContext, proot())
        }

        val outsideRootContext = base.copy(
            bindMounts = base.bindMounts + WorkspaceBindMount(
                source = File("/etc"),
                target = "/etc",
                noDerefGuestTarget = true,
                required = true,
            ),
        )
        org.junit.Assert.assertThrows(WorkspaceShellSecurityException::class.java) {
            runner().buildCommand(outsideRootContext, proot())
        }
    }

    @Test
    fun `restricted launch refuses missing private overlays and missing guest tmp`() {
        val context = newContext()
        val taskTmp = tempFolder.newFolder("task-guest-tmp-missing-overlay")
        val base = restrictedFixture(context.copy(guestTempDirOverride = taskTmp)).context
        val withoutEtc = base.copy(
            bindMounts = base.bindMounts.filterNot { it.target.trimEnd('/') == "/etc" },
        )
        val etcError = org.junit.Assert.assertThrows(WorkspaceShellSecurityException::class.java) {
            runner().buildCommand(withoutEtc, proot())
        }
        assertTrue(etcError.message.orEmpty().contains("/etc"))

        val withoutTmp = context.copy(
            mountWorkspace = false,
            guestTempDirOverride = File(tempFolder.root, "missing-task-guest-tmp"),
            bindMounts = base.bindMounts,
            allowedSourceRoot = tempFolder.root,
        )
        val tmpError = org.junit.Assert.assertThrows(WorkspaceShellSecurityException::class.java) {
            runner().buildCommand(withoutTmp, proot())
        }
        assertTrue(tmpError.message.orEmpty().contains("temp"))
    }
}
