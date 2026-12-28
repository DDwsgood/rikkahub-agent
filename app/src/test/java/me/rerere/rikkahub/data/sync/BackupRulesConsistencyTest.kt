package me.rerere.rikkahub.data.sync

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/**
 * Guards the Android Auto Backup XML files from drifting apart. Both formats must include the
 * same small user data and explicitly exclude the same sensitive/large paths. API 31+ has two
 * independent sections (`cloud-backup` and `device-transfer`); each is validated on its own so a
 * missing or misplaced rule cannot hide behind the other section.
 */
class BackupRulesConsistencyTest {

    private fun readXml(name: String): File {
        val candidates = listOf(
            File("src/main/res/xml/$name"),
            File("app/src/main/res/xml/$name"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("could not find $name, tried $candidates")
    }

    private data class Rule(val domain: String, val path: String, val exclude: Boolean)

    private fun Element.elementChildren(): List<Element> = buildList {
        val children = childNodes
        for (i in 0 until children.length) {
            (children.item(i) as? Element)?.let(::add)
        }
    }

    /**
     * Returns section name -> rules:
     *  - legacy `backup_rules.xml` (root `<full-backup-content>`) -> `"legacy"`
     *  - modern `data_extraction_rules.xml` -> `"cloud-backup"` and `"device-transfer"`
     */
    private fun sections(file: File): Map<String, List<Rule>> {
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val root = document.documentElement
        val result = linkedMapOf<String, List<Rule>>()
        when (root.tagName) {
            "full-backup-content" -> {
                result["legacy"] = rulesIn(root)
            }
            "data-extraction-rules" -> {
                root.elementChildren()
                    .filter { it.tagName == "cloud-backup" || it.tagName == "device-transfer" }
                    .forEach { section -> result[section.tagName] = rulesIn(section) }
            }
            else -> error("unexpected backup rules root: ${root.tagName}")
        }
        return result
    }

    private fun rulesIn(section: Element): List<Rule> =
        section.elementChildren().mapNotNull { node ->
            when (node.tagName) {
                "include", "exclude" -> Rule(
                    domain = node.getAttribute("domain"),
                    path = node.getAttribute("path"),
                    exclude = node.tagName == "exclude",
                )
                else -> null
            }
        }

    private fun List<Rule>.hasInclude(path: String): Boolean =
        any { !it.exclude && it.domain == "file" && it.path == path }

    private fun List<Rule>.hasSharedPrefInclude(path: String): Boolean =
        any { !it.exclude && it.domain == "sharedpref" && it.path == path }

    private fun List<Rule>.hasFileExclude(path: String): Boolean =
        any { it.exclude && it.domain == "file" && it.path == path }

    private fun List<Rule>.hasSharedPrefExclude(path: String): Boolean =
        any { it.exclude && it.domain == "sharedpref" && it.path == path }

    private fun List<Rule>.excludesDomain(domain: String): Boolean =
        any { it.exclude && it.domain == domain }

    @Test
    fun `each backup rules section has the complete includes and excludes`() {
        val legacySections = sections(readXml("backup_rules.xml"))
        val modernSections = sections(readXml("data_extraction_rules.xml"))

        val legacy = legacySections["legacy"]
            ?: error("legacy backup_rules.xml is missing its root rules")
        val cloud = modernSections["cloud-backup"]
            ?: error("data_extraction_rules.xml is missing <cloud-backup>")
        val transfer = modernSections["device-transfer"]
            ?: error("data_extraction_rules.xml is missing <device-transfer>")

        val allSections = listOf(
            "legacy" to legacy,
            "cloud-backup" to cloud,
            "device-transfer" to transfer,
        )

        val requiredIncludes = listOf(
            "upload/",
            "datastore/core_memory.preferences_pb",
            "datastore/workflow_timecron_slot_checkpoints.preferences_pb",
        )
        val requiredSharedPrefIncludes = listOf(
            "web_file_ownership.xml",
        )
        val requiredSharedPrefExcludes = setOf(
            "web_auth_credentials.xml",
            "skill_secrets.xml",
            "headless_conversations.xml",
            "crash_handler.xml",
            "rikkahub.preferences.xml",
            "cron_daily_keepalive_state.xml",
            "fts_index_recovery.xml",
            "local_llm_native_crash_sweep.xml",
        )
        val requiredFileExcludes = listOf(
            "datastore/settings.preferences_pb",
            "datastore/telegram_bot.preferences_pb",
            "datastore/external_automation.preferences_pb",
            "datastore/storage_volume_grants.preferences_pb",
            "datastore/termux_prefs.preferences_pb",
            "datastore/schedule_delivery_prefs.preferences_pb",
            "datastore/tool_approval.preferences_pb",
            "datastore/workspace_shared_dir_prefs.preferences_pb",
            "datastore/browser_prefs.preferences_pb",
            "datastore/schedule_run_diagnostics.preferences_pb",
            "datastore/local_runtime_prefs.preferences_pb",
            "datastore/notification_listener.preferences_pb",
            "known_hosts",
            "browser-profile/",
            "local-models/",
            "simple_dict/",
            "workspace/",
            "workspaces/",
            "task_artifacts/",
            "skills/",
            "fonts/",
            "images/",
            "chat_drafts/",
            "termux/",
        )

        allSections.forEach { (name, rules) ->
            requiredIncludes.forEach { path ->
                assertTrue("$name backup rules must include $path", rules.hasInclude(path))
            }
            requiredSharedPrefIncludes.forEach { path ->
                assertTrue("$name backup rules must include sharedpref/$path", rules.hasSharedPrefInclude(path))
            }
            requiredFileExcludes.forEach { path ->
                assertTrue("$name backup rules must exclude $path", rules.hasFileExclude(path))
            }
            requiredSharedPrefExcludes.forEach { path ->
                assertTrue("$name backup rules must exclude sharedpref/$path", rules.hasSharedPrefExclude(path))
            }
            assertTrue("$name must exclude database domain", rules.excludesDomain("database"))
            assertTrue("$name must exclude sharedpref domain", rules.excludesDomain("sharedpref"))
            assertEquals(
                "$name must not include unexpected file paths",
                requiredIncludes.toSet(),
                rules.filter { !it.exclude && it.domain == "file" }.map { it.path }.toSet(),
            )
            assertEquals(
                "$name must not include unexpected sharedpref paths",
                requiredSharedPrefIncludes.toSet(),
                rules.filter { !it.exclude && it.domain == "sharedpref" }.map { it.path }.toSet(),
            )
            assertEquals(
                "$name must exclude exactly the sensitive sharedpref set",
                requiredSharedPrefExcludes,
                rules.filter { it.exclude && it.domain == "sharedpref" }.map { it.path }.toSet(),
            )
            assertEquals(
                "$name contains duplicate rules",
                rules.size,
                rules.toSet().size,
            )
        }

        // API 31+ cloud-backup and device-transfer sections must stay byte-for-byte equivalent in
        // intent (rule order/set), and match legacy includes and file excludes.
        assertEquals("cloud-backup and device-transfer rules diverged", cloud.toSet(), transfer.toSet())
        assertEquals(
            "legacy and API 31+ includes diverged",
            legacy.filter { !it.exclude }.toSet(),
            cloud.filter { !it.exclude }.toSet(),
        )
        assertEquals(
            "legacy and API 31+ file excludes diverged",
            legacy.filter { it.exclude && it.domain == "file" }.toSet(),
            cloud.filter { it.exclude && it.domain == "file" }.toSet(),
        )
        assertEquals(
            "legacy and API 31+ device-transfer file excludes diverged",
            legacy.filter { it.exclude && it.domain == "file" }.toSet(),
            transfer.filter { it.exclude && it.domain == "file" }.toSet(),
        )
        assertEquals(
            "legacy and API 31+ sharedpref rules diverged",
            legacy.filter { it.domain == "sharedpref" }.toSet(),
            cloud.filter { it.domain == "sharedpref" }.toSet(),
        )
        assertEquals(
            "legacy and API 31+ device-transfer sharedpref rules diverged",
            legacy.filter { it.domain == "sharedpref" }.toSet(),
            transfer.filter { it.domain == "sharedpref" }.toSet(),
        )
    }
}
