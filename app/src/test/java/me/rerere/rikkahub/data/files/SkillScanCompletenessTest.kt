package me.rerere.rikkahub.data.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class SkillScanCompletenessTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun File.skill(name: String, content: String = "---\nname: $name\ndescription: d\n---\nbody") =
        File(this, name).apply { mkdirs() }.also { File(it, "SKILL.md").writeText(content) }

    private val enabled = setOf("a", "b", "gone")

    private fun removed(scan: SkillScan) = confirmedRemovedSkills(enabled, scan)

    @Test
    fun `a complete scan confirms removed skills, including an empty directory`() {
        val root = tmp.newFolder("skills")
        assertEquals(enabled, removed(scanSkillsDirectoryDetailed(root)))
        root.skill("a")
        root.skill("b")
        File(root, "notes").mkdirs()
        File(root, "file.txt").writeText("x")
        Files.createSymbolicLink(File(root, "link").toPath(), File(root, "a").toPath())
        val scan = scanSkillsDirectoryDetailed(root)
        assertTrue("entries that cannot be skills do not make it incomplete", scan.complete)
        assertEquals(setOf("gone"), removed(scan))
    }

    @Test
    fun `an unparsable manifest keeps every enabled skill`() {
        val root = tmp.newFolder("skills")
        root.skill("a")
        root.skill("b", content = "---\nname: ")
        val scan = scanSkillsDirectoryDetailed(root)
        assertEquals(listOf("a"), scan.skills.map { it.name })
        assertFalse(scan.complete)
        assertEquals(emptySet<String>(), removed(scan))
    }

    @Test
    fun `reaching a scan limit keeps every enabled skill`() {
        val root = tmp.newFolder("skills")
        root.skill("a")
        root.skill("b")
        assertTrue(scanSkillsDirectoryDetailed(root, maxSkillDirs = 2, maxEntries = 2).complete)
        assertFalse(scanSkillsDirectoryDetailed(root, maxSkillDirs = 1).complete)
        assertFalse(scanSkillsDirectoryDetailed(root, maxEntries = 1).complete)
    }

    @Test
    fun `an unreadable or missing root keeps every enabled skill`() {
        assertFalse(scanSkillsDirectoryDetailed(File(tmp.root, "missing")).complete)
        val root = tmp.newFolder("locked").apply { skill("a") }
        assumeTrue(root.setReadable(false) && root.listFiles() == null)
        try {
            assertEquals(emptySet<String>(), removed(scanSkillsDirectoryDetailed(root)))
        } finally {
            root.setReadable(true)
        }
    }
}
