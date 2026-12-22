package me.rerere.rikkahub.ui.pages.extensions.skills

import me.rerere.rikkahub.data.files.SkillPaths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SkillsAddDialogStateTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `new skill name validation mirrors SkillPaths and rejects unsafe or long names`() {
        val root = tmp.newFolder("skills")
        val names = listOf(
            "good-skill",
            "UPPER",
            "with space",
            ".hidden",
            "技能",
            ".",
            "..",
            "../escape",
            "a/b",
            "a\\b",
            "bad\u0000name",
            "",
        )
        for (name in names) {
            val expected = SkillPaths.resolveSkillDir(root, name) != null
            assertEquals("validation mismatch for '$name'", expected, isValidNewSkillName(name))
        }
        assertTrue(isValidNewSkillName("x".repeat(MAX_NEW_SKILL_NAME_BYTES)))
        assertFalse(isValidNewSkillName("x".repeat(MAX_NEW_SKILL_NAME_BYTES + 1)))
        assertFalse(isValidNewSkillName("bad\nname"))
    }

    @Test
    fun `failed save keeps pasted content open and exposes an error`() {
        val content = """
            ---
            name: my-skill
            description: test
            ---
            body
        """.trimIndent()
        val initial = AddSkillDialogState(content = content)
        assertEquals("my-skill", initial.skillName)
        assertTrue(initial.canSave)

        val saving = initial.onSaveStarted()
        assertTrue(saving.saving)
        assertFalse(saving.canSave)

        val failed = saving.onSaveFinished(false)
        assertFalse(failed.saving)
        assertTrue(failed.saveFailed)
        assertEquals("Input must not be dropped on save failure", content, failed.content)
        assertEquals("my-skill", failed.skillName)
        assertTrue(failed.canSave)

        val edited = failed.onContentChange(content + "\nextra")
        assertFalse(edited.saveFailed)
        assertEquals(content + "\nextra", edited.content)

        val succeeded = saving.onSaveFinished(true)
        assertFalse(succeeded.saving)
        assertFalse(succeeded.saveFailed)
        assertEquals(content, succeeded.content)
    }

    @Test
    fun `missing description disables save and is exposed as a format error`() {
        val missing = AddSkillDialogState(
            content = "---\nname: my-skill\n---\nbody",
        )
        assertFalse(missing.nameMissing)
        assertFalse(missing.nameInvalid)
        assertTrue(missing.descriptionMissing)
        assertFalse(missing.canSave)

        val blank = AddSkillDialogState(
            content = "---\nname: my-skill\ndescription: \"   \"\n---\nbody",
        )
        assertTrue(blank.descriptionMissing)
        assertFalse(blank.canSave)

        val valid = AddSkillDialogState(
            content = "---\nname: my-skill\ndescription: test\n---\nbody",
        )
        assertFalse(valid.descriptionMissing)
        assertTrue(valid.canSave)
    }

    @Test
    fun `missing and invalid names disable save before confirmation`() {
        fun stateFor(name: String) = AddSkillDialogState(
            content = "---\nname: $name\ndescription: test\n---\nbody",
        )

        val missing = AddSkillDialogState(content = "no frontmatter here")
        assertTrue(missing.nameMissing)
        assertFalse(missing.nameInvalid)
        assertFalse(missing.canSave)

        assertEquals("Empty content cannot be saved", false, AddSkillDialogState().canSave)

        for (badName in listOf("..", "a/b", "x".repeat(MAX_NEW_SKILL_NAME_BYTES + 1))) {
            val state = stateFor(badName)
            assertEquals("Expected invalid name for '$badName'", true, state.nameInvalid)
            assertFalse("Missing-name flag should not be set for '$badName'", state.nameMissing)
            assertFalse("Save must be disabled for '$badName'", state.canSave)
        }
    }
}
