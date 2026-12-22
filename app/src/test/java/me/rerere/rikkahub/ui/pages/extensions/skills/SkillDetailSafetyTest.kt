package me.rerere.rikkahub.ui.pages.extensions.skills

import java.io.File
import java.io.IOException
import java.nio.file.Files
import me.rerere.rikkahub.data.files.SkillManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SkillDetailSafetyTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun collectPaths(nodes: List<SkillFileNode>): List<String> = nodes.flatMap { node ->
        when (node) {
            is SkillFileNode.FileNode -> listOf(node.skillFile.relativePath)
            is SkillFileNode.DirNode -> listOf(node.relativePath) + collectPaths(node.children)
        }
    }

    private fun validSkillContent(name: String) = """
        ---
        name: $name
        description: safe skill $name
        ---
        body for $name
    """.trimIndent()

    @Test
    fun `tree skips symlinked files directories and loops`() {
        val root = tmp.newFolder("skill")
        File(root, "SKILL.md").writeText(validSkillContent("safe"))
        val sub = File(root, "scripts").apply { mkdirs() }
        File(sub, "run.sh").writeText("echo hi")

        val outside = tmp.newFolder("outside")
        File(outside, "secret.md").writeText("secret")
        Files.createSymbolicLink(File(root, "secret-link.md").toPath(), File(outside, "secret.md").toPath())
        Files.createSymbolicLink(File(root, "outside-dir").toPath(), outside.toPath())
        // Self-referential directory symlink would otherwise recurse forever.
        Files.createSymbolicLink(File(root, "loop").toPath(), root.toPath())

        val paths = collectPaths(buildSkillFileTree(root))

        assertTrue(paths.contains("SKILL.md"))
        assertTrue(paths.contains("scripts"))
        assertTrue(paths.contains("scripts/run.sh"))
        assertFalse(paths.any { it.contains("secret") })
        assertFalse(paths.any { it.contains("outside-dir") })
        assertFalse(paths.any { it.contains("loop") })

        // A symlinked root directory is not listed either.
        val linkedRoot = File(tmp.root, "linked-root")
        Files.createSymbolicLink(linkedRoot.toPath(), root.toPath())
        assertTrue(buildSkillFileTree(linkedRoot).isEmpty())
    }

    @Test(timeout = 5_000)
    fun `tree and editor guards skip and reject a FIFO`() {
        val root = tmp.newFolder("fifo-skill")
        File(root, "SKILL.md").writeText(validSkillContent("fifo"))
        val fifo = File(root, "pipe.md")
        val created = runCatching {
            ProcessBuilder("mkfifo", fifo.absolutePath).start().waitFor()
        }.getOrDefault(-1)
        assumeTrue("mkfifo is unavailable on this platform", created == 0)

        val paths = collectPaths(buildSkillFileTree(root))
        assertFalse(paths.contains("pipe.md"))
        assertFalse(isEditableSkillFile(SkillFile(fifo, "pipe.md")))
        try {
            readSkillFileForDetail(SkillFile(fifo, "pipe.md"))
            fail("expected FIFO read to be rejected")
        } catch (_: IOException) {
            // expected
        }
    }

    @Test
    fun `detail read is bounded nofollow and editable check enforces size`() {
        val root = tmp.newFolder("read-skill")
        val ok = File(root, "notes.md").apply { writeText("hello") }
        assertEquals("hello", readSkillFileForDetail(SkillFile(ok, "notes.md")))
        assertTrue(isEditableSkillFile(SkillFile(ok, "notes.md")))

        val big = File(root, "big.md").apply {
            writeBytes(ByteArray((SkillManager.MAX_SKILL_FILE_BYTES + 1).toInt()))
        }
        assertFalse(isEditableSkillFile(SkillFile(big, "big.md")))
        try {
            readSkillFileForDetail(SkillFile(big, "big.md"))
            fail("expected oversized read to fail")
        } catch (e: SkillManager.SkillFileTooLargeException) {
            assertTrue(e.lengthBytes > SkillManager.MAX_SKILL_FILE_BYTES)
        }

        val outside = tmp.newFile("outside-secret.md").apply { writeText("secret") }
        val link = File(root, "link.md")
        Files.createSymbolicLink(link.toPath(), outside.toPath())
        assertFalse(isEditableSkillFile(SkillFile(link, "link.md")))
        try {
            readSkillFileForDetail(SkillFile(link, "link.md"))
            fail("expected symlink read to fail")
        } catch (_: IOException) {
            // expected
        }

        val paths = collectPaths(buildSkillFileTree(root))
        assertTrue(paths.contains("notes.md"))
        assertFalse(paths.contains("link.md"))
    }

    @Test
    fun `new file dialog path validation rejects root SKILL_md and alias forms`() {
        assertFalse(isValidNewSkillFilePath("SKILL.md"))
        assertFalse(isValidNewSkillFilePath("./SKILL.md"))
        assertFalse(isValidNewSkillFilePath("a/../SKILL.md"))
        assertFalse(isValidNewSkillFilePath("dir//file"))
        assertFalse(isValidNewSkillFilePath("../escape.md"))
        assertFalse(isValidNewSkillFilePath("/absolute.md"))
        assertFalse(isValidNewSkillFilePath("dir\\file.md"))
        assertTrue(isValidNewSkillFilePath("notes.md"))
        assertTrue(isValidNewSkillFilePath("scripts/run.js"))
    }

    @Test
    fun `tree enforces depth and entry caps`() {
        val root = tmp.newFolder("caps-skill")
        var current = root
        repeat(6) { i ->
            current = File(current, "d$i").apply { mkdirs() }
            File(current, "f$i.md").writeText("x")
        }

        val shallow = collectPaths(buildSkillFileTree(root, maxDepth = 2))
        assertTrue(shallow.any { it.endsWith("f0.md") })
        assertTrue(shallow.any { it.endsWith("f1.md") })
        assertFalse(shallow.any { it.endsWith("f2.md") })
        assertFalse(shallow.any { it.endsWith("f5.md") })
        assertTrue(shallow.maxOf { path -> path.count { it == '/' } } <= 2)

        val manyRoot = tmp.newFolder("many-skill")
        repeat(10) { File(manyRoot, "file$it.md").writeText("x") }
        val capped = collectPaths(buildSkillFileTree(manyRoot, maxEntries = 3))
        assertEquals(3, capped.size)
    }
}
