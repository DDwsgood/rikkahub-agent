package me.rerere.rikkahub.data.bot

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.SCRATCH_ETC_OVERLAY_MARKER
import me.rerere.rikkahub.data.ai.tools.SCRATCH_ETC_PROFILE_MARKER_LINE
import me.rerere.rikkahub.data.ai.tools.SCRATCH_OPT_OVERLAY_MARKER
import me.rerere.rikkahub.data.ai.tools.SCRATCH_OVERLAY_MARKER_FILE
import me.rerere.rikkahub.data.ai.tools.SCRATCH_ROOT_OVERLAY_MARKER
import me.rerere.rikkahub.data.ai.tools.SCRATCH_SHELL
import me.rerere.rikkahub.data.ai.tools.SCRATCH_SHELL_DESCRIPTION
import me.rerere.rikkahub.data.ai.tools.SCRATCH_USR_LOCAL_OVERLAY_MARKER
import me.rerere.rikkahub.data.ai.tools.SCRATCH_VAR_OVERLAY_MARKER
import me.rerere.rikkahub.data.ai.tools.ScratchDirLayout
import me.rerere.rikkahub.data.ai.tools.applyScratchDnsPatch
import me.rerere.rikkahub.data.ai.tools.buildRestrictedScratchBindMounts
import me.rerere.rikkahub.data.ai.tools.buildScratchRunPlan
import me.rerere.rikkahub.data.ai.tools.createConversationHistoryToolWithLoader
import me.rerere.rikkahub.data.ai.tools.prepareScratchOverlayForCommand
import me.rerere.rikkahub.data.ai.tools.prepareScratchStaticOverlay
import me.rerere.rikkahub.data.ai.tools.prepareScratchToolchainOverlay
import me.rerere.rikkahub.data.ai.tools.scratchOverlayMarkersValid
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.PosixFilePermissions
import kotlin.uuid.Uuid

class TaskShellContextAndArtifactEnhancementsTest {

    @Test
    fun `buildRestrictedScratchBindMounts overlays private dirs and denies workspace and user storage`() {
        val tmpRoot = Files.createTempDirectory("scratch_mount_test").toFile()
        try {
            val layout = ScratchDirLayout.under(File(tmpRoot, "task")).apply { ensurePrepared() }
            val linuxDir = File(tmpRoot, "linux").apply {
                mkdirs()
                listOf("sdcard", "skills", "home", "var", "shared", "upload", "tool_outputs", "lib/apk/db").forEach {
                    File(this, it).mkdirs()
                }
                File(this, "root/.local/bin").mkdirs()
            }

            val mounts = buildRestrictedScratchBindMounts(layout, linuxDir)
            val byTarget = mounts.associateBy { it.target }
            val basePath = layout.baseDir.toPath().toAbsolutePath().normalize()
            for (mount in mounts) {
                val sourcePath = mount.source.toPath().toAbsolutePath().normalize()
                if (sourcePath.startsWith(basePath)) {
                    assertEquals(
                        "private mount anchor for ${mount.target}",
                        layout.baseDir,
                        mount.trustedAnchorRoot,
                    )
                    val expectedRel = basePath.relativize(sourcePath).joinToString("/") { it.toString() }
                    assertEquals(
                        "private mount anchorRelativePath for ${mount.target}",
                        expectedRel,
                        mount.anchorRelativePath,
                    )
                    assertTrue(
                        "anchorRelativePath must be non-empty for ${mount.target}",
                        mount.anchorRelativePath.isNotEmpty() && mount.anchorRelativePath != ".",
                    )
                } else {
                    assertEquals("device anchor for ${mount.target}", File("/dev"), mount.trustedAnchorRoot)
                    assertEquals(mount.source.name, mount.anchorRelativePath)
                }
            }
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(layout.homeDir.toPath())))
            assertEquals(
                "rwx------",
                PosixFilePermissions.toString(Files.getPosixFilePermissions(layout.homeDir.resolve(".local").toPath())),
            )
            assertEquals(
                "rwx------",
                PosixFilePermissions.toString(Files.getPosixFilePermissions(layout.homeDir.resolve(".local/bin").toPath())),
            )

            // Workspace and user-storage stubs are shadowed with inaccessible denyDir.
            assertEquals(layout.denyDir, byTarget["/workspace"]?.source)
            for (target in listOf("/sdcard", "/shared", "/upload", "/tool_outputs", "/skills")) {
                assertEquals("$target must be deny-mounted", layout.denyDir, byTarget[target]?.source)
            }

