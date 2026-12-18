package me.rerere.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.OutputStream
import java.util.zip.GZIPOutputStream

class RootfsInstallerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `extract skips OTHER entry data exactly once`() {
        // OTHER 条目 (如 GNU sparse) 带 size>0 数据区, 双重 skip 会让后续 header 错位
        val archive = tmp.newFile("rootfs.tar.gz")
        GZIPOutputStream(archive.outputStream()).use { out ->
            out.writeTarEntry("a.txt", '0', "hello".toByteArray())
            out.writeTarEntry("sparse.bin", 'S', ByteArray(700) { 1 })
            out.writeTarEntry("b.txt", '0', "world".toByteArray())
            out.write(ByteArray(TAR_BLOCK * 2))
        }

        val target = tmp.newFolder("out")
        createInstaller().extractTar(archive, target) {}

        assertEquals("hello", File(target, "a.txt").readText())
        assertEquals("world", File(target, "b.txt").readText())
        assertFalse(File(target, "sparse.bin").exists())
    }

    @Test
    fun `extract handles directories and zero size entries`() {
        val archive = tmp.newFile("rootfs.tar.gz")
        GZIPOutputStream(archive.outputStream()).use { out ->
            out.writeTarEntry("dir/", '5', ByteArray(0))
            out.writeTarEntry("dir/file.txt", '0', "content".toByteArray())
            out.write(ByteArray(TAR_BLOCK * 2))
        }

        val target = tmp.newFolder("out")
        createInstaller().extractTar(archive, target) {}

        assertEquals(true, File(target, "dir").isDirectory)
        assertEquals("content", File(target, "dir/file.txt").readText())
    }

    @Test
    fun `rootfs without bin slash sh is not usable`() {
        val linuxDir = tmp.newFolder("linux")
        assertFalse(hasUsableRootfsDir(linuxDir))
        File(linuxDir, "bin").mkdirs()
        assertFalse(hasUsableRootfsDir(linuxDir))
    }

    @Test
    fun `rootfs with bin slash sh file is usable`() {
        val linuxDir = tmp.newFolder("linux")
        File(linuxDir, "bin").mkdirs()
        File(linuxDir, "bin/sh").writeText("#!fake\n")
        assertTrue(hasUsableRootfsDir(linuxDir))
    }

    @Test
    fun `rootfs with bin slash sh symlink is usable`() {
        val linuxDir = tmp.newFolder("linux")
        File(linuxDir, "bin").mkdirs()
        File(linuxDir, "bin/bash").writeText("#!fake\n")
        java.nio.file.Files.createSymbolicLink(
            File(linuxDir, "bin/sh").toPath(),
            java.io.File("bash").toPath(),
        )
        assertTrue(hasUsableRootfsDir(linuxDir))
    }

    @Test
    fun `extract rejects oversized LONG_NAME meta entry`() {
        // 恶意归档可给 LONG_NAME/PAX 声明超大 size; readExactly 有 1MB 上限,
        // 必须在分配缓冲前拒绝而不是 OOM。
        val archive = tmp.newFile("evil.tar.gz")
        GZIPOutputStream(archive.outputStream()).use { out ->
            out.writeTarEntry("payload.txt", '0', "x".toByteArray())
            val header = ByteArray(TAR_BLOCK)
            "long.bin".toByteArray(Charsets.UTF_8).copyInto(header, 0)
            "0000644".toByteArray().copyInto(header, 100)
            (2L * 1024 * 1024).toOctalField().copyInto(header, 124)
            header[156] = 'L'.code.toByte()
            out.write(header)
        }

        val target = tmp.newFolder("out")
        assertThrows(IllegalArgumentException::class.java) {
            createInstaller().extractTar(archive, target) {}
        }
        // 已解压的正常条目保留, 但从巨型元数据条目起不再继续
        assertEquals("x", File(target, "payload.txt").readText())
    }

    @Test
    fun `installFromAssetOrUrl restores previous usable rootfs when patcher throws`() {
        val wsRoot = tmp.newFolder("ws-rollback")
        val manager = WorkspaceManager(wsRoot)
        val root = "ws1"
        manager.ensureWorkspace(root)
        val linuxDir = manager.linuxDir(root)
        File(linuxDir, "bin").mkdirs()
        File(linuxDir, "bin/sh").writeText("#!/bin/sh\necho OLD_ROOTFS\n")
        File(linuxDir, "marker.txt").writeText("keep-me")

        val archive = tmp.newFile("new-rootfs.tar.gz")
        GZIPOutputStream(archive.outputStream()).use { out ->
            out.writeTarEntry("bin/", '5', ByteArray(0))
            out.writeTarEntry("bin/sh", '0', "#!/bin/sh\necho NEW_ROOTFS\n".toByteArray())
            out.write(ByteArray(TAR_BLOCK * 2))
        }

        val installer = RootfsInstaller(
            manager = manager,
            patchAction = { throw IllegalStateException("simulated patch failure") },
        )
        assertThrows(IllegalStateException::class.java) {
            installer.installFromAssetOrUrl(
                root = root,
                assetName = "rootfs.tar.gz",
                openBundledAsset = { archive.inputStream() },
                url = null,
            )
        }

        // Previous working rootfs MUST be restored completely intact!
        assertTrue(hasUsableRootfsDir(linuxDir))
        assertEquals("keep-me", File(linuxDir, "marker.txt").readText())
        assertTrue(File(linuxDir, "bin/sh").readText().contains("OLD_ROOTFS"))
    }

    @Test
    fun `extract handles archive root dot-slash entries and global pax headers`() {
        // Official Alpine/Debian rootfs tarballs start with "./" directory entries and may include
        // PAX global headers ('g'). Previously normalizeTarPath("./") threw "Rootfs entry path is blank".
        val archive = tmp.newFile("alpine-minirootfs.tar.gz")
        GZIPOutputStream(archive.outputStream()).use { out ->
            out.writeTarEntry("pax_global_header", 'g', "20 comment=test\n".toByteArray())
            out.writeTarEntry("./", '5', ByteArray(0))
            out.writeTarEntry(".", '5', ByteArray(0))
            out.writeTarEntry("./bin/", '5', ByteArray(0))
            out.writeTarEntry("./bin/busybox", '0', "#!/bin/sh\n".toByteArray())
            out.writeTarEntry("././etc/alpine-release", '0', "3.21.3\n".toByteArray())
            out.write(ByteArray(TAR_BLOCK * 2))
        }

        val target = tmp.newFolder("alpine-out")
        createInstaller().extractTar(archive, target) {}

        assertTrue(File(target, "bin/busybox").isFile)
        assertEquals("3.21.3\n", File(target, "etc/alpine-release").readText())
    }

    @Test
    fun `extract still rejects parent directory traversal`() {
        val archive = tmp.newFile("escape.tar.gz")
        GZIPOutputStream(archive.outputStream()).use { out ->
            out.writeTarEntry("./../evil.txt", '0', "nope".toByteArray())
            out.write(ByteArray(TAR_BLOCK * 2))
        }
        val target = tmp.newFolder("escape-out")
        assertThrows(IllegalArgumentException::class.java) {
            createInstaller().extractTar(archive, target) {}
        }
    }

    @Test
    fun `proot shell runner falls back to bin sh when bash is absent`() {
        val linuxDir = tmp.newFolder("alpine-linux")
        File(linuxDir, "bin").mkdirs()
        File(linuxDir, "bin/sh").writeText("#!sh\n")
        val runner = ProotShellRunner(tmp.newFolder("native-lib"))
        assertEquals(listOf("/bin/sh", "-c"), runner.resolveShellSpec(linuxDir))

        File(linuxDir, "bin/bash").writeText("#!bash\n")
        assertEquals(listOf("/bin/bash", "-l", "-c"), runner.resolveShellSpec(linuxDir))
    }

    @Test
    fun `rootfs patcher enables alpine community repository when commented out`() {
        val linuxDir = tmp.newFolder("alpine-patch")
        File(linuxDir, "etc/apk").mkdirs()
        File(linuxDir, "etc/apk/repositories").writeText(
            "https://dl-cdn.alpinelinux.org/alpine/v3.21/main\n" +
                "#https://dl-cdn.alpinelinux.org/alpine/v3.21/community\n"
        )
        RootfsPatcher().patch(linuxDir)
        val repos = File(linuxDir, "etc/apk/repositories").readText()
        assertTrue(repos.lines().any { it.trim() == "https://dl-cdn.alpinelinux.org/alpine/v3.21/community" })
    }

    @Test
    fun `extract rejects writing through absolute symlink escaping rootfs`() {
        val outside = tmp.newFolder("outside-dir")
        val archive = tmp.newFile("symlink-escape.tar.gz")
        GZIPOutputStream(archive.outputStream()).use { out ->
            out.writeTarSymlink("escape", outside.absolutePath)
            out.writeTarEntry("escape/pwned.txt", '0', "escaped".toByteArray())
            out.write(ByteArray(TAR_BLOCK * 2))
        }
        val target = tmp.newFolder("symlink-escape-out")
        assertThrows(IllegalArgumentException::class.java) {
            createInstaller().extractTar(archive, target) {}
        }
        assertFalse(File(outside, "pwned.txt").exists())
    }

    @Test
    fun `extract allows writing through internal relative merged-usr symlink strictly inside rootfs`() {
        val archive = tmp.newFile("merged-usr.tar.gz")
        GZIPOutputStream(archive.outputStream()).use { out ->
            out.writeTarEntry("usr/bin/", '5', ByteArray(0))
            out.writeTarSymlink("bin", "usr/bin")
            out.writeTarEntry("bin/hello", '0', "ok\n".toByteArray())
            out.write(ByteArray(TAR_BLOCK * 2))
        }
        val target = tmp.newFolder("merged-usr-out")
        createInstaller().extractTar(archive, target) {}
        assertEquals("ok\n", File(target, "usr/bin/hello").readText())
    }

    @Test
    fun `readResult enforces exact UTF-8 byte caps without splitting multibyte chars or enforcing 1024-char floor`() {
        // Reproduces round-2 audit #5: continuous 3-byte Chinese chars with 4000B / 500B caps.
        val process = ProcessBuilder(
            "/bin/sh",
            "-c",
            "i=0; while [ \$i -lt 300 ]; do printf '中中中中中中中中中中'; i=\$((i+1)); done; " +
                "i=0; while [ \$i -lt 200 ]; do printf '错错错错错错错错错错' >&2; i=\$((i+1)); done",
        ).start()
        val result = process.readResult(
            timeoutMillis = 10_000L,
            maxStdoutBytes = 4_000,
            maxStderrBytes = 500,
        )
        assertEquals(0, result.exitCode)
        assertTrue(result.truncated)
        val stdoutBytes = result.stdout.toByteArray(Charsets.UTF_8).size
        val stderrBytes = result.stderr.toByteArray(Charsets.UTF_8).size
        assertTrue("stdoutBytes=$stdoutBytes must be <= 4000", stdoutBytes in 3_997..4_000)
        assertTrue("stderrBytes=$stderrBytes must be <= 500 (not raised to 1024 chars)", stderrBytes in 497..500)
        assertFalse(result.stdout.contains('\uFFFD'))
        assertFalse(result.stderr.contains('\uFFFD'))
    }

    private fun createInstaller() = RootfsInstaller(WorkspaceManager(tmp.newFolder()))

    private fun OutputStream.writeTarSymlink(name: String, linkTarget: String) {
        val header = ByteArray(TAR_BLOCK)
        name.toByteArray(Charsets.UTF_8).copyInto(header, 0)
        "0000777".toByteArray().copyInto(header, 100)
        0L.toOctalField().copyInto(header, 124)
        header[156] = '2'.code.toByte()
        linkTarget.toByteArray(Charsets.UTF_8).copyInto(header, 157)
        write(header)
    }

    private fun OutputStream.writeTarEntry(name: String, type: Char, data: ByteArray) {
        val header = ByteArray(TAR_BLOCK)
        name.toByteArray(Charsets.UTF_8).copyInto(header, 0)
        "0000755".toByteArray().copyInto(header, 100)
        data.size.toLong().toOctalField().copyInto(header, 124)
        header[156] = type.code.toByte()
        write(header)
        write(data)
        val padding = (TAR_BLOCK - data.size % TAR_BLOCK) % TAR_BLOCK
        write(ByteArray(padding))
    }

    private fun Long.toOctalField(): ByteArray =
        toString(8).padStart(11, '0').toByteArray(Charsets.UTF_8)

    companion object {
        private const val TAR_BLOCK = 512
    }
}
