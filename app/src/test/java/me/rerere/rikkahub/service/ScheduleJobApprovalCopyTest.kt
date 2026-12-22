package me.rerere.rikkahub.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards the schedule_job approval warning from drifting back to the retired "no per-tool
 * approval / full tool access" copy, which contradicted Task Session permission modes,
 * NO_ALWAYS_ALLOW approvals, and the fail-closed approval timeout in CronJobWorker.
 */
class ScheduleJobApprovalCopyTest {
    private fun repoFile(path: String): File {
        val candidates = listOf(File(path), File("app/$path"))
        return candidates.firstOrNull { it.isFile }
            ?: error("could not find $path, tried $candidates")
    }

    private fun warningIn(xml: File): String {
        val match = Regex(
            """<string name="chat_message_tool_schedule_job_warning">(.*?)</string>""",
            RegexOption.DOT_MATCHES_ALL,
        ).find(xml.readText())
        assertNotNull("missing schedule_job warning in ${xml.path}", match)
        return match!!.groupValues[1]
    }

    @Test
    fun `all localized schedule_job warnings describe permission-gated behavior`() {
        val locales = listOf("values", "values-zh", "values-zh-rTW", "values-ja", "values-ko-rKR", "values-ru", "values-ar")
        val retiredPhrases = listOf(
            "without per-tool approval",
            "full tool access",
            "无需逐个工具授权",
            "完整工具访问权限",
            "無需逐個工具授權",
            "完整工具存取權限",
            "ツールごとの承認なしで",
            "完全なツールアクセス権",
            "도구별 승인 없이",
            "전체 도구 액세스 권한",
            "без одобрения каждого инструмента",
            "полным доступом к инструментам",
            "دون موافقة لكل أداة",
            "بوصول كامل للأدوات",
        )
        for (locale in locales) {
            val warning = warningIn(repoFile("src/main/res/$locale/strings.xml"))
            assertTrue("$locale warning must mention HARDLINE floor", warning.contains("HARDLINE"))
            assertTrue(
                "$locale warning must explain that approvals can pause/deny runs",
                warning.length > 80,
            )
            for (phrase in retiredPhrases) {
                assertFalse(
                    "$locale warning still contains retired misleading phrase '$phrase'",
                    warning.contains(phrase, ignoreCase = true),
                )
            }
        }
    }

    @Test
    fun `in-app and Telegram approval code no longer claim future tools run without approval`() {
        val sources = listOf(
            repoFile("src/main/java/me/rerere/rikkahub/ui/components/message/ChatMessageTools.kt"),
            repoFile("src/main/java/me/rerere/rikkahub/service/TelegramBotService.kt"),
        )
        val retired = listOf(
            "without per-tool approval",
            "without further approval",
            "run with full tool access",
            "every tool the cron prompt",
        )
        for (source in sources) {
            val text = source.readText()
            for (phrase in retired) {
                assertFalse(
                    "${source.name} still contains retired schedule_job copy '$phrase'",
                    text.contains(phrase, ignoreCase = true),
                )
            }
            assertTrue(
                "${source.name} should mention permission mode for schedule_job approvals",
                text.contains("permission mode"),
            )
        }
    }
}
