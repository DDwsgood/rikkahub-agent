package me.rerere.rikkahub.data.ai.tools.local

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Static resource/source consistency guards for Android Accessibility metadata that cannot
 * be exercised by JVM unit tests (no Robolectric dependency in this project).
 *
 * - Without `flagReportViewIds` in accessibility_service_config.xml, Android leaves
 *   AccessibilityNodeInfo.viewIdResourceName null, which silently disables the guard's
 *   view-id heuristic on real devices.
 * - Android's AccessibilityNodeInfo has no Autofill hints API; the guard must not carry a
 *   dead autofill branch that tests could accidentally "prove" via hand-built facts.
 */
class AccessibilityServiceConfigGuardTest {

    private fun repoFile(path: String): File {
        val candidates = listOf(File(path), File("app/$path"))
        return candidates.firstOrNull { it.exists() }
            ?: error("repo file not found: $path (cwd=${File("").absolutePath})")
    }

    @Test
    fun `accessibility service config requests view ids while keeping window content and screenshots`() {
        val xml = repoFile("src/main/res/xml/accessibility_service_config.xml").readText()
        val flagsLine = xml.lineSequence()
            .firstOrNull { it.contains("android:accessibilityFlags") }
            ?: error("accessibilityFlags missing from service config")
        assertTrue(
            "accessibility service config must include flagReportViewIds so viewIdResourceName is populated: $flagsLine",
            flagsLine.contains("flagReportViewIds"),
        )
        assertTrue(xml.contains("android:canRetrieveWindowContent=\"true\""))
        assertTrue(xml.contains("android:canTakeScreenshot=\"true\""))
    }

    @Test
    fun `screen safety guard has no dead autofill branch and reads node metadata from real node`() {
        val source = repoFile(
            "src/main/java/me/rerere/rikkahub/data/ai/tools/local/ScreenSafetyGuard.kt"
        ).readText()
        assertFalse(
            "autofillHints does not exist on AccessibilityNodeInfo and must stay removed",
            source.contains("autofillHints") || source.contains("AUTOFILL_SENSITIVE"),
        )
        assertTrue(source.contains("viewIdResourceName"))
        assertTrue(source.contains("isAccessibilityDataSensitive"))
        assertTrue(source.contains("hintText"))
        assertTrue(source.contains("contentDescription"))
        assertTrue(source.contains("isPassword"))
        assertTrue(source.contains("inputType"))
    }
}