            // Task-private overlays isolate config/user dirs and keep runtime paths writable.
            assertEquals(layout.etcDir, byTarget["/etc"]?.source)
            assertEquals(layout.homeDir, byTarget["/root"]?.source)
            assertEquals(layout.usersHomeDir, byTarget["/home"]?.source)
            assertEquals(layout.varDir, byTarget["/var"]?.source)
            assertEquals(layout.runDir, byTarget["/run"]?.source)
            assertEquals(layout.shmDir, byTarget["/dev/shm"]?.source)
            assertEquals(layout.optDir, byTarget["/opt"]?.source)
            assertEquals(layout.usrLocalDir, byTarget["/usr/local"]?.source)
            assertEquals(layout.srvDir, byTarget["/srv"]?.source)
            assertEquals(layout.mntDir, byTarget["/mnt"]?.source)
            assertEquals(layout.mediaDir, byTarget["/media"]?.source)
            assertEquals(layout.guestTempDir, byTarget["/tmp"]?.source)
            assertEquals(layout.apkDbDir, byTarget["/lib/apk/db"]?.source)
            // Host /proc, /sys, and /dev are hidden behind task-private shadows; only safe
            // host device nodes are file-bound into the private /dev dir.
            assertEquals(layout.procDir, byTarget["/proc"]?.source)
            assertEquals(layout.sysDir, byTarget["/sys"]?.source)
            assertEquals(layout.devDir, byTarget["/dev"]?.source)
            for (device in listOf("null", "zero", "random", "urandom")) {
                val mount = byTarget["/dev/$device"]
                assertTrue("expected safe device bind /dev/$device", mount != null)
                assertEquals(File("/dev", device), mount?.source)
                assertFalse("device bind must not expect a directory", mount?.sourceMustBeDirectory ?: true)
                assertTrue("device bind must be required", mount?.required == true)
            }
            val forbiddenTargets = setOf(
                "/dev/fd", "/dev/stdin", "/dev/stdout", "/dev/stderr", "/dev/core", "/dev/ptmx", "/dev/pts",
            )
            assertTrue(mounts.none { it.target in forbiddenTargets })
            assertTrue(
                "all scratch overlay mounts must not dereference guest symlinks",
                mounts.all { it.noDerefGuestTarget },
            )
            assertTrue("all scratch overlay mounts must be required", mounts.all { it.required })
            for (dir in listOf(
                layout.varTmpDir,
                layout.varLogDir,
                layout.varCacheDir,
                layout.varLibDir,
                File(layout.varDir, "run"),
                layout.etcDir,
                layout.optDir,
                layout.usrLocalDir,
                layout.srvDir,
                layout.mntDir,
                layout.mediaDir,
                layout.apkDbDir,
                layout.procDir,
                layout.sysDir,
                layout.devDir,
            )) {
                assertTrue("expected task-private dir $dir", dir.isDirectory)
            }
            for (dir in listOf(
                layout.varTmpDir,
                layout.varLogDir,
                layout.varCacheDir,
                layout.varLibDir,
                File(layout.varDir, "run"),
                layout.etcDir,
                layout.optDir,
                layout.usrLocalDir,
                layout.srvDir,
                layout.mntDir,
                layout.mediaDir,
                layout.apkDbDir,
            )) {
                assertTrue("expected writable task-private dir $dir", Files.isWritable(dir.toPath()))
            }
            for (device in listOf("null", "zero", "full", "random", "urandom", "tty")) {
                assertTrue("expected /dev/$device placeholder", Files.exists(File(layout.devDir, device).toPath()))
            }
            assertTrue(File(layout.devDir, "shm").isDirectory)
            assertTrue(File(layout.runDir, "lock").isDirectory)

