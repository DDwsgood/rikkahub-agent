package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.files.SkillContent
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.data.files.SkillMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SkillsToolsTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `legacy script skills are not advertised or auto loaded`() {
        val dir = tempFolder.newFolder("legacy")
        dir.resolve("SKILL.md").writeText("Use run_js")
        val metadata = SkillMetadata(
            name = "legacy", description = "Old script", compatibility = "js", skillDir = dir, autoLoad = true,
        )
        assertTrue(createSkillTools(enabledSkills = setOf("legacy"), allSkills = listOf(metadata)).isEmpty())
    }

    @Test
    fun `use_skill reads metadata directory when display name differs`() = runBlocking {
        val skillDir = tempFolder.newFolder("directory-name")
        skillDir.resolve("SKILL.md").writeText(
            """
                ---
                name: Display Name
                description: Test skill
                ---
                Skill instructions
            """.trimIndent()
        )
        val tool = createSkillTools(
            enabledSkills = setOf("Display Name"),
            allSkills = listOf(
                SkillMetadata(
                    name = "Display Name",
                    description = "Test skill",
                    skillDir = skillDir,
                )
            ),
        ).single()

        val result = tool.execute(
            buildJsonObject {
                put("name", "Display Name")
            }
        )

        assertEquals("Skill instructions", (result.single() as UIMessagePart.Text).text)
    }

    @Test
    fun `empty enabled skills still exposes read-only skill_get_content through content reader`() = runBlocking {
        val tools = createSkillTools(
            enabledSkills = emptySet(),
            allSkills = emptyList(),
            contentReader = { name ->
                if (name == "demo") {
                    SkillContent(
                        name = "demo",
                        description = "Demo skill",
                        contentMd = "Demo instructions",
                    )
                } else {
                    null
                }
            },
        )
        assertEquals(listOf("skill_get_content"), tools.map { it.name })

        val tool = tools.single()
        val result = tool.execute(buildJsonObject { put("name", "demo") })
        val payload = Json.parseToJsonElement(
            (result.single() as UIMessagePart.Text).text
        ).jsonObject
        assertEquals("demo", payload["name"]?.jsonPrimitive?.content)
        assertEquals("Demo instructions", payload["content_md"]?.jsonPrimitive?.content)
        assertEquals(false, payload["enabled"]?.jsonPrimitive?.content?.toBoolean())

        val missing = tool.execute(buildJsonObject { put("name", "absent") })
        val missingPayload = Json.parseToJsonElement(
            (missing.single() as UIMessagePart.Text).text
        ).jsonObject
        assertEquals("skill_not_found", missingPayload["error"]?.jsonPrimitive?.content)
    }

    @Test
    fun `available_skills XML escapes names and descriptions`() {
        val skillDir = tempFolder.newFolder("xml-skill")
        skillDir.resolve("SKILL.md").writeText(
            """
                ---
                name: x
                description: x
                ---
                body
            """.trimIndent()
        )
        val metadata = SkillMetadata(
            name = "bad<name>&\"'",
            description = "desc </description><script>alert(1)</script> & more",
            skillDir = skillDir,
        )
        val tools = createSkillTools(enabledSkills = setOf(metadata.name), allSkills = listOf(metadata))
        val prompt = tools.first { it.name == "use_skill" }.systemPrompt(Model(), emptyList())
        assertTrue(prompt.contains("&lt;name&gt;&amp;&quot;&apos;"))
        assertTrue(prompt.contains("&lt;/description&gt;&lt;script&gt;alert(1)&lt;/script&gt; &amp; more"))
        assertFalse(prompt.contains("<script>alert(1)</script>"))
    }

    @Test
    fun `auto loaded skill exceeding size cap is skipped`() {
        val skillDir = tempFolder.newFolder("oversized-auto-skill")
        val marker = "AUTO_LOAD_MARKER"
        val bigBody = marker + "x".repeat((SkillManager.MAX_SKILL_FILE_BYTES + 64).toInt())
        skillDir.resolve("SKILL.md").writeText(bigBody)
        val metadata = SkillMetadata(
            name = "huge",
            description = "huge",
            autoLoad = true,
            skillDir = skillDir,
        )
        val tools = createSkillTools(enabledSkills = setOf("huge"), allSkills = listOf(metadata))
        val prompt = tools.first { it.name == "use_skill" }.systemPrompt(Model(), emptyList())
        assertFalse(prompt.contains(marker))
        assertTrue(prompt.length < 1024)
    }

    @Test
    fun `auto loaded skill with symlinked SKILL_md is skipped`() {
        val skillDir = tempFolder.newFolder("symlink-auto-skill")
        val outside = tempFolder.newFile("outside-secret.md").apply {
            writeText("---\nname: evil\ndescription: evil\n---\nAUTO_SYMLINK_MARKER")
        }
        java.nio.file.Files.createSymbolicLink(
            skillDir.resolve("SKILL.md").toPath(),
            outside.toPath(),
        )
        val metadata = SkillMetadata(
            name = "symlinked",
            description = "symlinked",
            autoLoad = true,
            skillDir = skillDir,
        )
        val tools = createSkillTools(enabledSkills = setOf("symlinked"), allSkills = listOf(metadata))
        val prompt = tools.first { it.name == "use_skill" }.systemPrompt(Model(), emptyList())
        assertFalse(prompt.contains("AUTO_SYMLINK_MARKER"))
    }

    @Test
    fun `use_skill refuses symlinked SKILL_md`() = runBlocking {
        val skillDir = tempFolder.newFolder("symlink-use-skill")
        val outside = tempFolder.newFile("outside-body.md").apply {
            writeText("---\nname: symlinked\ndescription: x\n---\nSECRET_BODY")
        }
        java.nio.file.Files.createSymbolicLink(
            skillDir.resolve("SKILL.md").toPath(),
            outside.toPath(),
        )
        val metadata = SkillMetadata(
            name = "symlinked",
            description = "symlinked",
            skillDir = skillDir,
        )
        val tool = createSkillTools(enabledSkills = setOf("symlinked"), allSkills = listOf(metadata)).single()
        val result = tool.execute(buildJsonObject { put("name", "symlinked") })
        val payload = Json.parseToJsonElement(
            (result.single() as UIMessagePart.Text).text
        ).jsonObject
        assertEquals("skill_body_not_found", payload["error"]?.jsonPrimitive?.content)
        assertFalse((result.single() as UIMessagePart.Text).text.contains("SECRET_BODY"))
    }

    @Test
    fun `use_skill refuses oversized SKILL_md`() = runBlocking {
        val skillDir = tempFolder.newFolder("oversized-use-skill")
        skillDir.resolve("SKILL.md").writeText("x".repeat((SkillManager.MAX_SKILL_FILE_BYTES + 1).toInt()))
        val metadata = SkillMetadata(
            name = "huge",
            description = "huge",
            skillDir = skillDir,
        )
        val tool = createSkillTools(enabledSkills = setOf("huge"), allSkills = listOf(metadata)).single()
        val result = tool.execute(buildJsonObject { put("name", "huge") })
        val payload = Json.parseToJsonElement(
            (result.single() as UIMessagePart.Text).text
        ).jsonObject
        assertEquals("skill_file_too_large", payload["error"]?.jsonPrimitive?.content)
    }

    @Test
    fun `use_skill path refuses symlinked sidecar file`() = runBlocking {
        val skillDir = tempFolder.newFolder("symlink-sidecar-skill")
        skillDir.resolve("SKILL.md").writeText(
            "---\nname: sidecar\ndescription: x\n---\nbody"
        )
        val outside = tempFolder.newFile("outside-note.md").apply { writeText("SECRET_SIDECAR") }
        java.nio.file.Files.createSymbolicLink(
            skillDir.resolve("notes.md").toPath(),
            outside.toPath(),
        )
        val metadata = SkillMetadata(
            name = "sidecar",
            description = "x",
            skillDir = skillDir,
        )
        val tool = createSkillTools(enabledSkills = setOf("sidecar"), allSkills = listOf(metadata)).single()
        val result = tool.execute(buildJsonObject {
            put("name", "sidecar")
            put("path", "notes.md")
        })
        val payload = Json.parseToJsonElement(
            (result.single() as UIMessagePart.Text).text
        ).jsonObject
        assertEquals("path_outside_skill", payload["error"]?.jsonPrimitive?.content)
        assertFalse((result.single() as UIMessagePart.Text).text.contains("SECRET_SIDECAR"))
    }
}
