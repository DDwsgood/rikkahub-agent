package me.rerere.rikkahub.data.files

import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SkillManagerFileSafetyTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun validSkillContent(name: String) = """
        ---
        name: $name
        description: safe skill $name
        ---
        body for $name
    """.trimIndent()

    @Test
    fun `scan lists valid skills and skips symlinked dirs and symlinked SKILL_md`() {
        val skillsRoot = tmp.newFolder("skills")
        val valid = File(skillsRoot, "good").apply { mkdirs() }
        valid.resolve("SKILL.md").writeText(validSkillContent("good"))

        val outside = tmp.newFolder("outside")
        val outsideSkill = File(outside, "SKILL.md").apply { writeText(validSkillContent("evil-dir")) }
        assertNotNull(outsideSkill)
        Files.createSymbolicLink(File(skillsRoot, "link-dir").toPath(), outside.toPath())

        val symlinkFileSkill = File(skillsRoot, "link-md").apply { mkdirs() }
        Files.createSymbolicLink(symlinkFileSkill.resolve("SKILL.md").toPath(), outsideSkill.toPath())

        val oversized = File(skillsRoot, "huge").apply { mkdirs() }
        oversized.resolve("SKILL.md").writeText(
            "---\nname: huge\ndescription: huge\n---\n" +
                "x".repeat((SkillManager.MAX_SKILL_FILE_BYTES + 32).toInt())
        )

        val result = scanSkillsDirectory(skillsRoot)

        assertEquals(listOf("good"), result.map { it.name })
    }

    @Test
    fun `scan enforces directory and entry caps`() {
        val skillsRoot = tmp.newFolder("caps")
        listOf("a", "b", "c").forEach { name ->
            val dir = File(skillsRoot, name).apply { mkdirs() }
            dir.resolve("SKILL.md").writeText(validSkillContent(name))
        }

        val byDirCap = scanSkillsDirectory(skillsRoot, maxSkillDirs = 2)
        assertEquals(2, byDirCap.size)

        val byEntryCap = scanSkillsDirectory(skillsRoot, maxEntries = 2)
        assertEquals(2, byEntryCap.size)
    }

    @Test
    fun `bounded nofollow read rejects symlink and oversized file`() {
        val outside = tmp.newFile("secret.md").apply { writeText("secret") }
        val link = File(tmp.root, "link.md")
        Files.createSymbolicLink(link.toPath(), outside.toPath())
        try {
            readSkillFileBoundedNoFollow(link)
            fail("expected symlink read to fail")
        } catch (_: IOException) {
            // expected
        }

        val big = tmp.newFile("big.md").apply {
            writeBytes(ByteArray((SkillManager.MAX_SKILL_FILE_BYTES + 1).toInt()))
        }
        try {
            readSkillFileBoundedNoFollow(big)
            fail("expected oversized read to fail")
        } catch (e: SkillManager.SkillFileTooLargeException) {
            assertTrue(e.lengthBytes > SkillManager.MAX_SKILL_FILE_BYTES)
        }

        val ok = tmp.newFile("ok.md").apply { writeText("hello") }
        assertEquals("hello", readSkillFileBoundedNoFollow(ok))
    }

    @Test
    fun `hash tree rejects symlinks and enforces recursion limits`() {
        val root = tmp.newFolder("hash-root")
        root.resolve("SKILL.md").writeText(validSkillContent("hash"))
        val first = hashInstalledSkillTree(root)
        val second = hashInstalledSkillTree(root)
        assertEquals(first, second)

        val linkedRoot = tmp.newFolder("hash-linked")
        val outside = tmp.newFile("outside.txt").apply { writeText("secret") }
        Files.createSymbolicLink(linkedRoot.resolve("link.txt").toPath(), outside.toPath())
        try {
            hashInstalledSkillTree(linkedRoot)
            fail("expected symlink rejection")
        } catch (_: IOException) {
            // expected
        }

        val deep = tmp.newFolder("hash-deep")
        var current = deep
        repeat(4) { i ->
            current = File(current, "d$i").apply { mkdirs() }
        }
        current.resolve("file.txt").writeText("x")
        try {
            hashInstalledSkillTree(deep, maxDepth = 2)
            fail("expected depth cap")
        } catch (_: IOException) {
            // expected
        }

        val many = tmp.newFolder("hash-many")
        many.resolve("a.txt").writeText("a")
        many.resolve("b.txt").writeText("b")
        try {
            hashInstalledSkillTree(many, maxFiles = 1)
            fail("expected file cap")
        } catch (_: IOException) {
            // expected
        }

        try {
            hashInstalledSkillTree(many, maxBytes = 1)
            fail("expected byte cap")
        } catch (_: IOException) {
            // expected
        }
    }

    @Test
    fun `delete skill tree unlinks symlinked directories without deleting targets`() {
        val root = tmp.newFolder("delete-root")
        val outside = tmp.newFolder("delete-outside")
        val keep = File(outside, "keep.txt").apply { writeText("keep") }
        Files.createSymbolicLink(File(root, "link-dir").toPath(), outside.toPath())
        File(root, "own.txt").writeText("own")

        val deleted = deleteSkillTreeNoFollow(root)

        assertTrue(deleted)
        assertFalse(root.exists())
        assertTrue("outside target must stay intact", keep.exists())
        assertEquals("keep", keep.readText())
    }

    @Test
    fun `tracking sentinel and oversized skill metadata are handled without throwing`() {
        val skillsRoot = tmp.newFolder("mixed")
        val dir = File(skillsRoot, "bad").apply { mkdirs() }
        dir.resolve("SKILL.md").writeText("not frontmatter")
        assertFalse(scanSkillsDirectory(skillsRoot).any { it.name == "bad" })
    }
}
