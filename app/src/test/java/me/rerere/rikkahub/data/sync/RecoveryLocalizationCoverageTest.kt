package me.rerere.rikkahub.data.sync

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ensures common whitelist recovery codes map to localized strings in the shipped locales. */
class RecoveryLocalizationCoverageTest {
    private fun repoFile(path: String): File {
        val candidates = listOf(File(path), File("app/$path"))
        return candidates.firstOrNull { it.isFile }
            ?: error("could not find $path, tried $candidates")
    }

    private fun stringResources(locale: String): Map<String, String> {
        val text = repoFile("src/main/res/$locale/strings.xml").readText()
        return Regex("""<string name="([^"]+)">(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
            .findAll(text)
            .associate { it.groupValues[1] to it.groupValues[2].trim() }
    }

    @Test
    fun `common recovery codes are localized in all three locales`() {
        val source = repoFile(
            "src/main/java/me/rerere/rikkahub/data/sync/RecoveryErrors.kt"
        ).readText()
        val codes = listOf(
            "invalid_settings_json",
            "invalid_backup_data",
            "invalid_input",
            "io_error",
            "permission_denied",
            "unexpected_error",
            "backup_too_large",
            "database_unavailable",
            "backup_contains_journal",
            "import_open_failed",
            "import_file_too_large",
            "import_insufficient_space",
        )
        val locales = listOf("values", "values-zh", "values-zh-rTW")
        val resources = locales.associateWith(::stringResources)
        for (code in codes) {
            val match = Regex(
                """"${Regex.escape(code)}"\s*->\s*context\.getString\(\s*R\.string\.([A-Za-z0-9_]+)\s*\)"""
            ).find(source)
            assertNotNull("RecoveryErrors must map code $code to a string resource", match)
            val resName = match!!.groupValues[1]
            for (locale in locales) {
                val value = resources.getValue(locale)[resName]
                assertNotNull("missing $resName ($code) in $locale", value)
                assertTrue("$resName ($code) must not be blank in $locale", !value.isNullOrBlank())
            }
            assertFalse(
                "localized $code must differ from zh English fallback",
                resources.getValue("values-zh")[resName] == resources.getValue("values")[resName],
            )
        }
    }

    @Test
    fun `UI uses localized recovery reasons instead of raw codes`() {
        val safeMode = repoFile(
            "src/main/java/me/rerere/rikkahub/ui/activity/SafeModeActivity.kt"
        ).readText()
        assertTrue(
            "SafeModeActivity must delegate to RecoveryErrors.localizedReason",
            safeMode.contains("RecoveryErrors.localizedReason(context, t)"),
        )
        val settingsFailure = repoFile(
            "src/main/java/me/rerere/rikkahub/ui/pages/setting/SettingsLoadFailureScreen.kt"
        ).readText()
        assertFalse(
            "SettingsLoadFailureScreen must not display raw publicReason codes",
            settingsFailure.contains("RecoveryErrors.publicReason(t)"),
        )
        assertTrue(
            "SettingsLoadFailureScreen must use localizedReason",
            settingsFailure.contains("RecoveryErrors.localizedReason(context, t)"),
        )
    }
}
