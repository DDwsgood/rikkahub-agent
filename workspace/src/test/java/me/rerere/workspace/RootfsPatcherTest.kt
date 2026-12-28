package me.rerere.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.PosixFilePermissions

class RootfsPatcherTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun newLinuxDir(name: String): File =
        tmp.newFolder(name).apply { resolve("etc").mkdirs() }

    private fun nameservers(linuxDir: File): List<String> =
        File(linuxDir, "etc/resolv.conf").readLines()
            .filter { it.startsWith("nameserver ") }
            .map { it.removePrefix("nameserver ") }

    private fun marker(linuxDir: File): String =
        File(linuxDir, "etc/.rikkahub-patched").readText().trim()

    @Test
    fun `device dns nameservers are written and signature tracks nameserver changes`() {
        val linuxDir = newLinuxDir("device-dns")
        val optionsA = RootfsPatchOptions(nameservers = listOf("10.0.0.2", "10.0.0.3"))
        val optionsB = RootfsPatchOptions(nameservers = listOf("192.168.1.1"))
        assertNotEquals(optionsA.signature(), optionsB.signature())

        RootfsPatcher().patch(linuxDir, optionsA)
        assertEquals(listOf("10.0.0.2", "10.0.0.3"), nameservers(linuxDir))
        assertEquals(optionsA.signature(), marker(linuxDir))

        RootfsPatcher().patch(linuxDir, optionsA)
        assertEquals(optionsA.signature(), marker(linuxDir))

        RootfsPatcher().patch(linuxDir, optionsB)
        assertEquals(listOf("192.168.1.1"), nameservers(linuxDir))
        assertEquals(optionsB.signature(), marker(linuxDir))
    }

    @Test
    fun `user custom resolv conf is never overwritten by device or default dns`() {
        val custom = "nameserver 9.9.9.9\nsearch lan\n"
        val linuxDir = newLinuxDir("custom-dns")
        val resolv = File(linuxDir, "etc/resolv.conf").apply { writeText(custom) }

        RootfsPatcher().patch(linuxDir, RootfsPatchOptions(nameservers = listOf("10.0.0.2")))
        assertEquals(custom, resolv.readText())
        RootfsPatcher().patch(linuxDir)
        assertEquals(custom, resolv.readText())
    }

    @Test
    fun `default dns fallback is written when no usable resolver exists`() {
        val linuxDir = newLinuxDir("default-dns")
        RootfsPatcher().patch(linuxDir)
        assertEquals(listOf("1.1.1.1", "8.8.8.8", "223.5.5.5"), nameservers(linuxDir))
        assertTrue(File(linuxDir, "etc/.rikkahub-resolv.conf").isFile)
    }

    @Test
    fun `device dns replaces generated defaults and default options preserve device dns`() {
        val linuxDir = newLinuxDir("dns-switch")
        RootfsPatcher().patch(linuxDir)
        assertTrue("1.1.1.1" in nameservers(linuxDir))

        RootfsPatcher().patch(linuxDir, RootfsPatchOptions(nameservers = listOf("192.168.1.1")))
        assertEquals(listOf("192.168.1.1"), nameservers(linuxDir))

        // A later default/empty patch must not bring back public defaults or clobber device DNS.
        RootfsPatcher().patch(linuxDir)
        assertEquals(listOf("192.168.1.1"), nameservers(linuxDir))
    }

    @Test
    fun `missing or symlinked etc directory fails closed instead of silently skipping patch`() {
        val linuxDir = tmp.newFolder("no-etc")
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            RootfsPatcher().patch(linuxDir)
        }
        assertFalse(File(linuxDir, "etc").exists())

        val outside = tmp.newFolder("outside-etc")
        val symlinkRoot = tmp.newFolder("linked-etc-root")
        java.nio.file.Files.createSymbolicLink(File(symlinkRoot, "etc").toPath(), outside.toPath())
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            RootfsPatcher().patch(symlinkRoot)
        }
        assertFalse(File(outside, "resolv.conf").exists())
        assertFalse(File(outside, ".rikkahub-patched").exists())
    }

    @Test
    fun `recoverable task overlay self heals patched files from chmod 000 directories and symlinks`() {
        val taskRoot = tmp.newFolder("recoverable-task")
        File(taskRoot, "etc/apk").mkdirs()
        File(taskRoot, "etc/apk/repositories")
            .writeText("https://dl-cdn.alpinelinux.org/alpine/v3.21/main\n")
        val patcher = RootfsPatcher()
        val options = RootfsPatchOptions(
            nameservers = listOf("10.0.0.2"),
            groupIds = listOf(2000L),
        )
        patcher.patch(taskRoot, options, recoverableGeneratedFiles = true)
        val outside = tmp.newFile("outside-patched-file").apply { writeText("OUTSIDE") }
        val outsideMode = PosixFilePermissions.toString(Files.getPosixFilePermissions(outside.toPath()))
        val targets = listOf(
            ".rikkahub-patched",
            "resolv.conf",
            ".rikkahub-resolv.conf",
            "hosts",
            "hostname",
            "group",
            "default/locale",
            "apk/repositories",
        )
        for (rel in targets) {
            val file = File(taskRoot, "etc/$rel")
            assertTrue("expected initial $rel", file.isFile)

            Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("---------"))
            patcher.patch(taskRoot, options, recoverableGeneratedFiles = true)
            assertTrue("/etc/$rel must heal from chmod 000", file.isFile && file.canRead())
            assertEquals(
                "rw-r--r--",
                PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath())),
            )

            Files.delete(file.toPath())
            assertTrue(file.mkdir())
            File(file, "nested.txt").writeText("NESTED")
            Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("r-xr-xr-x"))
            patcher.patch(taskRoot, options, recoverableGeneratedFiles = true)
            assertFalse(
                "/etc/$rel must not remain a directory",
                Files.isDirectory(file.toPath(), LinkOption.NOFOLLOW_LINKS),
            )
            assertTrue("/etc/$rel must heal from directory", file.isFile && file.canRead())
            assertEquals(
                "rw-r--r--",
                PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath())),
            )

            Files.delete(file.toPath())
            Files.createSymbolicLink(file.toPath(), outside.toPath())
            patcher.patch(taskRoot, options, recoverableGeneratedFiles = true)
            assertFalse("/etc/$rel must not remain a symlink", Files.isSymbolicLink(file.toPath()))
            assertTrue("/etc/$rel must heal from symlink", file.isFile && file.canRead())
            assertEquals("OUTSIDE", outside.readText())
            assertEquals(
                outsideMode,
                PosixFilePermissions.toString(Files.getPosixFilePermissions(outside.toPath())),
            )
        }
        assertEquals(listOf("10.0.0.2"), nameservers(taskRoot))
        assertEquals(options.signature(), marker(taskRoot))
        assertTrue(File(taskRoot, "etc/hosts").readText().contains("localhost"))
        assertTrue(File(taskRoot, "etc/default/locale").readText().contains("LANG="))
        assertTrue(File(taskRoot, "etc/group").readText().contains("android_gid_2000"))
    }

    @Test
    fun `shared rootfs patching stays fail closed for corrupted generated marker`() {
        val linuxDir = newLinuxDir("shared-fail-closed-file")
        RootfsPatcher().patch(linuxDir)
        val marker = File(linuxDir, "etc/.rikkahub-patched")
        Files.setPosixFilePermissions(marker.toPath(), PosixFilePermissions.fromString("---------"))
        org.junit.Assert.assertThrows(AccessDeniedException::class.java) {
            RootfsPatcher().patch(linuxDir)
        }
        assertTrue(marker.isFile)
        assertEquals(
            "---------",
            PosixFilePermissions.toString(Files.getPosixFilePermissions(marker.toPath())),
        )

        val directoryLinux = newLinuxDir("shared-fail-closed-dir")
        RootfsPatcher().patch(directoryLinux)
        val dirMarker = File(directoryLinux, "etc/.rikkahub-patched")
        Files.delete(dirMarker.toPath())
        assertTrue(dirMarker.mkdir())
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            RootfsPatcher().patch(directoryLinux)
        }
        assertTrue(Files.isDirectory(dirMarker.toPath(), LinkOption.NOFOLLOW_LINKS))
    }
}
