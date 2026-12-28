package me.rerere.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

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
}
