package me.rerere.rikkahub.data.ai.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.PosixFilePermissions

class ScratchOverlayHardeningTest {

    private fun writeSourceFile(
        root: File,
        rel: String,
        content: String,
        executable: Boolean = false,
    ): File {
        val file = File(root, rel)
        file.parentFile?.mkdirs()
        file.writeText(content)
        if (executable) {
            Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rwxr-xr-x"))
        }
        return file
    }

    private fun completeSourceRootfs(root: File): File {
        writeSourceFile(root, "etc/alpine-release", "3.21.3\n")
        writeSourceFile(root, "etc/ssl/certs/ca-certificates.crt", "CA-BUNDLE")
        writeSourceFile(root, "usr/lib/os-release", "ID=alpine\n")
        writeSourceFile(root, "usr/bin/fdfind", "FD-BINARY", executable = true)
        writeSourceFile(root, "root/.local/bin/uv", "UV-BINARY", executable = true)
        return root
    }

    private fun assertPosixMode(file: File, expected: String) {
        assertEquals(
            expected,
            PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath())),
        )
    }

    @Test
    fun `chmod 000 on type-valid task-private trees is repaired and deny stays inaccessible`() {
        val tmpRoot = Files.createTempDirectory("scratch_chmod000_hardening").toFile()
        try {
            val sourceRootfs = File(tmpRoot, "rootfs").apply { mkdirs() }
            writeSourceFile(sourceRootfs, "etc/alpine-release", "3.21.3\n")
            val layout = ScratchDirLayout.under(File(tmpRoot, "task")).apply { ensurePrepared() }
            prepareScratchStaticOverlay(sourceRootfs, layout)
            assertTrue(scratchOverlayMarkersValid(layout))
            assertPosixMode(layout.homeDir, "rwx------")
            assertPosixMode(layout.homeDir.resolve(".local"), "rwx------")
            assertPosixMode(layout.homeDir.resolve(".local/bin"), "rwx------")

            val cases = listOf(
                "etc-root" to layout.etcDir,
                "opt" to layout.optDir,
                "home" to layout.homeDir,
                "srv" to layout.srvDir,
                "users-home" to layout.usersHomeDir,
            )
            for ((top, dir) in cases) {
                Files.setPosixFilePermissions(dir.toPath(), PosixFilePermissions.fromString("---------"))
                val prep = prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
                assertTrue("expected repair of chmod 000 tree $top", prep.repaired.contains(top))
                assertTrue("expected reseed after repairing $top", prep.reseeded)
                assertFalse(Files.isSymbolicLink(dir.toPath()))
                assertTrue("directory $top must be readable after repair", Files.isReadable(dir.toPath()))
                assertTrue("overlay markers must be readable after repairing $top", scratchOverlayMarkersValid(layout))
                val marker = File(dir, SCRATCH_OVERLAY_MARKER_FILE)
                if (top in setOf("etc-root", "opt", "home")) {
                    assertTrue("expected marker file in $top", marker.isFile && marker.canRead())
                }
            }

            // deny is intentionally 000; it must not be flagged for a readable-mode restore.
            Files.setPosixFilePermissions(layout.denyDir.toPath(), PosixFilePermissions.fromString("---------"))
            val denyPrep = prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
            assertFalse(denyPrep.repaired.contains("deny"))
            assertPosixMode(layout.denyDir, "---------")
            assertTrue(scratchOverlayMarkersValid(layout))

            // Non-000 but overly permissive modes are restored in place to their expected mode.
            Files.setPosixFilePermissions(layout.homeDir.toPath(), PosixFilePermissions.fromString("rwxr-xr-x"))
            Files.setPosixFilePermissions(layout.denyDir.toPath(), PosixFilePermissions.fromString("rwx------"))
            val modePrep = prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
            assertFalse(modePrep.repaired.contains("home"))
            assertFalse(modePrep.repaired.contains("deny"))
            assertPosixMode(layout.homeDir, "rwx------")
            assertPosixMode(layout.denyDir, "---------")
            assertTrue(scratchOverlayMarkersValid(layout))
            layout.cleanup()
            assertFalse(layout.baseDir.exists())
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun `symlinked etc ssl and usr local bin intermediates never write or chmod external targets`() {
        val tmpRoot = Files.createTempDirectory("scratch_symlink_intermediate").toFile()
        try {
            val sourceRootfs = completeSourceRootfs(File(tmpRoot, "rootfs").apply { mkdirs() })

            // Reseed through prepareScratchOverlayForCommand rebuilds tampered /etc/ssl safely.
            val layout = ScratchDirLayout.under(File(tmpRoot, "task")).apply { ensurePrepared() }
            prepareScratchStaticOverlay(sourceRootfs, layout)
            assertTrue(Files.isSymbolicLink(layout.etcDir.resolve("ssl/cert.pem").toPath()))
            assertTrue(Files.isSymbolicLink(layout.usrLocalDir.resolve("bin/fd").toPath()))

            val outsideSsl = File(tmpRoot, "outside-ssl").apply { mkdirs() }
            val outsideSslSentinel = File(outsideSsl, "keep").apply { writeText("KEEP") }
            val outsideSslCert = writeSourceFile(outsideSsl, "certs/ca-certificates.crt", "OUTSIDE-ORIGINAL")
            assertPosixMode(outsideSslCert, "rw-r--r--")
            val outsideSslMode = PosixFilePermissions.toString(Files.getPosixFilePermissions(outsideSsl.toPath()))
            layout.etcDir.resolve("ssl").deleteRecursively()
            Files.createSymbolicLink(layout.etcDir.resolve("ssl").toPath(), outsideSsl.toPath())

            val repairedSsl = prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
            assertTrue(repairedSsl.repaired.contains("etc-root"))
            assertFalse(Files.isSymbolicLink(layout.etcDir.resolve("ssl").toPath()))
            assertTrue(layout.etcDir.resolve("ssl").isDirectory)
            assertEquals("CA-BUNDLE", layout.etcDir.resolve("ssl/certs/ca-certificates.crt").readText())
            assertEquals("KEEP", outsideSslSentinel.readText())
            assertEquals("OUTSIDE-ORIGINAL", outsideSslCert.readText())
            assertPosixMode(outsideSslCert, "rw-r--r--")
            assertEquals(
                outsideSslMode,
                PosixFilePermissions.toString(Files.getPosixFilePermissions(outsideSsl.toPath())),
            )
            assertFalse(Files.exists(outsideSsl.resolve("cert.pem").toPath(), LinkOption.NOFOLLOW_LINKS))
            assertTrue(scratchOverlayMarkersValid(layout))

            // Direct reseed on a tampered intermediate fails closed without touching the target.
            val directLayout = ScratchDirLayout.under(File(tmpRoot, "direct-etc")).apply { ensurePrepared() }
            prepareScratchStaticOverlay(sourceRootfs, directLayout)
            val directOutside = File(tmpRoot, "direct-outside-ssl").apply { mkdirs() }
            val directOutsideCert = writeSourceFile(directOutside, "certs/ca-certificates.crt", "OUTSIDE-CERT")
            assertPosixMode(directOutsideCert, "rw-r--r--")
            directLayout.etcDir.resolve("ssl").deleteRecursively()
            Files.createSymbolicLink(directLayout.etcDir.resolve("ssl").toPath(), directOutside.toPath())
            val directWarnings = runCatching { prepareScratchStaticOverlay(sourceRootfs, directLayout) }
                .getOrNull()
                .orEmpty()
            assertTrue(
                "expected etc/ssl allowlist copy failure warning: $directWarnings",
                directWarnings.any {
                    it.contains("etc/ssl/certs/ca-certificates.crt") && it.contains("failed")
                },
            )
            assertEquals("OUTSIDE-CERT", directOutsideCert.readText())
            assertPosixMode(directOutsideCert, "rw-r--r--")
            assertFalse(Files.exists(directOutside.resolve("cert.pem").toPath(), LinkOption.NOFOLLOW_LINKS))
            assertTrue(
                "markers should stay valid after direct reseed on a valid etc tree",
                scratchOverlayMarkersValid(directLayout),
            )
            assertTrue(
                "direct reseed must not report marker/profile failures: $directWarnings",
                directWarnings.none { it.contains("profile") || it.contains("marker") },
            )

            // Reseed rebuilds a symlinked /usr/local/bin tree without touching the external target.
            val outsideBin = File(tmpRoot, "outside-bin").apply { mkdirs() }
            val outsideBinSentinel = File(outsideBin, "keep").apply { writeText("KEEP-BIN") }
            layout.usrLocalDir.resolve("bin").deleteRecursively()
            Files.createSymbolicLink(layout.usrLocalDir.resolve("bin").toPath(), outsideBin.toPath())
            val repairedBin = prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
            assertTrue(repairedBin.repaired.contains("usr-local"))
            assertTrue(repairedBin.reseeded)
            assertTrue(
                "unexpected warnings after usr-local repair: ${repairedBin.warnings}",
                repairedBin.warnings.orEmpty().isEmpty(),
            )
            assertFalse(Files.isSymbolicLink(layout.usrLocalDir.resolve("bin").toPath()))
            assertTrue(layout.usrLocalDir.resolve("bin").isDirectory)
            assertTrue(Files.isSymbolicLink(layout.usrLocalDir.resolve("bin/fd").toPath()))
            assertEquals(
                "/usr/bin/fdfind",
                Files.readSymbolicLink(layout.usrLocalDir.resolve("bin/fd").toPath()).toString(),
            )
            val usrLocalUv = layout.usrLocalDir.resolve("bin/uv")
            assertTrue(
                "usr/local/bin/uv symlink must be recreated when home uv already exists",
                Files.isSymbolicLink(usrLocalUv.toPath()),
            )
            assertEquals(
                "/root/.local/bin/uv",
                Files.readSymbolicLink(usrLocalUv.toPath()).toString(),
            )
            assertEquals("UV-BINARY", layout.homeDir.resolve(".local/bin/uv").readText())
            assertPosixMode(layout.homeDir.resolve(".local/bin/uv"), "rwx------")
            assertEquals("KEEP-BIN", outsideBinSentinel.readText())
            assertFalse(Files.exists(outsideBin.resolve("fd").toPath(), LinkOption.NOFOLLOW_LINKS))
            assertFalse(Files.exists(outsideBin.resolve("uv").toPath(), LinkOption.NOFOLLOW_LINKS))
            assertTrue(scratchOverlayMarkersValid(layout))

            // Direct toolchain overlay refuses to create symlinks through a symlinked bin dir.
            val directBinLayout = ScratchDirLayout.under(File(tmpRoot, "direct-bin")).apply { ensurePrepared() }
            prepareScratchStaticOverlay(sourceRootfs, directBinLayout)
            val directOutsideBin = File(tmpRoot, "direct-outside-bin").apply { mkdirs() }
            val directBinSentinel = File(directOutsideBin, "keep").apply { writeText("KEEP-DIRECT-BIN") }
            directBinLayout.usrLocalDir.resolve("bin").deleteRecursively()
            Files.createSymbolicLink(directBinLayout.usrLocalDir.resolve("bin").toPath(), directOutsideBin.toPath())
            val binWarnings = prepareScratchToolchainOverlay(sourceRootfs, directBinLayout)
            assertTrue(
                "expected usr/local/bin/fd symlink failure warning: $binWarnings",
                binWarnings.any { it.contains("usr/local/bin/fd") && it.contains("failed") },
            )
            assertEquals("KEEP-DIRECT-BIN", directBinSentinel.readText())
            assertFalse(Files.exists(directOutsideBin.resolve("fd").toPath(), LinkOption.NOFOLLOW_LINKS))

            // A symlinked top-level opt dir fails marker write closed without external chmod/files.
            val optLayout = ScratchDirLayout.under(File(tmpRoot, "direct-opt")).apply { ensurePrepared() }
            prepareScratchStaticOverlay(sourceRootfs, optLayout)
            val outsideOpt = File(tmpRoot, "outside-opt").apply { mkdirs() }
            val outsideOptSentinel = File(outsideOpt, "keep").apply { writeText("KEEP-OPT") }
            val outsideOptMode = PosixFilePermissions.toString(Files.getPosixFilePermissions(outsideOpt.toPath()))
            optLayout.optDir.deleteRecursively()
            Files.createSymbolicLink(optLayout.optDir.toPath(), outsideOpt.toPath())
            val optFailure = runCatching { prepareScratchStaticOverlay(sourceRootfs, optLayout) }
            assertTrue(optFailure.isFailure)
            assertFalse(Files.exists(outsideOpt.resolve(SCRATCH_OVERLAY_MARKER_FILE).toPath(), LinkOption.NOFOLLOW_LINKS))
            assertEquals("KEEP-OPT", outsideOptSentinel.readText())
            assertEquals(
                outsideOptMode,
                PosixFilePermissions.toString(Files.getPosixFilePermissions(outsideOpt.toPath())),
            )
            val optRepair = prepareScratchOverlayForCommand(sourceRootfs, optLayout, emptyList())
            assertTrue(optRepair.repaired.contains("opt"))
            assertFalse(Files.isSymbolicLink(optLayout.optDir.toPath()))
            assertTrue(scratchOverlayMarkersValid(optLayout))
            assertFalse(Files.exists(outsideOpt.resolve(SCRATCH_OVERLAY_MARKER_FILE).toPath(), LinkOption.NOFOLLOW_LINKS))

            layout.cleanup()
            directLayout.cleanup()
            directBinLayout.cleanup()
            optLayout.cleanup()
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun `existing scratch symlinks are validated for identical or mismatched targets`() {
        val tmpRoot = Files.createTempDirectory("scratch_symlink_existing").toFile()
        try {
            val sourceRootfs = completeSourceRootfs(File(tmpRoot, "rootfs").apply { mkdirs() })
            val layout = ScratchDirLayout.under(File(tmpRoot, "task")).apply { ensurePrepared() }
            val firstWarnings = prepareScratchStaticOverlay(sourceRootfs, layout)
            assertTrue("unexpected overlay warnings: $firstWarnings", firstWarnings.isEmpty())
            val certPem = layout.etcDir.resolve("ssl/cert.pem")
            val osRelease = layout.etcDir.resolve("os-release")
            assertEquals("certs/ca-certificates.crt", Files.readSymbolicLink(certPem.toPath()).toString())
            assertEquals("/usr/lib/os-release", Files.readSymbolicLink(osRelease.toPath()).toString())

            // Existing symlinks pointing to the expected targets are accepted on reseed.
            val secondWarnings = prepareScratchStaticOverlay(sourceRootfs, layout)
            assertTrue("unexpected warnings on identical symlink reseed: $secondWarnings", secondWarnings.isEmpty())
            assertEquals("certs/ca-certificates.crt", Files.readSymbolicLink(certPem.toPath()).toString())
            assertEquals("/usr/lib/os-release", Files.readSymbolicLink(osRelease.toPath()).toString())

            // Existing wrong symlink is safely replaced (external target untouched).
            val outsideTarget = File(tmpRoot, "outside-target.txt").apply { writeText("OUTSIDE") }
            Files.delete(certPem.toPath())
            Files.createSymbolicLink(certPem.toPath(), outsideTarget.toPath())
            val mismatchWarnings = prepareScratchStaticOverlay(sourceRootfs, layout)
            assertTrue(
                "expected cert.pem replacement warning: $mismatchWarnings",
                mismatchWarnings.any { it.contains("etc/ssl/cert.pem") && it.contains("replaced") },
            )
            assertEquals("certs/ca-certificates.crt", Files.readSymbolicLink(certPem.toPath()).toString())
            assertEquals("OUTSIDE", outsideTarget.readText())

            // Existing regular file at a generated symlink leaf is safely replaced too.
            Files.delete(certPem.toPath())
            certPem.writeText("GUEST-REGULAR")
            val regularWarnings = prepareScratchStaticOverlay(sourceRootfs, layout)
            assertTrue(
                "expected generated symlink replacement warning: $regularWarnings",
                regularWarnings.any { it.contains("etc/ssl/cert.pem") && it.contains("replaced") },
            )
            assertTrue(Files.isSymbolicLink(certPem.toPath()))
            assertEquals("certs/ca-certificates.crt", Files.readSymbolicLink(certPem.toPath()).toString())
            assertFalse(certPem.readText() == "GUEST-REGULAR")

            val outsideOs = File(tmpRoot, "outside-os-release").apply { writeText("OUTSIDE-OS") }
            Files.delete(osRelease.toPath())
            Files.createSymbolicLink(osRelease.toPath(), outsideOs.toPath())
            val osWarnings = prepareScratchStaticOverlay(sourceRootfs, layout)
            assertTrue(
                "expected os-release replacement warning: $osWarnings",
                osWarnings.any { it.contains("etc/os-release") && it.contains("replaced") },
            )
            assertEquals("/usr/lib/os-release", Files.readSymbolicLink(osRelease.toPath()).toString())
            assertEquals("OUTSIDE-OS", outsideOs.readText())

            layout.cleanup()
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun `generated profile and marker files self-heal from chmod 000 symlink and directory tampering`() {
        val tmpRoot = Files.createTempDirectory("scratch_generated_self_heal").toFile()
        try {
            val sourceRootfs = completeSourceRootfs(File(tmpRoot, "rootfs").apply { mkdirs() })
            val layout = ScratchDirLayout.under(File(tmpRoot, "task")).apply { ensurePrepared() }
            prepareScratchStaticOverlay(sourceRootfs, layout)
            assertTrue(scratchOverlayMarkersValid(layout))

            val outside = File(tmpRoot, "outside-generated-target").apply { writeText("OUTSIDE") }
            val outsideMode = PosixFilePermissions.toString(Files.getPosixFilePermissions(outside.toPath()))

            val targets = listOf(
                "etc/profile" to layout.etcDir.resolve("profile"),
                "etc marker" to layout.etcDir.resolve(SCRATCH_OVERLAY_MARKER_FILE),
                "var marker" to layout.varDir.resolve(SCRATCH_OVERLAY_MARKER_FILE),
            )
            for ((label, file) in targets) {
                // chmod 000 regular file
                Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("---------"))
                val chmodPrep = prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
                assertTrue("expected reseed after chmod 000 $label", chmodPrep.reseeded)
                assertPosixMode(file, "rw-r--r--")
                assertTrue("expected readable $label after self-heal", file.isFile && file.canRead())
                if (label == "etc/profile") {
                    assertTrue(file.readText().contains(SCRATCH_ETC_PROFILE_MARKER_LINE))
                } else {
                    assertTrue(file.readText().isNotBlank())
                }
                assertTrue(scratchOverlayMarkersValid(layout))
                assertEquals("OUTSIDE", outside.readText())
                assertPosixMode(outside, outsideMode)

                // symlink to external target
                Files.delete(file.toPath())
                Files.createSymbolicLink(file.toPath(), outside.toPath())
                val linkPrep = prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
                assertTrue("expected reseed after symlink $label", linkPrep.reseeded)
                assertFalse("$label must no longer be a symlink", Files.isSymbolicLink(file.toPath()))
                assertTrue("$label must be a regular file", file.isFile)
                assertPosixMode(file, "rw-r--r--")
                assertTrue(scratchOverlayMarkersValid(layout))
                assertEquals("OUTSIDE", outside.readText())
                assertPosixMode(outside, outsideMode)

                // ordinary (non-empty) directory
                Files.delete(file.toPath())
                assertTrue(file.mkdir())
                File(file, "nested.txt").writeText("NESTED")
                val dirPrep = prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
                assertTrue("expected reseed after directory $label", dirPrep.reseeded)
                assertFalse(Files.isDirectory(file.toPath(), LinkOption.NOFOLLOW_LINKS))
                assertTrue("$label must be restored as a regular file", file.isFile)
                assertPosixMode(file, "rw-r--r--")
                assertTrue(scratchOverlayMarkersValid(layout))
                assertEquals("OUTSIDE", outside.readText())
                assertPosixMode(outside, outsideMode)
            }
            layout.cleanup()
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun `usr local uv symlink survives home rebuild while usr local stays intact`() {
        val tmpRoot = Files.createTempDirectory("scratch_home_rebuild").toFile()
        try {
            val sourceRootfs = completeSourceRootfs(File(tmpRoot, "rootfs").apply { mkdirs() })
            val layout = ScratchDirLayout.under(File(tmpRoot, "task")).apply { ensurePrepared() }
            prepareScratchStaticOverlay(sourceRootfs, layout)
            assertTrue(Files.isSymbolicLink(layout.usrLocalDir.resolve("bin/uv").toPath()))
            assertTrue(Files.isSymbolicLink(layout.usrLocalDir.resolve("bin/fd").toPath()))

            val outside = File(tmpRoot, "outside-home-rebuild").apply { mkdirs() }
            val sentinel = File(outside, "keep").apply { writeText("KEEP") }
            layout.homeDir.deleteRecursively()
            Files.createSymbolicLink(layout.homeDir.toPath(), outside.toPath())
            val prep = prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
            assertTrue(prep.repaired.contains("home"))
            assertFalse(prep.repaired.contains("usr-local"))
            assertTrue(prep.reseeded)
            assertFalse(Files.isSymbolicLink(layout.homeDir.toPath()))
            assertTrue(Files.isSymbolicLink(layout.usrLocalDir.resolve("bin/uv").toPath()))
            assertEquals(
                "/root/.local/bin/uv",
                Files.readSymbolicLink(layout.usrLocalDir.resolve("bin/uv").toPath()).toString(),
            )
            assertTrue(Files.isSymbolicLink(layout.usrLocalDir.resolve("bin/fd").toPath()))
            assertEquals("UV-BINARY", layout.homeDir.resolve(".local/bin/uv").readText())
            assertPosixMode(layout.homeDir.resolve(".local/bin/uv"), "rwx------")
            assertTrue(scratchOverlayMarkersValid(layout))
            assertEquals("KEEP", sentinel.readText())
            assertFalse(
                Files.exists(outside.resolve(SCRATCH_OVERLAY_MARKER_FILE).toPath(), LinkOption.NOFOLLOW_LINKS),
            )
            layout.cleanup()
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun `etc default symlink or regular file is rebuilt and reseeded`() {
        val tmpRoot = Files.createTempDirectory("scratch_etc_default_repair").toFile()
        try {
            val sourceRootfs = completeSourceRootfs(File(tmpRoot, "rootfs").apply { mkdirs() })
            val layout = ScratchDirLayout.under(File(tmpRoot, "task")).apply { ensurePrepared() }
            prepareScratchStaticOverlay(sourceRootfs, layout)
            val defaultDir = layout.etcDir.resolve("default")
            assertTrue(defaultDir.isDirectory)

            val outside = File(tmpRoot, "outside-default").apply { mkdirs() }
            val sentinel = File(outside, "keep").apply { writeText("KEEP-DEFAULT") }
            defaultDir.deleteRecursively()
            Files.createSymbolicLink(defaultDir.toPath(), outside.toPath())
            val linkPrep = prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
            assertTrue(linkPrep.repaired.contains("etc-root"))
            assertTrue(linkPrep.reseeded)
            assertFalse(Files.isSymbolicLink(defaultDir.toPath()))
            assertTrue(defaultDir.isDirectory)
            assertTrue(defaultDir.resolve("locale").isFile)
            assertTrue(scratchOverlayMarkersValid(layout))
            assertEquals("KEEP-DEFAULT", sentinel.readText())
            assertFalse(Files.exists(outside.resolve("locale").toPath(), LinkOption.NOFOLLOW_LINKS))

            defaultDir.deleteRecursively()
            defaultDir.writeText("NOT-A-DIRECTORY")
            val filePrep = prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
            assertTrue(filePrep.repaired.contains("etc-root"))
            assertTrue(filePrep.reseeded)
            assertTrue(defaultDir.isDirectory)
            assertTrue(defaultDir.resolve("locale").isFile)
            assertTrue(scratchOverlayMarkersValid(layout))
            assertFalse(Files.exists(outside.resolve("locale").toPath(), LinkOption.NOFOLLOW_LINKS))
            layout.cleanup()
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun `symlinked apk keys home local bin and var dpkg trees are rebuilt without external writes`() {
        val tmpRoot = Files.createTempDirectory("scratch_nested_symlink_repair").toFile()
        try {
            val sourceRootfs = completeSourceRootfs(File(tmpRoot, "rootfs").apply { mkdirs() })
            writeSourceFile(sourceRootfs, "etc/apk/keys/alpine.rsa.pub", "PUBKEY")
            writeSourceFile(sourceRootfs, "var/lib/dpkg/status", "Package: bash\n")
            val layout = ScratchDirLayout.under(File(tmpRoot, "task")).apply { ensurePrepared() }
            prepareScratchStaticOverlay(sourceRootfs, layout)
            assertTrue(scratchOverlayMarkersValid(layout))

            val cases: List<Triple<String, String, () -> File>> = listOf(
                Triple("etc-root", "etc/apk/keys", { layout.etcDir.resolve("apk/keys") }),
                Triple("home", "home/.local/bin", { layout.homeDir.resolve(".local/bin") }),
                Triple("var", "var/lib/dpkg", { layout.varDir.resolve("lib/dpkg") }),
            )
            for ((top, label, dirProvider) in cases) {
                val dir = dirProvider()
                val outside = File(tmpRoot, "outside-${label.replace('/', '_')}").apply { mkdirs() }
                val sentinel = File(outside, "keep").apply { writeText("KEEP-$label") }
                dir.deleteRecursively()
                Files.createSymbolicLink(dir.toPath(), outside.toPath())

                val prep = prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
                assertTrue("expected $top repaired for $label", prep.repaired.contains(top))
                assertTrue("expected reseed for $label", prep.reseeded)
                assertFalse("$label must not remain a symlink", Files.isSymbolicLink(dir.toPath()))
                assertTrue("$label must be a directory", dir.isDirectory)
                assertTrue(scratchOverlayMarkersValid(layout))
                assertEquals("KEEP-$label", sentinel.readText())
                assertEquals("external dir must only keep sentinel for $label", listOf("keep"), outside.list()?.sorted())
            }
            assertEquals("PUBKEY", layout.etcDir.resolve("apk/keys/alpine.rsa.pub").readText())
            assertTrue(Files.isSymbolicLink(layout.usrLocalDir.resolve("bin/uv").toPath()))
            assertEquals("UV-BINARY", layout.homeDir.resolve(".local/bin/uv").readText())
            assertEquals("Package: bash\n", layout.varLibDir.resolve("dpkg/status").readText())
            layout.cleanup()
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun `regular allowlisted cert pem is preserved without symlink warning`() {
        val tmpRoot = Files.createTempDirectory("scratch_cert_pem_regular").toFile()
        try {
            val sourceRootfs = completeSourceRootfs(File(tmpRoot, "rootfs").apply { mkdirs() })
            writeSourceFile(sourceRootfs, "etc/ssl/cert.pem", "CUSTOM-CERT-PEM")
            val layout = ScratchDirLayout.under(File(tmpRoot, "task")).apply { ensurePrepared() }
            val warnings = prepareScratchStaticOverlay(sourceRootfs, layout)
            assertTrue("unexpected overlay warnings: $warnings", warnings.isEmpty())
            val certPem = layout.etcDir.resolve("ssl/cert.pem")
            assertFalse(Files.isSymbolicLink(certPem.toPath()))
            assertEquals("CUSTOM-CERT-PEM", certPem.readText())
            assertPosixMode(certPem, "rw-r--r--")

            val secondWarnings = prepareScratchStaticOverlay(sourceRootfs, layout)
            assertTrue("unexpected warnings on reseed: $secondWarnings", secondWarnings.isEmpty())
            assertFalse(Files.isSymbolicLink(certPem.toPath()))
            assertEquals("CUSTOM-CERT-PEM", certPem.readText())
            layout.cleanup()
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun `guest tmp mode drift is repaired in place without deleting files`() {
        val tmpRoot = Files.createTempDirectory("scratch_guest_tmp_mode_repair").toFile()
        try {
            val sourceRootfs = completeSourceRootfs(File(tmpRoot, "rootfs").apply { mkdirs() })
            val layout = ScratchDirLayout.under(File(tmpRoot, "task")).apply { ensurePrepared() }
            prepareScratchStaticOverlay(sourceRootfs, layout)
            val artifact = File(layout.guestTempDir, "artifact.txt").apply { writeText("KEEP-ARTIFACT") }
            val nested = File(layout.guestTempDir, ".cache/item.txt").apply {
                parentFile?.mkdirs()
                writeText("CACHE")
            }
            for (mode in listOf("r-xr-xr-x", "---------")) {
                Files.setPosixFilePermissions(layout.guestTempDir.toPath(), PosixFilePermissions.fromString(mode))
                val prep = prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
                assertTrue("expected guest-tmp repair for mode $mode", prep.repaired.contains("guest-tmp"))
                assertPosixMode(layout.guestTempDir, "rwxr-xr-x")
                assertPosixMode(layout.guestTempDir.resolve(".cache"), "rwxr-xr-x")
                assertPosixMode(layout.guestTempDir.resolve(".runtime"), "rwx------")
                assertTrue("artifact must survive mode repair $mode", artifact.isFile)
                assertEquals("KEEP-ARTIFACT", artifact.readText())
                assertEquals("CACHE", nested.readText())
                assertTrue(scratchOverlayMarkersValid(layout))
            }
            Files.setPosixFilePermissions(
                layout.guestTempDir.resolve(".runtime").toPath(),
                PosixFilePermissions.fromString("---------"),
            )
            val runtimePrep = prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
            assertTrue(runtimePrep.repaired.contains("guest-tmp"))
            assertPosixMode(layout.guestTempDir.resolve(".runtime"), "rwx------")
            assertTrue(artifact.isFile)
            assertEquals("KEEP-ARTIFACT", artifact.readText())
            layout.cleanup()
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun `alpine release with extra lines generates repositories and arch rejects oversize or invalid input`() {
        val tmpRoot = Files.createTempDirectory("scratch_alpine_extra_arch").toFile()
        try {
            val shortRead = object : InputStream() {
                private val bytes = "x86_64\n".toByteArray()
                private var index = 0
                override fun read(): Int =
                    if (index < bytes.size) bytes[index++].toInt() and 0xFF else -1

                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (index >= bytes.size) return -1
                    if (len <= 0) return 0
                    b[off] = bytes[index++]
                    return 1
                }
            }
            assertEquals("x86_64", readScratchAlpineArchFromStream(shortRead))
            assertNull(readScratchAlpineArchFromStream(ByteArrayInputStream(ByteArray(100) { 'a'.code.toByte() })))
            assertNull(readScratchAlpineArchFromStream(ByteArrayInputStream("x86_64/../".toByteArray())))

            val sourceRootfs = completeSourceRootfs(File(tmpRoot, "rootfs").apply { mkdirs() })
            writeSourceFile(
                sourceRootfs,
                "etc/alpine-release",
                "3.21.3\n# vendor note\nextra=1\n",
            )
            writeSourceFile(sourceRootfs, "etc/apk/arch", "x".repeat(80))
            val layout = ScratchDirLayout.under(File(tmpRoot, "task")).apply { ensurePrepared() }
            val warnings = prepareScratchStaticOverlay(sourceRootfs, layout)
            assertTrue(
                "expected no invalid alpine-release warning: $warnings",
                warnings.none { it.contains("alpine-release") },
            )
            val repositories = layout.etcDir.resolve("apk/repositories").readText()
            assertTrue(repositories.contains("v3.21/main"))
            assertTrue(repositories.contains("v3.21/community"))
            assertFalse(
                "oversized apk arch must not be written",
                Files.exists(layout.etcDir.resolve("apk/arch").toPath(), LinkOption.NOFOLLOW_LINKS),
            )
            layout.cleanup()

            val invalidArchRootfs = completeSourceRootfs(File(tmpRoot, "rootfs-invalid-arch").apply { mkdirs() })
            writeSourceFile(invalidArchRootfs, "etc/apk/arch", "x86_64/../")
            val invalidLayout = ScratchDirLayout.under(File(tmpRoot, "task-invalid-arch")).apply { ensurePrepared() }
            prepareScratchStaticOverlay(invalidArchRootfs, invalidLayout)
            assertFalse(
                "invalid apk arch must not be written",
                Files.exists(invalidLayout.etcDir.resolve("apk/arch").toPath(), LinkOption.NOFOLLOW_LINKS),
            )
            invalidLayout.cleanup()
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun `injected alpine-release content is rejected without writing apk repositories`() {
        val tmpRoot = Files.createTempDirectory("scratch_alpine_injection").toFile()
        try {
            val sourceRootfs = File(tmpRoot, "rootfs").apply { mkdirs() }
            writeSourceFile(sourceRootfs, "etc/alpine-release", "3.21\nhttps://evil.invalid/main\n")
            writeSourceFile(sourceRootfs, "etc/apk/arch", "x86_64\n")
            val layout = ScratchDirLayout.under(File(tmpRoot, "task")).apply { ensurePrepared() }
            val warnings = prepareScratchStaticOverlay(sourceRootfs, layout)
            assertTrue(
                "expected invalid alpine-release warning: $warnings",
                warnings.any { it.contains("alpine-release") },
            )
            assertFalse(Files.exists(layout.etcDir.resolve("apk/repositories").toPath(), LinkOption.NOFOLLOW_LINKS))
            assertFalse(Files.exists(layout.etcDir.resolve("apk/arch").toPath(), LinkOption.NOFOLLOW_LINKS))
            layout.cleanup()
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun `restricted directory leaves self heal for generated profile and markers without external writes`() {
        val tmpRoot = Files.createTempDirectory("scratch_restricted_dir_heal").toFile()
        try {
            val sourceRootfs = completeSourceRootfs(File(tmpRoot, "rootfs").apply { mkdirs() })
            val layout = ScratchDirLayout.under(File(tmpRoot, "task")).apply { ensurePrepared() }
            prepareScratchStaticOverlay(sourceRootfs, layout)
            assertTrue(scratchOverlayMarkersValid(layout))

            val outside = File(tmpRoot, "outside-restricted-dir-target").apply { writeText("OUTSIDE") }
            val outsideMode = PosixFilePermissions.toString(Files.getPosixFilePermissions(outside.toPath()))
            val targets = listOf(
                "etc/profile" to layout.etcDir.resolve("profile"),
                "etc marker" to layout.etcDir.resolve(SCRATCH_OVERLAY_MARKER_FILE),
                "var marker" to layout.varDir.resolve(SCRATCH_OVERLAY_MARKER_FILE),
            )
            for ((label, file) in targets) {
                // 000 empty directory leaf: rmdir fast path must succeed without external chmod.
                Files.delete(file.toPath())
                assertTrue(file.mkdir())
                Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("---------"))
                val emptyDirPrep = prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
                assertTrue("expected reseed after 000 empty dir $label", emptyDirPrep.reseeded)
                assertTrue("expected regular file $label", file.isFile)
                assertPosixMode(file, "rw-r--r--")
                assertTrue(scratchOverlayMarkersValid(layout))
                assertEquals("OUTSIDE", outside.readText())
                assertPosixMode(outside, outsideMode)

                // 555 non-empty directory with nested 000 subdirectory and an internal symlink.
                Files.delete(file.toPath())
                assertTrue(file.mkdir())
                File(file, "nested.txt").writeText("NESTED")
                val nestedDir = File(file, "nested-000").apply { mkdir() }
                File(nestedDir, "deep.txt").writeText("DEEP")
                val escape = File(file, "escape")
                Files.createSymbolicLink(escape.toPath(), outside.toPath())
                Files.setPosixFilePermissions(nestedDir.toPath(), PosixFilePermissions.fromString("---------"))
                Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("r-xr-xr-x"))
                val restrictedDirPrep = prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
                assertTrue("expected reseed after 555/000 dir $label", restrictedDirPrep.reseeded)
                assertFalse("$label must not remain a directory", Files.isDirectory(file.toPath(), LinkOption.NOFOLLOW_LINKS))
                assertTrue("$label must be restored as a regular file", file.isFile)
                assertPosixMode(file, "rw-r--r--")
                if (label == "etc/profile") {
                    assertTrue(file.readText().contains(SCRATCH_ETC_PROFILE_MARKER_LINE))
                } else {
                    assertTrue(file.readText().isNotBlank())
                }
                assertTrue(scratchOverlayMarkersValid(layout))
                assertEquals("OUTSIDE", outside.readText())
                assertPosixMode(outside, outsideMode)
            }
            layout.cleanup()
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun `task rootfs patcher generated files self heal from chmod 000 directories and symlinks`() {
        val tmpRoot = Files.createTempDirectory("scratch_patcher_files_heal").toFile()
        try {
            val sourceRootfs = completeSourceRootfs(File(tmpRoot, "rootfs").apply { mkdirs() })
            val layout = ScratchDirLayout.under(File(tmpRoot, "task")).apply { ensurePrepared() }
            prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
            assertTrue(scratchOverlayMarkersValid(layout))

            val outside = File(tmpRoot, "outside-patcher-target").apply { writeText("OUTSIDE") }
            assertPosixMode(outside, "rw-r--r--")
            val outsideMode = PosixFilePermissions.toString(Files.getPosixFilePermissions(outside.toPath()))
            val targets = listOf(
                ".rikkahub-patched",
                "hosts",
                "resolv.conf",
                ".rikkahub-resolv.conf",
                "hostname",
                "group",
                "default/locale",
            )
            for (rel in targets) {
                val file = layout.etcDir.resolve(rel)
                assertTrue("expected patched file $rel", file.isFile)

                // chmod 000 regular file
                Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("---------"))
                prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
                assertTrue("/etc/$rel must heal from chmod 000", file.isFile && file.canRead())
                assertPosixMode(file, "rw-r--r--")

                // directory leaf (restricted non-empty)
                Files.delete(file.toPath())
                assertTrue(file.mkdir())
                File(file, "nested.txt").writeText("NESTED")
                Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("r-xr-xr-x"))
                prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
                assertFalse(
                    "/etc/$rel must not remain a directory",
                    Files.isDirectory(file.toPath(), LinkOption.NOFOLLOW_LINKS),
                )
                assertTrue("/etc/$rel must heal from directory", file.isFile && file.canRead())
                assertPosixMode(file, "rw-r--r--")

                // symlink to external target: external target untouched
                Files.delete(file.toPath())
                Files.createSymbolicLink(file.toPath(), outside.toPath())
                prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
                assertFalse("/etc/$rel must not remain a symlink", Files.isSymbolicLink(file.toPath()))
                assertTrue(file.isFile && file.canRead())
                assertPosixMode(file, "rw-r--r--")
                assertEquals("OUTSIDE", outside.readText())
                assertPosixMode(outside, outsideMode)
                assertTrue(scratchOverlayMarkersValid(layout))
            }
            assertTrue(layout.etcDir.resolve("hosts").readText().contains("localhost"))
            assertTrue(layout.etcDir.resolve("default/locale").readText().contains("LANG="))
            assertTrue(layout.etcDir.resolve(".rikkahub-patched").readText().isNotBlank())

            // Marker valid + /etc/hosts 000 directory: healed even without signature change, and
            // still heals after DNS signature change with marker intact.
            val markerBefore = layout.etcDir.resolve(".rikkahub-patched").readText()
            val hosts = layout.etcDir.resolve("hosts")
            Files.delete(hosts.toPath())
            assertTrue(hosts.mkdir())
            Files.setPosixFilePermissions(hosts.toPath(), PosixFilePermissions.fromString("---------"))
            prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
            assertTrue(hosts.isFile && hosts.canRead())
            assertEquals(markerBefore, layout.etcDir.resolve(".rikkahub-patched").readText())

            Files.delete(hosts.toPath())
            assertTrue(hosts.mkdir())
            Files.setPosixFilePermissions(hosts.toPath(), PosixFilePermissions.fromString("---------"))
            prepareScratchOverlayForCommand(sourceRootfs, layout, listOf("10.0.0.2"))
            assertTrue(hosts.isFile && hosts.canRead())
            assertTrue(layout.etcDir.resolve("resolv.conf").readText().contains("nameserver 10.0.0.2"))
            layout.cleanup()
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun `copied allowlist files self heal from chmod 000 symlink and directory tampering`() {
        val tmpRoot = Files.createTempDirectory("scratch_allowlist_heal").toFile()
        try {
            val sourceRootfs = completeSourceRootfs(File(tmpRoot, "rootfs").apply { mkdirs() })
            writeSourceFile(sourceRootfs, "etc/services", "http 80/tcp\n")
            writeSourceFile(sourceRootfs, "var/lib/dpkg/status", "Package: bash\n")
            val layout = ScratchDirLayout.under(File(tmpRoot, "task")).apply { ensurePrepared() }
            prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
            val outside = File(tmpRoot, "outside-allowlist-target").apply { writeText("OUTSIDE") }
            val outsideMode = PosixFilePermissions.toString(Files.getPosixFilePermissions(outside.toPath()))

            val targets: List<Pair<String, File>> = listOf(
                "etc/ssl/certs/ca-certificates.crt" to
                    layout.etcRootDir.resolve("etc/ssl/certs/ca-certificates.crt"),
                "etc/services" to layout.etcRootDir.resolve("etc/services"),
                "etc/apk/repositories" to layout.etcRootDir.resolve("etc/apk/repositories"),
                "var/lib/dpkg/status" to layout.varDir.resolve("lib/dpkg/status"),
            )
            val expectedContents = mapOf(
                "etc/ssl/certs/ca-certificates.crt" to "CA-BUNDLE",
                "etc/services" to "http 80/tcp\n",
                "etc/apk/repositories" to
                    "https://dl-cdn.alpinelinux.org/alpine/v3.21/main\n" +
                    "https://dl-cdn.alpinelinux.org/alpine/v3.21/community\n",
                "var/lib/dpkg/status" to "Package: bash\n",
            )
            for ((rel, file) in targets) {
                val expected = expectedContents.getValue(rel)
                assertTrue("expected copied allowlist file $rel", file.isFile)

                Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("---------"))
                val chmodPrep = prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
                assertTrue("expected reseed after chmod 000 $rel", chmodPrep.reseeded)
                assertEquals(expected, file.readText())
                assertPosixMode(file, "rw-r--r--")

                Files.delete(file.toPath())
                Files.createSymbolicLink(file.toPath(), outside.toPath())
                val linkPrep = prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
                assertTrue("expected reseed after symlink $rel", linkPrep.reseeded)
                assertFalse("$rel must not remain a symlink", Files.isSymbolicLink(file.toPath()))
                assertEquals(expected, file.readText())
                assertPosixMode(file, "rw-r--r--")
                assertEquals("OUTSIDE", outside.readText())
                assertPosixMode(outside, outsideMode)

                Files.delete(file.toPath())
                assertTrue(file.mkdir())
                File(file, "nested.txt").writeText("NESTED")
                Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("r-xr-xr-x"))
                val dirPrep = prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
                assertTrue("expected reseed after directory $rel", dirPrep.reseeded)
                assertTrue(file.isFile)
                assertEquals(expected, file.readText())
                assertPosixMode(file, "rw-r--r--")

                // Deleting an expected copy also self-heals on the next command.
                Files.delete(file.toPath())
                val missingPrep = prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
                assertTrue("expected reseed after missing $rel", missingPrep.reseeded)
                assertEquals(expected, file.readText())
                assertPosixMode(file, "rw-r--r--")
            }
            assertTrue(scratchOverlayMarkersValid(layout))
            layout.cleanup()
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun `tampered uv and fd shims trigger reseed and self heal`() {
        val tmpRoot = Files.createTempDirectory("scratch_shims_reseed_heal").toFile()
        try {
            val sourceRootfs = completeSourceRootfs(File(tmpRoot, "rootfs").apply { mkdirs() })
            val layout = ScratchDirLayout.under(File(tmpRoot, "task")).apply { ensurePrepared() }
            prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
            assertTrue(scratchOverlayMarkersValid(layout))
            val outside = File(tmpRoot, "outside-shim-target").apply { writeText("OUTSIDE") }
            val outsideMode = PosixFilePermissions.toString(Files.getPosixFilePermissions(outside.toPath()))

            val homeUv = layout.homeDir.resolve(".local/bin/uv")
            Files.setPosixFilePermissions(homeUv.toPath(), PosixFilePermissions.fromString("---------"))
            val uvPrep = prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
            assertTrue("expected reseed for tampered uv", uvPrep.reseeded)
            assertTrue(homeUv.isFile && homeUv.canRead())
            assertEquals("UV-BINARY", homeUv.readText())
            assertPosixMode(homeUv, "rwx------")
            assertTrue(Files.isSymbolicLink(layout.usrLocalDir.resolve("bin/uv").toPath()))
            assertEquals("OUTSIDE", outside.readText())
            assertPosixMode(outside, outsideMode)

            val fdLink = layout.usrLocalDir.resolve("bin/fd")
            Files.delete(fdLink.toPath())
            Files.createSymbolicLink(fdLink.toPath(), outside.toPath())
            val fdPrep = prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
            assertTrue("expected reseed for tampered fd symlink", fdPrep.reseeded)
            assertTrue(Files.isSymbolicLink(fdLink.toPath()))
            assertEquals("/usr/bin/fdfind", Files.readSymbolicLink(fdLink.toPath()).toString())
            assertEquals("OUTSIDE", outside.readText())
            assertPosixMode(outside, outsideMode)
            assertTrue(scratchOverlayMarkersValid(layout))
            layout.cleanup()
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun `shared uv and fd clean unexpected task private usr local shims without external writes`() {
        val tmpRoot = Files.createTempDirectory("scratch_shared_shims").toFile()
        try {
            val sourceRootfs = File(tmpRoot, "rootfs").apply { mkdirs() }
            writeSourceFile(sourceRootfs, "usr/bin/uv", "SHARED-UV", executable = true)
            writeSourceFile(sourceRootfs, "usr/bin/fd", "SHARED-FD", executable = true)
            writeSourceFile(sourceRootfs, "etc/alpine-release", "3.21.3\n")
            val outsideFile = File(tmpRoot, "outside-shim-target.txt").apply { writeText("EXTERNAL_OK") }
            val outsideFileMode = PosixFilePermissions.toString(Files.getPosixFilePermissions(outsideFile.toPath()))
            val outsideDir = File(tmpRoot, "outside-shim-dir").apply { mkdirs() }
            val outsideDirKeep = File(outsideDir, "keep.txt").apply { writeText("KEEP_OUTSIDE") }
            val outsideDirMode = PosixFilePermissions.toString(Files.getPosixFilePermissions(outsideDir.toPath()))

            for (leaf in listOf("uv", "fd")) {
                for (variant in listOf("regular", "symlink", "directory", "directory-000")) {
                    val layout = ScratchDirLayout.under(File(tmpRoot, "$leaf-$variant"))
                        .apply { ensurePrepared() }
                    val initial = prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
                    assertTrue("expected initial seed for $leaf/$variant", initial.reseeded)
                    assertTrue(
                        "unexpected initial warnings for $leaf/$variant: ${initial.warnings}",
                        initial.warnings.orEmpty().isEmpty(),
                    )
                    val dest = layout.usrLocalDir.resolve("bin/$leaf")
                    assertFalse(Files.exists(dest.toPath(), LinkOption.NOFOLLOW_LINKS))
                    when (variant) {
                        "regular" -> dest.writeText("MALICIOUS-$leaf")
                        "symlink" -> Files.createSymbolicLink(dest.toPath(), outsideFile.toPath())
                        "directory" -> {
                            assertTrue(dest.mkdir())
                            File(dest, "nested.txt").writeText("NESTED-$leaf")
                        }
                        "directory-000" -> {
                            assertTrue(dest.mkdir())
                            File(dest, "nested.txt").writeText("NESTED-$leaf")
                            Files.setPosixFilePermissions(
                                dest.toPath(),
                                PosixFilePermissions.fromString("---------"),
                            )
                        }
                    }

                    val healed = prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
                    assertTrue("expected reseed for $leaf/$variant", healed.reseeded)
                    assertTrue(
                        "expected cleanup warning for $leaf/$variant: ${healed.warnings}",
                        healed.warnings.orEmpty().any {
                            it.contains("usr/local/bin/$leaf") &&
                                it.contains("removed unexpected task-private entry")
                        },
                    )
                    assertFalse(
                        "$leaf/$variant shim must be removed",
                        Files.exists(dest.toPath(), LinkOption.NOFOLLOW_LINKS),
                    )
                    assertEquals("EXTERNAL_OK", outsideFile.readText())
                    assertEquals(
                        outsideFileMode,
                        PosixFilePermissions.toString(Files.getPosixFilePermissions(outsideFile.toPath())),
                    )
                    assertEquals("KEEP_OUTSIDE", outsideDirKeep.readText())
                    assertEquals(
                        outsideDirMode,
                        PosixFilePermissions.toString(Files.getPosixFilePermissions(outsideDir.toPath())),
                    )
                    assertEquals(listOf("keep.txt"), outsideDir.list()?.sorted())

                    val healthyAgain = prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
                    assertFalse("expected healthy overlay for $leaf/$variant", healthyAgain.reseeded)
                    layout.cleanup()
                }
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun `missing uv and fd sources remove injected task private shims`() {
        val tmpRoot = Files.createTempDirectory("scratch_missing_toolchain_shims").toFile()
        try {
            val sourceRootfs = File(tmpRoot, "rootfs").apply { mkdirs() }
            val layout = ScratchDirLayout.under(File(tmpRoot, "task")).apply { ensurePrepared() }
            val initial = prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
            assertTrue(initial.reseeded)
            assertTrue(
                "expected uv/fd unavailable warnings: ${initial.warnings}",
                initial.warnings.orEmpty().any { it.contains("uv unavailable") } &&
                    initial.warnings.orEmpty().any { it.contains("fd unavailable") },
            )
            assertFalse(
                Files.exists(layout.usrLocalDir.resolve("bin/uv").toPath(), LinkOption.NOFOLLOW_LINKS),
            )
            assertFalse(
                Files.exists(layout.usrLocalDir.resolve("bin/fd").toPath(), LinkOption.NOFOLLOW_LINKS),
            )

            val outside = File(tmpRoot, "outside-no-source").apply { writeText("OUTSIDE") }
            val uvDest = layout.usrLocalDir.resolve("bin/uv")
            uvDest.writeText("MALICIOUS-UV")
            val fdDest = layout.usrLocalDir.resolve("bin/fd")
            Files.createSymbolicLink(fdDest.toPath(), outside.toPath())

            val healed = prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
            assertTrue("expected reseed for injected shims without sources", healed.reseeded)
            assertFalse(Files.exists(uvDest.toPath(), LinkOption.NOFOLLOW_LINKS))
            assertFalse(Files.exists(fdDest.toPath(), LinkOption.NOFOLLOW_LINKS))
            assertTrue(
                healed.warnings.orEmpty().any {
                    it.contains("usr/local/bin/uv") && it.contains("removed unexpected task-private entry")
                },
            )
            assertTrue(
                healed.warnings.orEmpty().any {
                    it.contains("usr/local/bin/fd") && it.contains("removed unexpected task-private entry")
                },
            )
            assertEquals("OUTSIDE", outside.readText())
            layout.cleanup()
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun `non shared toolchain still seeds uv and fd shims and passes health check`() {
        val tmpRoot = Files.createTempDirectory("scratch_non_shared_shims").toFile()
        try {
            val sourceRootfs = completeSourceRootfs(File(tmpRoot, "rootfs").apply { mkdirs() })
            val layout = ScratchDirLayout.under(File(tmpRoot, "task")).apply { ensurePrepared() }
            val seeded = prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
            assertTrue(seeded.reseeded)
            assertTrue("unexpected seed warnings: ${seeded.warnings}", seeded.warnings.orEmpty().isEmpty())
            val uvShim = layout.usrLocalDir.resolve("bin/uv")
            val fdShim = layout.usrLocalDir.resolve("bin/fd")
            assertTrue(Files.isSymbolicLink(uvShim.toPath()))
            assertEquals("/root/.local/bin/uv", Files.readSymbolicLink(uvShim.toPath()).toString())
            assertTrue(Files.isSymbolicLink(fdShim.toPath()))
            assertEquals("/usr/bin/fdfind", Files.readSymbolicLink(fdShim.toPath()).toString())

            val healthy = prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
            assertFalse("expected non-shared shims to pass health check", healthy.reseeded)
            layout.cleanup()
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun `missing nested spec dirs are created in place preserving guest tmp and home files`() {
        val tmpRoot = Files.createTempDirectory("scratch_missing_nested_dirs").toFile()
        try {
            val sourceRootfs = completeSourceRootfs(File(tmpRoot, "rootfs").apply { mkdirs() })
            val layout = ScratchDirLayout.under(File(tmpRoot, "task")).apply { ensurePrepared() }
            prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
            assertTrue(scratchOverlayMarkersValid(layout))

            val artifact = File(layout.guestTempDir, "artifact.txt").apply { writeText("KEEP-ARTIFACT") }
            layout.guestTempDir.resolve(".cache").deleteRecursively()
            layout.guestTempDir.resolve(".runtime").deleteRecursively()
            val tmpPrep = prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
            assertTrue(tmpPrep.repaired.contains("guest-tmp"))
            assertTrue("guest artifact must survive missing nested dir repair", artifact.isFile)
            assertEquals("KEEP-ARTIFACT", artifact.readText())
            assertTrue(layout.guestTempDir.resolve(".cache").isDirectory)
            assertTrue(layout.guestTempDir.resolve(".runtime").isDirectory)
            assertPosixMode(layout.guestTempDir.resolve(".cache"), "rwxr-xr-x")
            assertPosixMode(layout.guestTempDir.resolve(".runtime"), "rwx------")
            assertPosixMode(layout.guestTempDir, "rwxr-xr-x")

            val homeKeep = File(layout.homeDir, "custom.txt").apply { writeText("KEEP-HOME") }
            layout.homeDir.resolve(".local").deleteRecursively()
            val homePrep = prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
            assertTrue(homePrep.repaired.contains("home"))
            assertEquals("KEEP-HOME", homeKeep.readText())
            assertTrue(layout.homeDir.resolve(".local").isDirectory)
            assertTrue(layout.homeDir.resolve(".local/bin").isDirectory)
            assertPosixMode(layout.homeDir.resolve(".local"), "rwx------")
            assertPosixMode(layout.homeDir.resolve(".local/bin"), "rwx------")
            assertEquals("UV-BINARY", layout.homeDir.resolve(".local/bin/uv").readText())

            val varKeep = File(layout.varDir, "custom.txt").apply { writeText("KEEP-VAR") }
            layout.varDir.resolve("lib/dpkg").deleteRecursively()
            val varPrep = prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
            assertTrue(varPrep.repaired.contains("var"))
            assertEquals("KEEP-VAR", varKeep.readText())
            assertTrue(layout.varDir.resolve("lib/dpkg").isDirectory)
            assertPosixMode(layout.varDir.resolve("lib/dpkg"), "rwxr-xr-x")

            // Missing nested spec under a non-writable 0555 parent (/dev/shm) is created in
            // place after temporarily allowing parent write, preserving other dev contents.
            Files.setPosixFilePermissions(layout.devDir.toPath(), PosixFilePermissions.fromString("rwx------"))
            val devKeep = File(layout.devDir, "custom-dev.txt").apply { writeText("KEEP-DEV") }
            layout.devDir.resolve("shm").deleteRecursively()
            Files.setPosixFilePermissions(layout.devDir.toPath(), PosixFilePermissions.fromString("r-xr-xr-x"))
            val devNestedPrep = prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
            assertTrue(devNestedPrep.repaired.contains("dev"))
            assertTrue(layout.devDir.resolve("shm").isDirectory)
            assertPosixMode(layout.devDir, "r-xr-xr-x")
            assertEquals("KEEP-DEV", devKeep.readText())

            // A type anomaly still triggers full top-level tree repair (symlink must not be followed).
            val outside = File(tmpRoot, "outside-cache").apply { mkdirs() }
            val sentinel = File(outside, "keep").apply { writeText("OUTSIDE-CACHE") }
            layout.guestTempDir.resolve(".cache").deleteRecursively()
            Files.createSymbolicLink(layout.guestTempDir.resolve(".cache").toPath(), outside.toPath())
            val symlinkPrep = prepareScratchOverlayForCommand(sourceRootfs, layout, emptyList())
            assertTrue(symlinkPrep.repaired.contains("guest-tmp"))
            assertFalse(Files.isSymbolicLink(layout.guestTempDir.resolve(".cache").toPath()))
            assertTrue(layout.guestTempDir.resolve(".cache").isDirectory)
            assertEquals("OUTSIDE-CACHE", sentinel.readText())
            layout.cleanup()
        } finally {
            tmpRoot.deleteRecursively()
        }
    }
}
