package me.rerere.workspace

import com.sun.net.httpserver.HttpServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.OutputStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.zip.GZIPOutputStream

class RootfsInstallerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `patch replaces linked leaves but never modifies their targets`() {
        val linux = tmp.newFolder("guest")
        val etc = linux.resolve("etc").apply { mkdir() }
        val outside = tmp.newFile("host").apply { writeText("untouched") }
        for (name in listOf("hosts", "hostname", "group", "resolv.conf", ".resolv.conf.tmp", ".rikkahub-patched")) {
            java.nio.file.Files.createSymbolicLink(etc.resolve(name).toPath(), outside.toPath())
        }
        RootfsPatcher().patch(linux)
        assertEquals("untouched", outside.readText())
        assertTrue(etc.resolve("hosts").readText().contains("localhost"))
        assertFalse(java.nio.file.Files.isSymbolicLink(etc.resolve(".rikkahub-patched").toPath()))
    }

    @Test
    fun `patch rejects symlink parents without writing completion marker`() {
        val linux = tmp.newFolder("guest")
        val etc = linux.resolve("etc").apply { mkdir() }
        val outside = tmp.newFolder("private")
        java.nio.file.Files.createSymbolicLink(etc.resolve("default").toPath(), outside.toPath())
        assertThrows(IllegalArgumentException::class.java) { RootfsPatcher().patch(linux) }
        assertFalse(etc.resolve(".rikkahub-patched").exists())
        assertFalse(outside.resolve("locale").exists())
    }

    @Test
    fun `PAX records must advance and stay within the entry`() {
        for ((i, record) in listOf("0 path=x\n", "-1 path=x\n", "2147483647 path=x\n").withIndex()) {
            val archive = tmp.newFile("pax-$i.tar.gz")
            GZIPOutputStream(archive.outputStream()).use { it.writeTarEntry("pax", 'x', record.toByteArray()) }
            assertThrows(IllegalArgumentException::class.java) {
                createInstaller().extractTar(archive, tmp.newFolder()) {}
            }
        }
    }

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
    fun `extract preserves spaces in tar file names`() {
        val archive = tmp.newFile("spaces.tar.gz")
        GZIPOutputStream(archive.outputStream()).use { out ->
            out.writeTarEntry("dir with space/name with space .txt ", '0', "content".toByteArray())
            out.write(ByteArray(TAR_BLOCK * 2))
        }
        val target = tmp.newFolder("spaces-out")
        createInstaller().extractTar(archive, target) {}
        assertEquals("content", File(target, "dir with space/name with space .txt ").readText())
    }

    @Test
    fun `archive format detection is case insensitive`() {
        assertEquals(RootfsInstaller.ArchiveFormat.TAR_XZ, RootfsInstaller.ArchiveFormat.fromUrl("https://x/rootfs.TAR.XZ?a=1"))
        assertEquals(RootfsInstaller.ArchiveFormat.TAR_XZ, RootfsInstaller.ArchiveFormat.fromUrl("https://x/rootfs.TxZ#frag"))
        assertEquals(RootfsInstaller.ArchiveFormat.TAR_GZ, RootfsInstaller.ArchiveFormat.fromUrl("https://x/rootfs.TAR.GZ"))
    }

    @Test
    fun `rootfs symlink sh must resolve to a regular file inside rootfs`() {
        val missingTarget = tmp.newFolder("missing-target")
        File(missingTarget, "bin").mkdirs()
        java.nio.file.Files.createSymbolicLink(
            File(missingTarget, "bin/sh").toPath(),
            java.nio.file.Path.of("does-not-exist"),
        )
        assertFalse(hasUsableRootfsDir(missingTarget))

        val escaping = tmp.newFolder("escaping-target")
        val outside = tmp.newFile("outside-sh").apply { writeText("#!/bin/sh\n") }
        File(escaping, "bin").mkdirs()
        java.nio.file.Files.createSymbolicLink(
            File(escaping, "bin/sh").toPath(),
            java.nio.file.Path.of("../../${outside.name}"),
        )
        assertFalse(hasUsableRootfsDir(escaping))

        val internalAbsolute = tmp.newFolder("absolute-internal")
        File(internalAbsolute, "usr/bin").mkdirs()
        File(internalAbsolute, "usr/bin/busybox").writeText("#!/bin/sh\n")
        File(internalAbsolute, "bin").mkdirs()
        java.nio.file.Files.createSymbolicLink(
            File(internalAbsolute, "bin/sh").toPath(),
            java.nio.file.Path.of("/usr/bin/busybox"),
        )
        assertTrue(hasUsableRootfsDir(internalAbsolute))
    }

    @Test
    fun `remote install requires expected sha256`() {
        val installer = createInstaller()
        assertThrows(IllegalArgumentException::class.java) {
            installer.install(
                root = "ws-remote",
                url = "https://example.invalid/rootfs.tar.gz",
                expectedSha256 = null,
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            installer.install(
                root = "ws-remote2",
                url = "https://example.invalid/rootfs.tar.gz",
                expectedSha256 = "not-a-sha",
            )
        }
    }

    @Test
    fun `bundled asset non-not-found io error is not swallowed into download`() {
        val installer = createInstaller()
        assertThrows(java.io.IOException::class.java) {
            installer.installFromAssetOrUrl(
                root = "ws-asset-error",
                assetName = "rootfs.tar.gz",
                openBundledAsset = { throw java.io.IOException("corrupt asset stream") },
                url = "https://example.invalid/rootfs.tar.gz",
                expectedSha256 = null,
            )
        }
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
    fun `fresh install patch failure removes unpatched rootfs instead of leaving it READY-like`() {
        val wsRoot = tmp.newFolder("ws-fresh-rollback")
        val manager = WorkspaceManager(wsRoot)
        val root = "ws1"
        manager.ensureWorkspace(root)
        val linuxDir = manager.linuxDir(root)
        assertFalse(manager.hasRootfs(root))

        val archive = tmp.newFile("fresh-rootfs.tar.gz")
        GZIPOutputStream(archive.outputStream()).use { out ->
            out.writeTarEntry("bin/", '5', ByteArray(0))
            out.writeTarEntry("bin/sh", '0', "#!/bin/sh\necho UNPATCHED\n".toByteArray())
            out.write(ByteArray(TAR_BLOCK * 2))
        }
        val installer = RootfsInstaller(
            manager = manager,
            patchAction = { throw IllegalStateException("simulated fresh patch failure") },
        )
        assertThrows(IllegalStateException::class.java) {
            installer.installFromAssetOrUrl(
                root = root,
                assetName = "rootfs.tar.gz",
                openBundledAsset = { archive.inputStream() },
                url = null,
            )
        }

        assertFalse(
            "failed fresh install must not leave a usable unpatched rootfs behind",
            manager.hasRootfs(root),
        )
        assertFalse(
            "unpatched bin/sh must not survive a failed fresh install",
            File(linuxDir, "bin/sh").exists(),
        )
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
    fun `PAX header without path keeps LONG_NAME pending name`() {
        val archive = tmp.newFile("pax-preserve-long-name.tar.gz")
        GZIPOutputStream(archive.outputStream()).use { out ->
            // LONG_NAME payload must be padded to 512.
            val longName = "long-name.txt".toByteArray()
            val longHeader = ByteArray(TAR_BLOCK)
            "ignored".toByteArray().copyInto(longHeader, 0)
            "0000644".toByteArray().copyInto(longHeader, 100)
            longName.size.toLong().toOctalField().copyInto(longHeader, 124)
            longHeader[156] = 'L'.code.toByte()
            out.write(longHeader)
            out.write(longName)
            out.write(ByteArray(TAR_BLOCK - longName.size % TAR_BLOCK))
            // PAX record with a non-path keyword must not clear pending LONG_NAME.
            val paxRecord = "16 comment=test\n".toByteArray()
            out.writeTarEntry("pax", 'x', paxRecord)
            out.writeTarEntry("placeholder.txt", '0', "pax".toByteArray())
            out.write(ByteArray(TAR_BLOCK * 2))
        }
        val target = tmp.newFolder("pax-preserve-out")
        createInstaller().extractTar(archive, target) {}
        assertEquals("pax", File(target, "long-name.txt").readText())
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

    private fun nameservers(linuxDir: File) = File(linuxDir, "etc/resolv.conf").readLines()
        .filter { it.startsWith("nameserver ") }.map { it.removePrefix("nameserver ") }

    private fun patchDns(linuxDir: File, vararg servers: String) =
        RootfsPatcher().patch(linuxDir, RootfsPatchOptions(nameservers = servers.toList()))

    @Test
    fun `generated dns follows the device network`() {
        val linuxDir = tmp.newFolder("dns-switch").apply { resolve("etc").mkdirs() }
        patchDns(linuxDir, "192.168.1.1")
        assertEquals(listOf("192.168.1.1"), nameservers(linuxDir))
        patchDns(linuxDir)
        assertEquals("no addresses must not bring back public defaults", listOf("192.168.1.1"), nameservers(linuxDir))
        patchDns(linuxDir, "10.0.0.1", "10.0.0.2")
        assertEquals(listOf("10.0.0.1", "10.0.0.2"), nameservers(linuxDir))
        patchDns(linuxDir, "192.168.1.1")
        assertEquals(listOf("192.168.1.1"), nameservers(linuxDir))
    }

    @Test
    fun `default dns is replaced once the device reports addresses`() {
        val linuxDir = tmp.newFolder("dns-default").apply { resolve("etc").mkdirs() }
        patchDns(linuxDir)
        assertTrue("1.1.1.1" in nameservers(linuxDir))
        patchDns(linuxDir, "192.168.1.1")
        assertEquals(listOf("192.168.1.1"), nameservers(linuxDir))
    }

    @Test
    fun `edited dns is never replaced`() {
        for (edit in listOf<(String) -> String>(
            { "nameserver 9.9.9.9\n" },
            { it.replace("192.168.1.1", "9.9.9.9") },
            { it + "search lan\n" },
        )) {
            val linuxDir = tmp.newFolder().apply { resolve("etc").mkdirs() }
            patchDns(linuxDir, "192.168.1.1")
            val file = File(linuxDir, "etc/resolv.conf")
            val edited = edit(file.readText()).also(file::writeText)
            patchDns(linuxDir, "10.0.0.1")
            assertEquals(edited, file.readText())
        }
    }

    @Test
    fun `dns written before the record existed is recognised from the marker`() {
        for (userEdited in listOf(false, true)) {
            val linuxDir = tmp.newFolder().apply { resolve("etc").mkdirs() }
            patchDns(linuxDir, "192.168.1.1")
            assertTrue(File(linuxDir, "etc/.rikkahub-resolv.conf").delete())
            if (userEdited) File(linuxDir, "etc/resolv.conf").appendText("# mine\n")
            patchDns(linuxDir, "10.0.0.1")
            assertEquals(listOf(if (userEdited) "192.168.1.1" else "10.0.0.1"), nameservers(linuxDir))
        }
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

    @Test
    fun `extract rejects hard link whose source is an archive symlink`() {
        val outside = tmp.newFile("host-secret.txt").apply { writeText("HOST_SECRET_CONTENT") }
        val archive = tmp.newFile("hardlink-symlink.tar.gz")
        GZIPOutputStream(archive.outputStream()).use { out ->
            out.writeTarSymlink("victim", outside.absolutePath)
            out.writeTarHardlink("leak", "victim")
            out.write(ByteArray(TAR_BLOCK * 2))
        }
        val target = tmp.newFolder("hardlink-symlink-out")
        assertThrows(IllegalArgumentException::class.java) {
            createInstaller().extractTar(archive, target) {}
        }
        assertFalse(
            "symlink-sourced hard link must not be created",
            Files.exists(target.toPath().resolve("leak"), LinkOption.NOFOLLOW_LINKS),
        )
        assertTrue(
            "the archive symlink itself is still extracted as a symlink",
            Files.isSymbolicLink(target.toPath().resolve("victim")),
        )
        val leaked = Files.walk(target.toPath()).use { paths ->
            paths.filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }
                .anyMatch { path ->
                    runCatching { Files.readString(path).contains("HOST_SECRET_CONTENT") }.getOrDefault(false)
                }
        }
        assertFalse("host content must never be copied into rootfs", leaked)
    }

    @Test
    fun `extract still supports hard links to regular archived files`() {
        val archive = tmp.newFile("hardlink-regular.tar.gz")
        GZIPOutputStream(archive.outputStream()).use { out ->
            out.writeTarEntry("a.txt", '0', "payload".toByteArray())
            out.writeTarHardlink("b.txt", "a.txt")
            out.write(ByteArray(TAR_BLOCK * 2))
        }
        val target = tmp.newFolder("hardlink-regular-out")
        createInstaller().extractTar(archive, target) {}
        assertEquals("payload", File(target, "b.txt").readText())
    }

    @Test
    fun `rootfs download url policy requires https outside loopback`() {
        RootfsInstaller.requireAllowedDownloadUrl("https://example.com/rootfs.tar.gz")
        RootfsInstaller.requireAllowedDownloadUrl("http://127.0.0.1:8080/rootfs.tar.gz")
        RootfsInstaller.requireAllowedDownloadUrl("http://localhost:8080/rootfs.tar.gz")
        RootfsInstaller.requireAllowedDownloadUrl("http://[::1]:8080/rootfs.tar.gz")

        assertThrows(IllegalArgumentException::class.java) {
            RootfsInstaller.requireAllowedDownloadUrl("http://example.com/rootfs.tar.gz")
        }
        assertThrows(IllegalArgumentException::class.java) {
            RootfsInstaller.requireAllowedDownloadUrl("ftp://example.com/rootfs.tar.gz")
        }
        assertThrows(IllegalArgumentException::class.java) {
            RootfsInstaller.requireAllowedDownloadUrl("https://")
        }
    }

    @Test
    fun `install rejects plaintext remote url even with expected sha256`() {
        val installer = createInstaller()
        val error = assertThrows(IllegalArgumentException::class.java) {
            installer.install(
                root = "ws-http",
                url = "http://example.com/rootfs.tar.gz",
                expectedSha256 = "a".repeat(64),
            )
        }
        assertTrue(error.message.orEmpty().contains("https"))
    }

    @Test
    fun `download rejects loopback redirect to plaintext external host`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/redirect") { exchange ->
            exchange.responseHeaders.add("Location", "http://192.0.2.1/rootfs.tar.gz")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        server.start()
        try {
            val installer = createInstaller()
            val error = assertThrows(IllegalArgumentException::class.java) {
                installer.install(
                    root = "ws-redirect",
                    url = "http://127.0.0.1:${server.address.port}/redirect",
                    expectedSha256 = "a".repeat(64),
                )
            }
            assertTrue(error.message.orEmpty().contains("https"))
        } finally {
            server.stop(0)
        }
    }

    private fun createInstaller() = RootfsInstaller(WorkspaceManager(tmp.newFolder()))

    private fun OutputStream.writeTarHardlink(name: String, linkTarget: String) {
        val header = ByteArray(TAR_BLOCK)
        name.toByteArray(Charsets.UTF_8).copyInto(header, 0)
        "0000644".toByteArray().copyInto(header, 100)
        0L.toOctalField().copyInto(header, 124)
        header[156] = '1'.code.toByte()
        linkTarget.toByteArray(Charsets.UTF_8).copyInto(header, 157)
        write(header)
    }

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
