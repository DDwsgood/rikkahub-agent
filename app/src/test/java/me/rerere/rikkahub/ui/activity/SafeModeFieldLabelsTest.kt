package me.rerere.rikkahub.ui.activity

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ensures every persisted string settings key has a localized Safe Mode field label. */
class SafeModeFieldLabelsTest {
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
    fun `storedFieldLabel maps every stringPreferencesKey and resources exist in three locales`() {
        val prefsSource = repoFile(
            "src/main/java/me/rerere/rikkahub/data/datastore/PreferencesStore.kt"
        ).readText()
        val constToKey = Regex(
            """val\s+([A-Za-z0-9_]+)\s*=\s*stringPreferencesKey\("([^"]+)"\)"""
        ).findAll(prefsSource).associate { it.groupValues[1] to it.groupValues[2] }
        assertTrue("failed to parse stringPreferencesKey constants", constToKey.size >= 53)

        val activitySource = repoFile(
            "src/main/java/me/rerere/rikkahub/ui/activity/SafeModeActivity.kt"
        ).readText()
        val labelStart = activitySource.indexOf("private fun storedFieldLabel")
        assertTrue("storedFieldLabel function not found", labelStart >= 0)
        val labelBlock = activitySource.substring(labelStart)
        val constToRes = Regex(
            """SettingsStore\.([A-Za-z0-9_]+)\.name\s*->\s*context\.getString\(\s*R\.string\.([A-Za-z0-9_]+)\s*\)"""
        ).findAll(labelBlock).associate { it.groupValues[1] to it.groupValues[2] }
        assertTrue("failed to parse storedFieldLabel mappings", constToRes.isNotEmpty())

        val mappedKeys = constToRes.keys.map { constName ->
            constToKey[constName]
                ?: error("storedFieldLabel references unknown SettingsStore constant $constName")
        }.toSet()
        assertEquals(
            "storedFieldLabel must map every PreferencesStore string key",
            constToKey.values.toSet(),
            mappedKeys,
        )

        val locales = listOf("values", "values-zh", "values-zh-rTW")
        val resources = locales.associateWith(::stringResources)
        for (resourceName in constToRes.values.toSet()) {
            for (locale in locales) {
                val value = resources.getValue(locale)[resourceName]
                assertNotNull("missing $resourceName in $locale", value)
                assertTrue("$resourceName must not be blank in $locale", !value.isNullOrBlank())
            }
        }
    }
}
