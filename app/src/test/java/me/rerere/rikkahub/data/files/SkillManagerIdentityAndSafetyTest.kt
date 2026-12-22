package me.rerere.rikkahub.data.files

import java.io.File
import java.nio.file.Files
import me.rerere.rikkahub.ui.pages.extensions.skills.SkillFileNode
import me.rerere.rikkahub.ui.pages.extensions.skills.buildSkillFileTree
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SkillManagerIdentityAndSafetyTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun validSkillContent(name: String, description: String = "safe skill $name") = """
        ---
        name: $name
        description: $description
        ---
        body for $name
    """.trimIndent()

    private fun makeSkill(root: File, dirName: String, content: String): File {
        val dir = File(root, dirName).apply { mkdirs() }
        File(dir, "SKILL.md").writeText(content)
        return dir
    }

    private fun collectPaths(nodes: List<SkillFileNode>): List<String> = nodes.flatMap { node ->
        when (node) {
            is SkillFileNode.FileNode -> listOf(node.skillFile.relativePath)
            is SkillFileNode.DirNode -> listOf(node.relativePath) + collectPaths(node.children)
        }
    }

    @Test
    fun `display name and directory name mismatch resolves across detail get_content and run_js seams`() {
        val root = tmp.newFolder("skills")
        val dir = makeSkill(
            root,
            "directory-name",
            validSkillContent("Display Name"),
        )
        val scriptsDir = File(dir, "scripts").apply { mkdirs() }
        val script = File(scriptsDir, "run.js").apply { writeText("console.log('ok')") }

        val listed = scanSkillsDirectory(root)
        assertEquals(listOf("Display Name"), listed.map { it.name })
        assertEquals(dir.canonicalFile, listed.single().skillDir.canonicalFile)

        assertEquals(dir.canonicalFile, resolveExistingSkillDirInRoot(root, "Display Name")?.canonicalFile)
        assertEquals(dir.canonicalFile, resolveExistingSkillDirInRoot(root, "directory-name")?.canonicalFile)

        val paths = collectPaths(buildSkillFileTree(resolveExistingSkillDirInRoot(root, "Display Name")!!))
        assertTrue(paths.contains("SKILL.md"))
        assertTrue(paths.contains("scripts/run.js"))

        val contentByDisplay = readSkillContentInRoot(root, "Display Name")
        assertNotNull(contentByDisplay)
        assertEquals("Display Name", contentByDisplay!!.name)
        assertTrue(contentByDisplay.contentMd.contains("body for Display Name"))
        assertEquals("Display Name", readSkillContentInRoot(root, "directory-name")?.name)

        assertTrue(readSkillBodyInRoot(root, "Display Name")!!.contains("body for Display Name"))
        assertTrue(readSkillBodyInRoot(root, "directory-name")!!.contains("body for Display Name"))

        // run_js resolves the skill directory and script through the same identity mapping.
        val resolvedScript = resolveSkillFileInRoot(root, "Display Name", "scripts/run.js")
        assertNotNull(resolvedScript)
        assertEquals(script.canonicalFile, resolvedScript!!.canonicalFile)
        assertEquals(
            script.canonicalFile,
            resolveSkillFileInRoot(root, "directory-name", "scripts/run.js")?.canonicalFile,
        )

        assertEquals("Display Name", getSkillMetadataInRoot(root, "directory-name")?.name)
    }

    @Test
    fun `delete by display name or directory name removes real directory and reports missing as false`() {
        val root = tmp.newFolder("skills")
        makeSkill(root, "directory-name", validSkillContent("Display Name"))
        makeSkill(root, "other-dir", validSkillContent("Other Name"))

        assertTrue(deleteSkillDirectoryInRoot(root, "Display Name"))
        assertFalse(File(root, "directory-name").exists())
        assertFalse(deleteSkillDirectoryInRoot(root, "Display Name"))

        assertTrue(deleteSkillDirectoryInRoot(root, "other-dir"))
        assertFalse(File(root, "other-dir").exists())
        assertFalse(deleteSkillDirectoryInRoot(root, "missing-skill"))
    }

    @Test
    fun `detail save and file delete work through display name when directory differs`() {
        val root = tmp.newFolder("skills")
        makeSkill(root, "directory-name", validSkillContent("Display Name"))

        assertTrue(
            saveSkillFileInRoot(
                root,
                "Display Name",
                "SKILL.md",
                validSkillContent("Display Name", description = "updated"),
            )
        )
        assertTrue(File(root, "directory-name/SKILL.md").readText().contains("description: updated"))

        assertTrue(saveSkillFileInRoot(root, "Display Name", "notes.md", "hello"))
        assertEquals("hello", File(root, "directory-name/notes.md").readText())
        assertTrue(saveSkillFileInRoot(root, "directory-name", "notes.md", "updated"))
        assertEquals("updated", File(root, "directory-name/notes.md").readText())

        assertTrue(deleteSkillFileInRoot(root, "Display Name", "notes.md"))
        assertFalse(File(root, "directory-name/notes.md").exists())
    }

    @Test
    fun `save validates final metadata cleans staging and never overwrites an existing skill on failure`() {
        val root = tmp.newFolder("skills")

        val first = saveSkillInRoot(root, "good-skill", validSkillContent("good-skill"))
        assertNotNull(first)
        assertEquals(listOf("good-skill"), scanSkillsDirectory(root).map { it.name })
        val stalePrefixes = root.listFiles().orEmpty().map { it.name }.filter { it.startsWith(".rk_skill_tmp_") }
        assertTrue("no staging residue after success: $stalePrefixes", stalePrefixes.isEmpty())

        val missingDescription = "---\nname: bad-skill\n---\nbody"
        assertNull(saveSkillInRoot(root, "bad-skill", missingDescription))
        assertFalse(File(root, "bad-skill").exists())
        assertNull(
            saveSkillBytesAtomicallyInRoot(
                root,
                "zip-bad",
                mapOf("SKILL.md" to missingDescription.toByteArray(), "extra.txt" to "x".toByteArray()),
            )
        )
        assertFalse(File(root, "zip-bad").exists())
        val leftovers = root.listFiles().orEmpty().map { it.name }.filter { it.startsWith(".rk_skill_tmp_") }
        assertTrue("staging must be cleaned on validation failure: $leftovers", leftovers.isEmpty())

        val original = File(root, "good-skill/SKILL.md").readText()
        assertNull(
            saveSkillBytesAtomicallyInRoot(
                root,
                "good-skill",
                mapOf("SKILL.md" to missingDescription.toByteArray()),
            )
        )
        assertEquals(original, File(root, "good-skill/SKILL.md").readText())
        assertEquals(listOf("good-skill"), scanSkillsDirectory(root).map { it.name })

        for (badContent in listOf(
            validSkillContent("bad/name"),
            validSkillContent("x".repeat(SkillPaths.MAX_SKILL_NAME_BYTES + 1)),
            "---\nname: \" bad\"\ndescription: d\n---\nbody",
            "---\nname: blank-desc\ndescription: \"   \"\n---\nbody",
        )) {
            assertNull(
                saveSkillBytesAtomicallyInRoot(
                    root,
                    "bad-dir",
                    mapOf("SKILL.md" to badContent.toByteArray()),
                )
            )
            assertFalse(File(root, "bad-dir").exists())
        }
    }

    @Test
    fun `editing SKILL_md rejects missing description and rename while keeping old content intact`() {
        val root = tmp.newFolder("skills")
        assertNotNull(saveSkillInRoot(root, "edit-skill", validSkillContent("edit-skill")))
        val skillMd = File(root, "edit-skill/SKILL.md")
        val original = skillMd.readText()

        assertFalse(
            saveSkillFileInRoot(
                root,
                "edit-skill",
                "SKILL.md",
                "---\nname: edit-skill\n---\nbody",
            )
        )
        assertEquals(original, skillMd.readText())

        assertFalse(
            saveSkillFileInRoot(
                root,
                "edit-skill",
                "SKILL.md",
                validSkillContent("renamed-skill"),
            )
        )
        assertEquals(original, skillMd.readText())

        assertTrue(
            saveSkillFileInRoot(
                root,
                "edit-skill",
                "SKILL.md",
                validSkillContent("edit-skill", description = "updated"),
            )
        )
        assertTrue(skillMd.readText().contains("description: updated"))
        assertEquals(listOf("edit-skill"), scanSkillsDirectory(root).map { it.name })
    }

    @Test
    fun `manager write and delete paths reject alias paths and root SKILL_md deletion`() {
        val root = tmp.newFolder("skills")
        assertNotNull(saveSkillInRoot(root, "alias-skill", validSkillContent("alias-skill")))

        assertFalse(saveSkillFileInRoot(root, "alias-skill", "./SKILL.md", validSkillContent("alias-skill")))
        assertFalse(
            saveSkillFileInRoot(
                root,
                "alias-skill",
                "a/../SKILL.md",
                validSkillContent("alias-skill"),
            )
        )
        assertFalse(
            saveSkillFileInRoot(
                root,
                "alias-skill",
                "dir//file",
                "content",
            )
        )
        assertFalse(File(root, "alias-skill/dir/file").exists())
        assertFalse(deleteSkillFileInRoot(root, "alias-skill", "SKILL.md"))
        assertTrue(File(root, "alias-skill/SKILL.md").exists())
    }

    @Test
    fun `pinned writes and deletes do not follow planted symlinks outside skills root`() {
        val root = tmp.newFolder("skills")
        val outside = tmp.newFolder("outside")
        val victim = File(outside, "victim.md").apply { writeText("original") }
        assertNotNull(saveSkillInRoot(root, "skill", validSkillContent("skill")))

        Files.createSymbolicLink(File(root, "skill/notes.md").toPath(), victim.toPath())
        assertFalse(saveSkillFileInRoot(root, "skill", "notes.md", "pwned"))
        assertEquals("original", victim.readText())

        val outsideDir = File(outside, "dir").apply { mkdirs() }
        Files.createSymbolicLink(File(root, "skill/evil").toPath(), outsideDir.toPath())
        assertFalse(saveSkillFileInRoot(root, "skill", "evil/new.md", "pwned"))
        assertFalse(File(outsideDir, "new.md").exists())

        assertFalse(deleteSkillFileInRoot(root, "skill", "notes.md"))
        assertEquals("original", victim.readText())

        val outsideSkillDir = File(outside, "evil-skill").apply { mkdirs() }
        File(outsideSkillDir, "SKILL.md").writeText(validSkillContent("evil"))
        Files.createSymbolicLink(File(root, "evil-skill").toPath(), outsideSkillDir.toPath())
        assertNull(
            saveSkillBytesAtomicallyInRoot(
                root,
                "evil-skill",
                mapOf("SKILL.md" to validSkillContent("evil", "changed").toByteArray()),
            )
        )
        assertEquals(validSkillContent("evil"), File(outsideSkillDir, "SKILL.md").readText())
        assertFalse(deleteSkillDirectoryInRoot(root, "evil-skill"))
        assertTrue(outsideSkillDir.exists())
    }

    @Test
    fun `atomic replace removes symlinks in old skill tree without deleting their targets`() {
        val root = tmp.newFolder("skills")
        val outside = tmp.newFolder("outside-replace")
        val precious = File(outside, "precious.txt").apply { writeText("keep") }
        assertNotNull(saveSkillInRoot(root, "replace-me", validSkillContent("replace-me")))
        Files.createSymbolicLink(File(root, "replace-me/escape").toPath(), precious.toPath())

        val replaced = saveSkillBytesAtomicallyInRoot(
            root,
            "replace-me",
            mapOf("SKILL.md" to validSkillContent("replace-me", "v2").toByteArray()),
        )
        assertNotNull(replaced)
        assertEquals("keep", precious.readText())
        assertFalse(File(root, "replace-me/escape").exists())
        assertTrue(File(root, "replace-me/SKILL.md").readText().contains("description: v2"))
        assertEquals(listOf("replace-me"), scanSkillsDirectory(root).map { it.name })
        val leftovers = root.listFiles().orEmpty().map { it.name }.filter { it.startsWith(".rk_") }
        assertTrue("temporary staging/backup entries must be cleaned: $leftovers", leftovers.isEmpty())
    }
}
