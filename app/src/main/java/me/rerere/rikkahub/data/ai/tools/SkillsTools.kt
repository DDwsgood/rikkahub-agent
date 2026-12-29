package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.files.SkillContent
import me.rerere.rikkahub.data.files.SkillFrontmatterParser
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.data.files.SkillMetadata
import me.rerere.rikkahub.data.files.SkillPaths
import me.rerere.rikkahub.data.files.isRealDirectoryNoFollow
import me.rerere.rikkahub.data.files.isRegularFileNoFollow
import me.rerere.rikkahub.data.files.readSkillFileBoundedNoFollow
import java.io.IOException

fun createSkillTools(
    enabledSkills: Set<String>,
    allSkills: List<SkillMetadata>,
    /**
     * Optional disk helper: supplies the mtime-aware read cache the per-turn auto-load
     * path uses, and backs the read-only `skill_get_content` tool. Everything needed for
     * correctness already lives on [SkillMetadata], so when this is absent the files are
     * read straight from the skill's own directory. Same result, just uncached.
     */
    skillManager: SkillManager? = null,
    /**
     * Optional seam for tests/callers without a full [SkillManager]: when supplied, the
     * read-only `skill_get_content` tool is offered using this reader even if [skillManager]
     * is null. Production wiring leaves this null and uses [SkillManager.getContent].
     */
    contentReader: ((String) -> SkillContent?)? = null,
): List<Tool> {
    // Old installed/custom Gallery scripts require the retired WebView runtime.
    // Keep their files inspectable, but never advertise or auto-load their instructions.
    val available = allSkills.filter {
        it.name in enabledSkills && !it.compatibility?.trim().equals("js", ignoreCase = true)
    }.sortedBy { it.name }
    // Phase 16 audit fix — read-only accessor so the LLM can show a skill's content
    // without re-installing it. Sits under the same skills surface as use_skill.
    // Keep it available even when no skills are enabled: it still works on disabled
    // skills and surfaces the enabled state for inspection.
    val reader: ((String) -> SkillContent?)? =
        contentReader ?: skillManager?.let { manager -> { name: String -> manager.getContent(name) } }
    val skillContentTool = reader?.let { read ->
        skillGetContentTool(
            enabledSkills = enabledSkills,
            allSkills = allSkills,
            contentReader = read,
        )
    }
    if (available.isEmpty()) return listOfNotNull(skillContentTool)

    return listOfNotNull(
        skillContentTool,
        Tool(
            name = "use_skill",
            description = """
                Load and apply a skill to get specialized instructions or capabilities.
                Call this tool when the user's request matches one of the available skills.
            """.trimIndent(),
            systemPrompt = { _, _ ->
                buildString {
                    // Auto-load skills with `auto_load: true` in their SKILL.md frontmatter:
                    // their body (auto_load_path file if set, else SKILL.md) is inlined into
                    // the system prompt every turn, no `use_skill` call needed. Use for the
                    // "core persona" skills (agent-core/SOUL.md). Models that previously
                    // never bothered to discover the SOUL via use_skill now see it on turn 1.
                    val autoLoaded = available.filter { it.autoLoad }
                    autoLoaded.forEach { skill ->
                        val path = skill.autoLoadPath
                        // Both branches go through SkillManager's mtime-aware cache so
                        // the per-turn auto-load reads are O(stat) on cache hit rather
                        // than O(file I/O) — N auto-load skills × every turn used to
                        // re-read SOUL/HEARTBEAT/etc from disk every time.
                        val body = runCatching {
                            if (!isRealDirectoryNoFollow(skill.skillDir)) return@runCatching null
                            val file = if (path.isNullOrBlank()) {
                                skill.skillFile
                            } else {
                                SkillPaths.resolveSkillFile(skill.skillDir, path)
                            } ?: return@runCatching null
                            if (!isRegularFileNoFollow(file)) return@runCatching null
                            if (path.isNullOrBlank()) {
                                skillManager?.readSkillBody(skill.skillDir.name)
                                    ?: SkillFrontmatterParser.extractBody(readSkillFileBoundedNoFollow(file))
                            } else {
                                skillManager?.readSkillFileCached(skill.skillDir.name, path)
                                    ?: readSkillFileBoundedNoFollow(file)
                            }
                        }.getOrNull()
                        if (!body.isNullOrBlank()) {
                            appendLine(body.trim())
                            appendLine()
                        }
                    }

                    // Lazy skills — listed for discovery; loaded on demand via `use_skill`.
                    val lazy = available.filterNot { it.autoLoad }
                    if (lazy.isNotEmpty()) {
                        appendLine("**Skills**")
                        appendLine("You have access to the following skills. Use the `use_skill` tool to load a skill's instructions when the user's request matches.")
                        appendLine("<available_skills>")
                        lazy.forEach { skill ->
                            appendLine("  <skill>")
                            appendLine("    <name>${escapeXml(skill.name)}</name>")
                            appendLine("    <description>${escapeXml(skill.description)}</description>")
                            appendLine("  </skill>")
                        }
                        append("</available_skills>")
                        appendLine()
                    }
                }
            },
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        put("name", buildJsonObject {
                            put("type", "string")
                            put("description", "The name of the skill to use")
                        })
                        put("path", buildJsonObject {
                            put("type", "string")
                            put(
                                "description",
                                "Optional relative path to a file inside the skill directory. Omit to read the default SKILL.md instructions. Only use paths extracted from Markdown links in the SKILL.md content. Do NOT guess or infer paths."
                            )
                        })
                    },
                    required = listOf("name")
                )
            },
            execute = {
                // Return structured error envelopes instead of throwing. AICore /
                // small models hit `use_skill` with `{}` (no name) regularly; before
                // this fix the LLM saw a 20-frame Java stack trace and gave up. The
                // recovery hint + available_skills list lets the model self-correct
                // on its next call.
                fun err(code: String, detail: String): List<UIMessagePart> = listOf(
                    UIMessagePart.Text(
                        buildJsonObject {
                            put("error", code)
                            put("detail", detail)
                            put("recovery", "Re-call use_skill with one of the listed skill names in `name`.")
                            put(
                                "available_skills",
                                kotlinx.serialization.json.buildJsonArray {
                                    available.map { it.name }.forEach {
                                        add(kotlinx.serialization.json.JsonPrimitive(it))
                                    }
                                },
                            )
                        }.toString()
                    )
                )
                // Refuse oversized skill files before reading them whole. SkillManager
                // enforces the same cap on its cached reads (readCached); this is the
                // model-facing envelope so the LLM gets a clean error instead of a
                // failed/empty read.
                fun tooLargeErr(file: java.io.File, sizeBytes: Long = file.length()): List<UIMessagePart> = listOf(
                    UIMessagePart.Text(
                        buildJsonObject {
                            put("error", "skill_file_too_large")
                            put("max_bytes", SkillManager.MAX_SKILL_FILE_BYTES)
                            put("size_bytes", sizeBytes)
                        }.toString()
                    )
                )
                val name = it.jsonObject["name"]?.jsonPrimitive?.content
                    ?: return@Tool err(
                        "missing_required_arg",
                        "use_skill requires a 'name' argument identifying which skill to load.",
                    )
                if (name !in enabledSkills) {
                    return@Tool err(
                        "skill_not_enabled",
                        "Skill '$name' is not in the enabled-skills set for this assistant.",
                    )
                }
                // Resolve through the skill's own directory rather than looking it up by
                // name. A skill whose frontmatter `name:` differs from its folder name
                // (e.g. folder "directory-name", name "Display Name") is unreachable by a
                // name-keyed lookup, which is the upstream bug this adopts the fix for.
                val skill = available.firstOrNull { skill -> skill.name == name }
                    ?: return@Tool err(
                        "skill_not_found",
                        "Skill '$name' is enabled but has no metadata entry on disk.",
                    )
                if (!isRealDirectoryNoFollow(skill.skillDir)) {
                    return@Tool err(
                        "skill_body_not_found",
                        "Skill '$name' is enabled but its directory could not be read safely on disk.",
                    )
                }
                val path = it.jsonObject["path"]?.jsonPrimitive?.content
                if (path.isNullOrBlank()) {
                    val skillMd = skill.skillFile
                    val content = try {
                        SkillFrontmatterParser.extractBody(readSkillFileBoundedNoFollow(skillMd))
                    } catch (e: SkillManager.SkillFileTooLargeException) {
                        return@Tool tooLargeErr(skillMd, e.lengthBytes)
                    } catch (_: IOException) {
                        return@Tool err(
                            "skill_body_not_found",
                            "Skill '$name' is enabled but its SKILL.md body could not be read on disk.",
                        )
                    }
                    return@Tool listOf(UIMessagePart.Text(content))
                }
                val target = SkillPaths.resolveSkillFile(skill.skillDir, path)
                    ?: return@Tool err(
                        "path_outside_skill",
                        "Path '$path' resolves outside the '$name' skill directory.",
                    )
                val content = try {
                    readSkillFileBoundedNoFollow(target)
                } catch (e: SkillManager.SkillFileTooLargeException) {
                    return@Tool tooLargeErr(target, e.lengthBytes)
                } catch (_: IOException) {
                    return@Tool err(
                        "skill_file_not_found",
                        "File '$path' does not exist in skill '$name'. Use only paths from Markdown links inside SKILL.md.",
                    )
                }
                listOf(UIMessagePart.Text(content))
            }
        )
    )
}

private fun escapeXml(value: String): String = buildString(value.length) {
    for (ch in value) {
        when (ch) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&apos;")
            else -> append(ch)
        }
    }
}