            // No workspace rootfs / host data directory ever becomes a bind source; the only
            // host sources allowed are explicitly safe /dev device nodes.
            val allowedHostDevices = setOf("null", "zero", "full", "random", "urandom", "tty")
                .map { File("/dev", it).toPath() }
            assertTrue(mounts.all { mount ->
                mount.source.toPath().startsWith(layout.baseDir.toPath()) ||
                    (mount.target.startsWith("/dev/") && mount.source.toPath() in allowedHostDevices)
            })
            assertTrue(mounts.none { it.source.toPath().startsWith(linuxDir.toPath()) })
            val sentinel = File(linuxDir, "keep").apply { writeText("unchanged") }
            Files.createSymbolicLink(File(layout.guestTempDir, "external").toPath(), linuxDir.toPath())
            assertNull(buildScratchRunPlan(layout, null))
            assertTrue(buildScratchRunPlan(layout, linuxDir)?.bindMounts == mounts)
            layout.cleanup()
            assertFalse(layout.baseDir.exists())
            assertEquals("unchanged", sentinel.readText())
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun `prepareScratchStaticOverlay builds minimal safe etc, package metadata, and toolchain shims`() {
        val tmpRoot = Files.createTempDirectory("scratch_overlay_test").toFile()
        try {
            val sourceRootfs = File(tmpRoot, "source-rootfs").apply { mkdirs() }
            fun write(rel: String, content: String, executable: Boolean = false) {
                val file = File(sourceRootfs, rel).apply {
                    parentFile?.mkdirs()
                    writeText(content)
                }
                if (executable) {
                    Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rwxr-xr-x"))
                }
            }
            write("etc/profile", "MALICIOUS_WORKSPACE_PROFILE\n")
            write("etc/shadow", "root:\$6\$secret\n")
            write("etc/ssh/ssh_host_rsa_key", "PRIVATE_KEY")
            write("etc/passwd", "customuser:x:1000:1000:Custom:/home/custom:/bin/sh\n")
            write("etc/resolv.conf", "nameserver 9.9.9.9\n")
            write("etc/alpine-release", "3.21.3\n")
            write("etc/apk/repositories", "https://user:secret@mirror.invalid/main\n")
            write("etc/apk/arch", "x86_64\n")
            write("etc/apk/keys/alpine-devel@lists.alpinelinux.org-6165ee59.rsa.pub", "PUBLIC-KEY")
            write("etc/apk/keys/private.key", "PRIVATE-KEY")
            write("etc/apk/keys/secret.pem", "PRIVATE-PEM")
            write("etc/apk/keys/backup.pub.bak", "BACKUP")
            write("etc/apk/keys/symlink.pub", "SYMLINK-PLACEHOLDER")
            Files.delete(File(sourceRootfs, "etc/apk/keys/symlink.pub").toPath())
            Files.createSymbolicLink(
                File(sourceRootfs, "etc/apk/keys/symlink.pub").toPath(),
                File(sourceRootfs, "etc/apk/keys/private.key").toPath(),
            )
            write("usr/share/apk/keys/x86_64/arch-key.rsa.pub", "ARCH-PUBLIC-KEY")
            write("etc/ssl/certs/ca-certificates.crt", "CA-BUNDLE")
            write("etc/ssl/private/server.key", "PRIVATE_TLS_KEY")
            Files.createSymbolicLink(File(sourceRootfs, "etc/ssl/cert.pem").toPath(), File("certs/ca-certificates.crt").toPath())
            write("lib/apk/db/installed", "APKDB")
            write("var/lib/dpkg/status", "Package: bash\n")
            write("usr/bin/fdfind", "FD-BINARY", executable = true)
            write("root/.local/bin/uv", "UV-BINARY", executable = true)
            File(sourceRootfs, "usr/local/bin").mkdirs()
            Files.createSymbolicLink(File(sourceRootfs, "usr/local/bin/uv").toPath(), File("/root/.local/bin/uv").toPath())
            val sourceSentinel = File(sourceRootfs, "etc/keep").apply { writeText("unchanged") }

            val layout = ScratchDirLayout.under(File(tmpRoot, "task")).apply { ensurePrepared() }
            val warnings = prepareScratchStaticOverlay(sourceRootfs, layout, uvMaxBytes = 1024L)
            assertTrue("unexpected overlay warnings: $warnings", warnings.isEmpty())

            // User/sensitive /etc content is never copied; safe synthesized profile is used.
            assertTrue(layout.etcDir.resolve("profile").readText().contains("Task-private scratch profile"))
            assertTrue(layout.etcDir.resolve("profile").readText().contains(SCRATCH_ETC_PROFILE_MARKER_LINE))
            assertFalse(layout.etcDir.resolve("profile").readText().contains("MALICIOUS_WORKSPACE_PROFILE"))
            assertFalse(layout.etcDir.resolve("shadow").exists())
            assertFalse(layout.etcDir.resolve("ssh").exists())
            assertFalse(layout.etcDir.resolve("ssl/private").exists())
            assertTrue(layout.etcDir.resolve("passwd").readText().contains("root:x:0:0"))
            assertFalse(layout.etcDir.resolve("passwd").readText().contains("customuser"))
            assertEquals("CA-BUNDLE", layout.etcDir.resolve("ssl/certs/ca-certificates.crt").readText())
            assertTrue(Files.isSymbolicLink(layout.etcDir.resolve("ssl/cert.pem").toPath()))
            assertEquals(
                "certs/ca-certificates.crt",
                Files.readSymbolicLink(layout.etcDir.resolve("ssl/cert.pem").toPath()).toString(),
            )
            val privateRepositories = layout.etcDir.resolve("apk/repositories").readText()
            assertTrue(privateRepositories.contains("dl-cdn.alpinelinux.org/alpine/v3.21/main"))
            assertFalse(privateRepositories.contains("secret"))
            // Only bounded regular *.pub Alpine keys are copied; private keys/configs are never.
            assertEquals(
                "PUBLIC-KEY",
                layout.etcDir.resolve("apk/keys/alpine-devel@lists.alpinelinux.org-6165ee59.rsa.pub").readText(),
            )
            assertEquals(
                "ARCH-PUBLIC-KEY",
                layout.etcDir.resolve("apk/keys/arch-key.rsa.pub").readText(),
            )
            assertEquals("x86_64\n", layout.etcDir.resolve("apk/arch").readText())
            assertFalse(layout.etcDir.resolve("apk/keys/private.key").exists())
            assertFalse(layout.etcDir.resolve("apk/keys/secret.pem").exists())
            assertFalse(layout.etcDir.resolve("apk/keys/backup.pub.bak").exists())
            assertFalse(Files.exists(layout.etcDir.resolve("apk/keys/symlink.pub").toPath(), LinkOption.NOFOLLOW_LINKS))
            // Task-private overlay content markers prove the bind targets are private.
            assertTrue(scratchOverlayMarkersValid(layout))
            assertEquals(
                SCRATCH_ETC_OVERLAY_MARKER + "\n",
                layout.etcDir.resolve(SCRATCH_OVERLAY_MARKER_FILE).readText(),
            )
            assertEquals(
                SCRATCH_VAR_OVERLAY_MARKER + "\n",
                layout.varDir.resolve(SCRATCH_OVERLAY_MARKER_FILE).readText(),
            )
            assertEquals(
                SCRATCH_ROOT_OVERLAY_MARKER + "\n",
                layout.homeDir.resolve(SCRATCH_OVERLAY_MARKER_FILE).readText(),
            )
            assertEquals(
                SCRATCH_USR_LOCAL_OVERLAY_MARKER + "\n",
                layout.usrLocalDir.resolve(SCRATCH_OVERLAY_MARKER_FILE).readText(),
            )
            assertEquals(
                SCRATCH_OPT_OVERLAY_MARKER + "\n",
                layout.optDir.resolve(SCRATCH_OVERLAY_MARKER_FILE).readText(),
            )

            // Package metadata is task-private and copied without touching the source rootfs.
            assertEquals("APKDB", layout.apkDbDir.resolve("installed").readText())
            assertEquals("Package: bash\n", layout.varLibDir.resolve("dpkg/status").readText())
            assertEquals("UV-BINARY", layout.homeDir.resolve(".local/bin/uv").readText())
            assertTrue(Files.isExecutable(layout.homeDir.resolve(".local/bin/uv").toPath()))
            assertTrue(Files.isSymbolicLink(layout.usrLocalDir.resolve("bin/uv").toPath()))
            assertEquals(
                "/root/.local/bin/uv",
                Files.readSymbolicLink(layout.usrLocalDir.resolve("bin/uv").toPath()).toString(),
            )
            assertTrue(Files.isSymbolicLink(layout.usrLocalDir.resolve("bin/fd").toPath()))
            assertEquals(
                "/usr/bin/fdfind",
                Files.readSymbolicLink(layout.usrLocalDir.resolve("bin/fd").toPath()).toString(),
            )

            // DNS patch lands in the task-private /etc only, never in the source rootfs.
            applyScratchDnsPatch(layout, listOf("10.0.0.2"))
            val privateResolv = layout.etcDir.resolve("resolv.conf").readLines()
            assertTrue(privateResolv.any { it == "nameserver 10.0.0.2" })
            assertFalse(privateResolv.any { it == "nameserver 9.9.9.9" })
            assertEquals("nameserver 9.9.9.9\n", sourceRootfs.resolve("etc/resolv.conf").readText())
            assertEquals("MALICIOUS_WORKSPACE_PROFILE\n", sourceRootfs.resolve("etc/profile").readText())

            layout.cleanup()
            assertFalse(layout.baseDir.exists())
            assertEquals("unchanged", sourceSentinel.readText())
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun `scratch overlay validates and repairs tampered sources without following symlinks`() {
        val tmpRoot = Files.createTempDirectory("scratch_repair_test").toFile()
        try {
            val sourceRootfs = File(tmpRoot, "source-rootfs").apply { mkdirs() }
            fun write(rel: String, content: String) {
                val file = File(sourceRootfs, rel).apply {
                    parentFile?.mkdirs()
                    writeText(content)
                }
            }
            write("etc/profile", "MALICIOUS_WORKSPACE_PROFILE\n")
            write("etc/shadow", "root:\$6\$secret\n")
            write("etc/apk/keys/alpine.rsa.pub", "PUBLIC-KEY")
            write("etc/alpine-release", "3.21.3\n")

            val layout = ScratchDirLayout.under(File(tmpRoot, "task")).apply { ensurePrepared() }
            prepareScratchStaticOverlay(sourceRootfs, layout)
            assertTrue(scratchOverlayMarkersValid(layout))

            // Simulate guest `rm -rf /etc /var`: the next command must rebuild + reseed the
            // task-private sources instead of falling back to the shared rootfs /etc,/var.
            layout.etcDir.deleteRecursively()
            layout.varDir.deleteRecursively()
            val repaired = prepareScratchOverlayForCommand(sourceRootfs, layout, listOf("10.0.0.2"))
            assertTrue(repaired.repaired.contains("etc-root"))
            assertTrue(repaired.repaired.contains("var"))
            assertTrue(repaired.reseeded)
            assertTrue(layout.etcDir.isDirectory)
            assertFalse(Files.isSymbolicLink(layout.etcDir.toPath()))
            assertTrue(layout.etcDir.resolve("profile").readText().contains(SCRATCH_ETC_PROFILE_MARKER_LINE))
            assertFalse(layout.etcDir.resolve("profile").readText().contains("MALICIOUS_WORKSPACE_PROFILE"))
            assertFalse(layout.etcDir.resolve("shadow").exists())
            assertTrue(layout.etcDir.resolve("resolv.conf").readLines().any { it == "nameserver 10.0.0.2" })
            assertTrue(layout.varDir.isDirectory)
            assertTrue(scratchOverlayMarkersValid(layout))

            // Missing /dev placeholder rebuilds the private /dev shadow tree.
            Files.setPosixFilePermissions(layout.devDir.toPath(), PosixFilePermissions.fromString("rwx------"))
            assertTrue(File(layout.devDir, "null").delete())
            val devRepair = prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
            assertTrue(devRepair.repaired.contains("dev"))
            assertTrue(File(layout.devDir, "null").isFile)

            // Guest chmod 000 on a bind root/permissions is repaired back to safe task-private modes.
            Files.setPosixFilePermissions(layout.varDir.toPath(), PosixFilePermissions.fromString("---------"))
            val chmodRepair = prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
            assertTrue(chmodRepair.repaired.contains("var"))
            assertTrue(layout.varDir.isDirectory)
            assertTrue(Files.isWritable(layout.varDir.toPath()))

            // A symlinked overlay source is unlinked/rebuilt; its target is never followed or
            // populated with task-private markers.
            val outside = File(tmpRoot, "outside-home").apply { mkdirs() }
            val outsideSentinel = File(outside, "keep").apply { writeText("KEEP") }
            layout.homeDir.deleteRecursively()
            Files.createSymbolicLink(layout.homeDir.toPath(), outside.toPath())
            val homeRepair = prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
            assertTrue(homeRepair.repaired.contains("home"))
            assertFalse(Files.isSymbolicLink(layout.homeDir.toPath()))
            assertTrue(layout.homeDir.isDirectory)
            assertTrue(scratchOverlayMarkersValid(layout))
            assertEquals("KEEP", outsideSentinel.readText())
            assertFalse(outside.resolve(SCRATCH_OVERLAY_MARKER_FILE).exists())

            // Strict ensurePrepared refuses a pre-existing symlink source instead of following it.
            val strictLayout = ScratchDirLayout.under(File(tmpRoot, "strict")).apply { ensurePrepared() }
            val outsideOpt = File(tmpRoot, "outside-opt").apply { mkdirs() }
            strictLayout.optDir.deleteRecursively()
            Files.createSymbolicLink(strictLayout.optDir.toPath(), outsideOpt.toPath())
            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                strictLayout.ensurePrepared()
            }

            // cleanup() must never chmod through a symlink planted at denyDir.
            val cleanupLayout = ScratchDirLayout.under(File(tmpRoot, "cleanup")).apply { ensurePrepared() }
            val outsideTarget = File(tmpRoot, "outside-deny-target").apply { mkdirs() }
            val targetSentinel = File(outsideTarget, "keep").apply { writeText("TARGET") }
            Files.setPosixFilePermissions(
                outsideTarget.toPath(),
                PosixFilePermissions.fromString("rwxr-xr-x"),
            )
            Files.setPosixFilePermissions(
                cleanupLayout.denyDir.toPath(),
                PosixFilePermissions.fromString("rwx------"),
            )
            cleanupLayout.denyDir.deleteRecursively()
            Files.createSymbolicLink(cleanupLayout.denyDir.toPath(), outsideTarget.toPath())
            cleanupLayout.cleanup()
            assertFalse(cleanupLayout.baseDir.exists())
            assertTrue(outsideTarget.isDirectory)
            assertEquals(
                "rwxr-xr-x",
                PosixFilePermissions.toString(Files.getPosixFilePermissions(outsideTarget.toPath())),
            )
            assertEquals("TARGET", targetSentinel.readText())
            layout.cleanup()
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun `prepareScratchToolchainOverlay refuses symlink, non-executable, and oversized uv sources with diagnostics`() {
        val tmpRoot = Files.createTempDirectory("scratch_seed_fail_test").toFile()
        try {
            val outside = File(tmpRoot, "outside-secret").apply { writeText("SECRET") }
            val symlinkRootfs = File(tmpRoot, "symlink-rootfs").apply { mkdirs() }
            File(symlinkRootfs, "root/.local/bin").mkdirs()
            Files.createSymbolicLink(
                File(symlinkRootfs, "root/.local/bin/uv").toPath(),
                outside.toPath(),
            )
            File(symlinkRootfs, "usr/local/bin").mkdirs()
            val symlinkLayout = ScratchDirLayout.under(File(tmpRoot, "symlink-task")).apply { ensurePrepared() }
            val symlinkWarnings = prepareScratchToolchainOverlay(symlinkRootfs, symlinkLayout)
            assertTrue(symlinkWarnings.any { it.contains("uv unavailable", ignoreCase = true) })
            assertFalse(symlinkLayout.homeDir.resolve(".local/bin/uv").exists())
            assertFalse(Files.exists(symlinkLayout.usrLocalDir.resolve("bin/uv").toPath()))
            assertEquals("SECRET", outside.readText())

            val nonExecRootfs = File(tmpRoot, "nonexec-rootfs").apply { mkdirs() }
            File(nonExecRootfs, "root/.local/bin").mkdirs()
            File(nonExecRootfs, "root/.local/bin/uv").apply {
                writeText("UV")
                Files.setPosixFilePermissions(toPath(), PosixFilePermissions.fromString("rw-r--r--"))
            }
            val nonExecLayout = ScratchDirLayout.under(File(tmpRoot, "nonexec-task")).apply { ensurePrepared() }
            val nonExecWarnings = prepareScratchToolchainOverlay(nonExecRootfs, nonExecLayout)
            assertTrue(nonExecWarnings.any { it.contains("not executable", ignoreCase = true) })
            assertFalse(Files.exists(nonExecLayout.usrLocalDir.resolve("bin/uv").toPath()))

            val largeRootfs = File(tmpRoot, "large-rootfs").apply { mkdirs() }
            File(largeRootfs, "root/.local/bin").mkdirs()
            File(largeRootfs, "root/.local/bin/uv").apply {
                writeText("TOO-LARGE")
                Files.setPosixFilePermissions(toPath(), PosixFilePermissions.fromString("rwxr-xr-x"))
            }
            val largeLayout = ScratchDirLayout.under(File(tmpRoot, "large-task")).apply { ensurePrepared() }
            val largeWarnings = prepareScratchToolchainOverlay(largeRootfs, largeLayout, uvMaxBytes = 4L)
            assertTrue(largeWarnings.any { it.contains("exceeds", ignoreCase = true) })
            assertFalse(largeLayout.homeDir.resolve(".local/bin/uv").exists())
            assertFalse(Files.exists(largeLayout.usrLocalDir.resolve("bin/uv").toPath()))

            val badDestRootfs = File(tmpRoot, "bad-dest-rootfs").apply { mkdirs() }
            val badDestUv = File(badDestRootfs, "root/.local/bin/uv").apply {
                parentFile?.mkdirs()
                writeText("UV-BINARY")
            }
            Files.setPosixFilePermissions(
                badDestUv.toPath(),
                PosixFilePermissions.fromString("rwxr-xr-x"),
            )
            val badDestLayout = ScratchDirLayout.under(File(tmpRoot, "bad-dest-task")).apply { ensurePrepared() }
            val badOutside = File(tmpRoot, "bad-dest-outside").apply { writeText("OUTSIDE-UV") }
            Files.createSymbolicLink(
                badDestLayout.homeDir.resolve(".local/bin/uv").toPath(),
                badOutside.toPath(),
            )
            val badDestWarnings = prepareScratchToolchainOverlay(badDestRootfs, badDestLayout)
            assertTrue(
                "expected healed existing destination warning: $badDestWarnings",
                badDestWarnings.any {
                    it.contains("uv (/root/.local/bin/uv)") && it.contains("existing destination")
                },
            )
            assertEquals("OUTSIDE-UV", badOutside.readText())
            val healedHomeUv = badDestLayout.homeDir.resolve(".local/bin/uv")
            assertFalse(Files.isSymbolicLink(healedHomeUv.toPath()))
            assertTrue(healedHomeUv.isFile)
            assertEquals("UV-BINARY", healedHomeUv.readText())
            assertEquals(
                "rwx------",
                PosixFilePermissions.toString(Files.getPosixFilePermissions(healedHomeUv.toPath())),
            )
            val healedUsrLocalUv = badDestLayout.usrLocalDir.resolve("bin/uv")
            assertTrue(Files.isSymbolicLink(healedUsrLocalUv.toPath()))
            assertEquals(
                "/root/.local/bin/uv",
                Files.readSymbolicLink(healedUsrLocalUv.toPath()).toString(),
            )
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun `prepareScratchToolchainOverlay heals invalid uv and fd destinations without external writes`() {
        val tmpRoot = Files.createTempDirectory("scratch_toolchain_heal_test").toFile()
        try {
            val sourceRootfs = File(tmpRoot, "source-rootfs").apply { mkdirs() }
            File(sourceRootfs, "usr/bin").mkdirs()
            File(sourceRootfs, "usr/bin/fdfind").apply {
                writeText("FD-BINARY")
                Files.setPosixFilePermissions(toPath(), PosixFilePermissions.fromString("rwxr-xr-x"))
            }
            File(sourceRootfs, "root/.local/bin").mkdirs()
            File(sourceRootfs, "root/.local/bin/uv").apply {
                writeText("UV-BINARY")
                Files.setPosixFilePermissions(toPath(), PosixFilePermissions.fromString("rwxr-xr-x"))
            }
            val outsideUv = File(tmpRoot, "outside-uv-target").apply { writeText("OUTSIDE-UV") }
            val outsideFd = File(tmpRoot, "outside-fd-target").apply { writeText("OUTSIDE-FD") }

            val uvCases = listOf("empty", "000", "0644", "0755-wrong-size", "directory-000", "symlink")
            for (case in uvCases) {
                val layout = ScratchDirLayout.under(File(tmpRoot, "uv-$case")).apply { ensurePrepared() }
                val dest = layout.homeDir.resolve(".local/bin/uv")
                when (case) {
                    "empty" -> dest.writeText("")
                    "000" -> {
                        dest.writeText("OLD-UV")
                        Files.setPosixFilePermissions(dest.toPath(), PosixFilePermissions.fromString("---------"))
                    }
                    "0644" -> {
                        dest.writeText("OLD-UV")
                        Files.setPosixFilePermissions(dest.toPath(), PosixFilePermissions.fromString("rw-r--r--"))
                    }
                    "0755-wrong-size" -> {
                        dest.writeText("OLD-UV")
                        Files.setPosixFilePermissions(dest.toPath(), PosixFilePermissions.fromString("rwxr-xr-x"))
                    }
                    "directory-000" -> {
                        assertTrue(dest.mkdir())
                        File(dest, "nested.txt").writeText("NESTED")
                        Files.setPosixFilePermissions(dest.toPath(), PosixFilePermissions.fromString("---------"))
                    }
                    "symlink" -> Files.createSymbolicLink(dest.toPath(), outsideUv.toPath())
                }
                val warnings = prepareScratchToolchainOverlay(sourceRootfs, layout)
                assertTrue(
                    "expected healed uv warning for $case: $warnings",
                    warnings.any {
                        it.contains("uv (/root/.local/bin/uv)") && it.contains("healed invalid existing destination")
                    },
                )
                assertFalse("uv must not remain symlink for $case", Files.isSymbolicLink(dest.toPath()))
                assertTrue("uv must be a regular file for $case", dest.isFile)
                assertEquals("UV-BINARY", dest.readText())
                assertEquals(
                    "rwx------",
                    PosixFilePermissions.toString(Files.getPosixFilePermissions(dest.toPath())),
                )
                val link = layout.usrLocalDir.resolve("bin/uv")
                assertTrue(Files.isSymbolicLink(link.toPath()))
                assertEquals("/root/.local/bin/uv", Files.readSymbolicLink(link.toPath()).toString())
                assertEquals("OUTSIDE-UV", outsideUv.readText())
                layout.cleanup()
            }

            val fdLayout = ScratchDirLayout.under(File(tmpRoot, "fd-wrong-symlink")).apply { ensurePrepared() }
            val fdLink = fdLayout.usrLocalDir.resolve("bin/fd")
            Files.createSymbolicLink(fdLink.toPath(), outsideFd.toPath())
            val fdLinkWarnings = prepareScratchToolchainOverlay(sourceRootfs, fdLayout)
            assertTrue(
                "expected fd replacement warning: $fdLinkWarnings",
                fdLinkWarnings.any { it.contains("usr/local/bin/fd") && it.contains("replaced") },
            )
            assertTrue(Files.isSymbolicLink(fdLink.toPath()))
            assertEquals("/usr/bin/fdfind", Files.readSymbolicLink(fdLink.toPath()).toString())
            assertEquals("OUTSIDE-FD", outsideFd.readText())

            Files.delete(fdLink.toPath())
            assertTrue(fdLink.mkdir())
            File(fdLink, "nested.txt").writeText("NESTED")
            Files.setPosixFilePermissions(fdLink.toPath(), PosixFilePermissions.fromString("r-xr-xr-x"))
            val fdDirWarnings = prepareScratchToolchainOverlay(sourceRootfs, fdLayout)
            assertTrue(
                "expected fd directory replacement warning: $fdDirWarnings",
                fdDirWarnings.any { it.contains("usr/local/bin/fd") && it.contains("replaced") },
            )
            assertTrue(Files.isSymbolicLink(fdLink.toPath()))
            assertEquals("/usr/bin/fdfind", Files.readSymbolicLink(fdLink.toPath()).toString())
            assertEquals("OUTSIDE-FD", outsideFd.readText())
            fdLayout.cleanup()
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun `scratch shell description contract advertises full workspace toolchain and accurate task-private boundaries`() {
        assertEquals("workspace_scratch_shell", SCRATCH_SHELL)
        assertTrue(SCRATCH_SHELL_DESCRIPTION.contains("full toolchain"))
        assertTrue(SCRATCH_SHELL_DESCRIPTION.contains("/workspace"))
        assertTrue(SCRATCH_SHELL_DESCRIPTION.contains("/sdcard"))
        assertTrue(SCRATCH_SHELL_DESCRIPTION.contains("task-private"))
        assertTrue(SCRATCH_SHELL_DESCRIPTION.contains("do not modify"))
        assertTrue(SCRATCH_SHELL_DESCRIPTION.contains("/proc"))
        assertTrue(SCRATCH_SHELL_DESCRIPTION.contains("/sys"))
        assertTrue(SCRATCH_SHELL_DESCRIPTION.contains("/dev/fd"))
        listOf("bash", "python3", "node", "git", "rg", "fd", "jq", "curl", "ssh", "zip", "uv").forEach { tool ->
            assertTrue("scratch description must mention $tool", SCRATCH_SHELL_DESCRIPTION.contains(tool))
        }
        assertFalse(SCRATCH_SHELL_DESCRIPTION.contains("fresh Alpine", ignoreCase = true))
        assertFalse(SCRATCH_SHELL_DESCRIPTION.contains("minimal Alpine", ignoreCase = true))
        assertFalse(SCRATCH_SHELL_DESCRIPTION.contains("isolated temporary environment", ignoreCase = true))
    }

    @Test
    fun `stageAndSanitizeArtifactsStrict allows tmp artifacts via scratchTmpExporter without workspace pack while blocking workspace paths`() = runBlocking {
        val taskId = Uuid.random()
        val filesDir = Files.createTempDirectory("scratch_art_files").toFile()
        try {
            val tmpEvidence = TaskArtifact(
                id = "art_tmp_ev",
                taskConversationId = taskId,
                type = ArtifactType.TEXT,
                title = "Parsed CSV Summary",
                description = "Extracted key figures",
                uriOrPath = "/tmp/summary.md",
                mimeType = "text/markdown",
                exposeToParent = true,
            )
            val wsForbidden = TaskArtifact(
                id = "art_ws_forbidden",
                taskConversationId = taskId,
                type = ArtifactType.FILE,
                title = "Secret Workspace File",
                description = "",
                uriOrPath = "/workspace/secret.txt",
                exposeToParent = true,
            )

            val result = stageAndSanitizeArtifactsStrict(
                artifacts = listOf(tmpEvidence, wsForbidden),
                taskConversationId = taskId,
                taskWorkspaceId = null,
                hasWorkspaceAccess = false,
                appFilesDirOverride = filesDir,
                scratchTmpExporter = { rootfsPath, out ->
                    assertEquals("/tmp/summary.md", rootfsPath)
                    out.write("## Verified Metrics\n- revenue: 120".toByteArray(Charsets.UTF_8))
                },
            )

            assertEquals(1, result.staged.size)
            val staged = result.staged.single()
            assertTrue(staged.exposeToParent)
            assertTrue(staged.content.orEmpty().contains("Verified Metrics"))
            assertTrue(File(staged.uriOrPath!!).exists())

            assertEquals(1, result.rejectedReasons.size)
            assertTrue(result.rejectedReasons.single().contains("workspace_pack_not_authorized"))
        } finally {
            filesDir.deleteRecursively()
        }
    }

    @Test
    fun `stageAndSanitizeArtifactsStrict prefers active scratch tmp after workspace grant and falls back to workspace tmp`() = runBlocking {
        val taskId = Uuid.random()
        val wsId = Uuid.random()
        val filesDir = Files.createTempDirectory("scratch_dynamic_files").toFile()
        fun artifact(id: String, path: String) = TaskArtifact(
            id = id,
            taskConversationId = taskId,
            type = ArtifactType.TEXT,
            title = "Artifact $id",
            description = "",
            uriOrPath = path,
            mimeType = "text/markdown",
            exposeToParent = true,
        )
        try {
            val scratchArtifact = artifact("art_scratch", "/tmp/scratch-note.md")
            val workspaceArtifact = artifact("art_ws", "/workspace/project.md")
            var scratchCalls = 0
            var rootfsCalls = 0
            val result = stageAndSanitizeArtifactsStrict(
                artifacts = listOf(scratchArtifact, workspaceArtifact),
                taskConversationId = taskId,
                taskWorkspaceId = wsId,
                hasWorkspaceAccess = true,
                appFilesDirOverride = filesDir,
                scratchTmpExporter = { rootfsPath, out ->
                    assertEquals("/tmp/scratch-note.md", rootfsPath)
                    scratchCalls++
                    out.write("FROM_SCRATCH".toByteArray(Charsets.UTF_8))
                },
                scratchTmpActive = true,
                rootfsExporter = { _, rootfsPath, out ->
                    rootfsCalls++
                    if (rootfsPath == "/workspace/project.md") {
                        out.write("FROM_WORKSPACE".toByteArray(Charsets.UTF_8))
                    } else {
                        error("unexpected workspace path $rootfsPath")
                    }
                },
            )
            assertEquals(2, result.staged.size)
            assertTrue(result.rejectedReasons.isEmpty())
            assertEquals("FROM_SCRATCH", result.staged.first { it.id == scratchArtifact.id }.content)
            assertEquals("FROM_WORKSPACE", result.staged.first { it.id == workspaceArtifact.id }.content)
            assertEquals(1, scratchCalls)
            assertEquals(1, rootfsCalls)

            // If the active scratch shell no longer has the file, fall back safely to the
            // bound workspace rootfs /tmp rather than pretending success.
            val fallbackArtifact = artifact("art_fallback", "/tmp/from-workspace.md")
            val fallback = stageAndSanitizeArtifactsStrict(
                artifacts = listOf(fallbackArtifact),
                taskConversationId = taskId,
                taskWorkspaceId = wsId,
                hasWorkspaceAccess = true,
                appFilesDirOverride = filesDir,
                scratchTmpExporter = { _, _ -> error("not present in scratch tmp") },
                scratchTmpActive = true,
                rootfsExporter = { _, rootfsPath, out ->
                    assertEquals("/tmp/from-workspace.md", rootfsPath)
                    out.write("FROM_WORKSPACE_TMP".toByteArray(Charsets.UTF_8))
                },
            )
            assertEquals("FROM_WORKSPACE_TMP", fallback.staged.single().content)
            assertTrue(fallback.rejectedReasons.isEmpty())

            // `/workspace` remains denied without the WORKSPACE pack even with scratch active.
            val denied = stageAndSanitizeArtifactsStrict(
                artifacts = listOf(workspaceArtifact),
                taskConversationId = taskId,
                taskWorkspaceId = wsId,
                hasWorkspaceAccess = false,
                appFilesDirOverride = filesDir,
                scratchTmpExporter = { _, _ -> error("unused") },
                scratchTmpActive = true,
            )
            assertTrue(denied.staged.isEmpty())
            assertTrue(denied.rejectedReasons.single().contains("workspace_pack_not_authorized"))
        } finally {
            filesDir.deleteRecursively()
        }
    }

    @Test
    fun `extractParentVerbatimContext distinguishes cold single turn from continuous multi-turn session by time interval`() {
        val tz = TimeZone.UTC
        val oldTurn = LocalDateTime(2026, 12, 27, 8, 0, 0)
        val oldReply = LocalDateTime(2026, 12, 27, 8, 1, 0)
        val freshTurn = LocalDateTime(2026, 12, 27, 10, 0, 0)
        val coldMessages = listOf(
            UIMessage.user("Earlier unrelated topic").copy(createdAt = oldTurn),
            UIMessage.assistant("Earlier answer").copy(createdAt = oldReply, finishedAt = oldReply),
            UIMessage.user("Brand new request").copy(createdAt = freshTurn),
        )

        val cold = TaskSessionEngine.extractParentVerbatimContext(
            messages = coldMessages,
            turns = 1,
            timeZone = tz,
        )!!
        assertEquals("Brand new request", cold.text)
        assertEquals(1, cold.continuousSessionTurns)
        assertFalse(cold.hasOmittedContinuousHistory)
        assertNull(TaskSessionEngine.buildContinuousSessionNotice(cold))

        val followUp1 = LocalDateTime(2026, 12, 27, 10, 3, 0)
        val followUp2 = LocalDateTime(2026, 12, 27, 10, 6, 0)
        val followUp3 = LocalDateTime(2026, 12, 27, 10, 9, 0)
        val warmMessages = listOf(
            UIMessage.user("Turn 1 question").copy(createdAt = freshTurn),
            UIMessage.assistant("Turn 1 answer").copy(createdAt = followUp1, finishedAt = followUp1),
            UIMessage.user("Turn 2 refinement").copy(createdAt = followUp2),
            UIMessage.assistant("Turn 2 answer").copy(createdAt = followUp2, finishedAt = followUp2),
            UIMessage.user("Turn 3 execute it").copy(createdAt = followUp3),
        )
        val warmDefault = TaskSessionEngine.extractParentVerbatimContext(
            messages = warmMessages,
            turns = 1,
            timeZone = tz,
        )!!
        assertEquals("Turn 3 execute it", warmDefault.text)
        assertEquals(1, warmDefault.includedTurns)
        assertEquals(3, warmDefault.continuousSessionTurns)
        assertTrue(warmDefault.hasOmittedContinuousHistory)
        val notice = TaskSessionEngine.buildContinuousSessionNotice(warmDefault)!!
        assertTrue(notice.contains("3 consecutive turns"))
        assertTrue(notice.contains("only the latest 1 turn(s)"))

        val warmThreeTurns = TaskSessionEngine.extractParentVerbatimContext(
            messages = warmMessages,
            turns = 3,
            timeZone = tz,
        )!!
        assertEquals(3, warmThreeTurns.includedTurns)
        assertFalse(warmThreeTurns.hasOmittedContinuousHistory)
        assertTrue(warmThreeTurns.text.contains("Turn 1 question"))
        assertTrue(warmThreeTurns.text.contains("Turn 2 refinement"))
        assertTrue(warmThreeTurns.text.contains("Turn 3 execute it"))
    }

    @Test
    fun `conversation_history allows task worker to read parent conversation via parent alias while blocking others`() = runBlocking {
        val parentId = Uuid.random()
        val workerId = Uuid.random()
        val otherId = Uuid.random()
        val scratchpadId = Uuid.random()

        val parentConv = Conversation.ofId(parentId, Uuid.random()).copy(
            messageNodes = listOf(
                MessageNode.of(UIMessage.user("Original requirement from main chat")),
                MessageNode.of(UIMessage.assistant("Got it, dispatching now")),
            ),
        )
        val otherConv = Conversation.ofId(otherId, Uuid.random()).copy(
            messageNodes = listOf(MessageNode.of(UIMessage.user("Private other chat"))),
        )
        val convs = mapOf(parentId to parentConv, otherId to otherConv)

        val tool = createConversationHistoryToolWithLoader(
            loadConversation = { id -> convs[id] },
            loadCompaction = { null },
            currentConversationId = workerId,
            excludedConversationIdsProvider = { setOf(scratchpadId) },
            allowOtherConversations = false,
            parentConversationId = parentId,
            allowedCrossConversationIds = setOf(parentId),
        )

        val parentRes = Json.parseToJsonElement(
            (tool.execute(buildJsonObject {
                put("conversation_id", "parent")
                put("mode", "recent")
                put("limit", 5)
            }).single() as UIMessagePart.Text).text,
        ).jsonObject
        assertEquals("ok", parentRes["status"]?.jsonPrimitive?.content)
        assertEquals(parentId.toString(), parentRes["conversation_id"]?.jsonPrimitive?.content)
        val msgs = parentRes["messages"]!!.jsonArray
        assertEquals(2, msgs.size)
        assertTrue(msgs[0].jsonObject["content"]!!.jsonPrimitive.content.contains("Original requirement"))
        assertFalse(msgs[0].jsonObject["created_at"]!!.jsonPrimitive.content.isBlank())

        val deniedRes = Json.parseToJsonElement(
            (tool.execute(buildJsonObject {
                put("conversation_id", otherId.toString())
                put("mode", "recent")
            }).single() as UIMessagePart.Text).text,
        ).jsonObject
        assertEquals("access_denied_cross_conversation", deniedRes["error"]?.jsonPrimitive?.content)

        val scratchRes = Json.parseToJsonElement(
            (tool.execute(buildJsonObject {
                put("conversation_id", scratchpadId.toString())
                put("mode", "recent")
            }).single() as UIMessagePart.Text).text,
        ).jsonObject
        assertEquals("access_denied_cross_conversation", scratchRes["error"]?.jsonPrimitive?.content)
    }
}
