package me.rerere.rikkahub.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P3-B7: the Cron failure notification title must be a localized string resource in all seven
 * shipped locales, not hardcoded English in CronJobWorker.
 */
class CronFailureNotificationCopyTest {

    private fun repoFile(path: String): File {
        val candidates = listOf(File(path), File("app/$path"))
        return candidates.firstOrNull { it.isFile }
            ?: error("could not find $path, tried $candidates")
    }

    private fun titleIn(xml: File): String {
        val match = Regex(
            """<string name="scheduled_job_failure_notification_title">(.*?)</string>""",
            RegexOption.DOT_MATCHES_ALL,
        ).find(xml.readText())
        assertNotNull("missing failure notification title in ${xml.path}", match)
        return match!!.groupValues[1].trim()
    }

    @Test
    fun `all seven locales define a non-empty localized cron failure title`() {
        val locales = listOf(
            "values",
            "values-zh",
            "values-zh-rTW",
            "values-ja",
            "values-ko-rKR",
            "values-ru",
            "values-ar",
        )
        val english = titleIn(repoFile("src/main/res/values/strings.xml"))
        assertTrue("English title must stay meaningful", english.isNotBlank())
        for (locale in locales) {
            val title = titleIn(repoFile("src/main/res/$locale/strings.xml"))
            assertTrue("$locale failure title must not be blank", title.isNotBlank())
            if (locale != "values") {
                assertFalse(
                    "$locale failure title must be localized, not English",
                    title == english,
                )
            }
        }
    }

    @Test
    fun `CronJobWorker uses the string resource instead of hardcoded English`() {
        val source = repoFile("src/main/java/me/rerere/rikkahub/service/CronJobWorker.kt").readText()
        assertTrue(
            "CronJobWorker must read scheduled_job_failure_notification_title",
            source.contains("R.string.scheduled_job_failure_notification_title"),
        )
        assertFalse(
            "CronJobWorker must not hardcode the failure notification title",
            source.contains("\"Scheduled job failed\""),
        )
    }
}
