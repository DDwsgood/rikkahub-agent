package me.rerere.rikkahub.skills.js

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SkillWebviewUrlSecurityTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var skillsRoot: File
    private lateinit var skillDir: File
    private lateinit var scriptFile: File
    private lateinit var insideAsset: File
    private lateinit var outsideFile: File

    @Before
    fun setUp() {
        skillsRoot = tempFolder.newFolder("skills")
        skillDir = File(skillsRoot, "demo").apply { assertTrue(mkdirs()) }
        val scriptsDir = File(skillDir, "scripts").apply { mkdirs() }
        val assetsDir = File(skillDir, "assets").apply { mkdirs() }
        scriptFile = File(scriptsDir, "index.html").apply { writeText("<html></html>") }
        insideAsset = File(assetsDir, "ui.html").apply { writeText("<html>ui</html>") }
        outsideFile = tempFolder.newFile("secret.txt").apply { writeText("private") }
    }

    @Test
    fun `relative webview path is rewritten to per-skill virtual origin`() {
        val resolved = resolveSkillWebviewUrl("../assets/ui.html?v=123", scriptFile, skillDir)

        val host = JsSkillRunner.skillOriginHost("demo")
        assertEquals("https://$host/skill/assets/ui.html?v=123", resolved)
        assertFalse(resolved!!.startsWith("file:", ignoreCase = true))
    }

    @Test
    fun `relative webview path traversal outside skill dir is rejected`() {
        assertNull(resolveSkillWebviewUrl("../../secret.txt", scriptFile, skillDir))
        assertNull(resolveSkillWebviewUrl("/etc/hosts", scriptFile, skillDir))
        assertNull(resolveSkillWebviewUrl("../../../data/user/0/excp.rikkahub.bot/files/datastore/settings.preferences_pb", scriptFile, skillDir))
    }

    @Test
    fun `absolute file url inside skill dir is confined and rewritten`() {
        val url = "file://${insideAsset.absolutePath}?v=2"
        val resolved = resolveSkillWebviewUrl(url, scriptFile, skillDir)

        val host = JsSkillRunner.skillOriginHost("demo")
        assertEquals("https://$host/skill/assets/ui.html?v=2", resolved)
    }

    @Test
    fun `absolute file url outside skill dir is rejected`() {
        assertNull(resolveSkillWebviewUrl("file://${outsideFile.absolutePath}", scriptFile, skillDir))
        assertNull(resolveSkillWebviewUrl("file:///data/user/0/excp.rikkahub.bot/files/datastore/settings.preferences_pb", scriptFile, skillDir))
        assertNull(resolveSkillWebviewUrl("file:///etc/hosts", scriptFile, skillDir))
        assertNull(resolveSkillWebviewUrl("file:relative.html", scriptFile, skillDir))
        assertNull(resolveSkillWebviewUrl("file://remote-host/tmp/a.html", scriptFile, skillDir))
    }

    @Test
    fun `symlink inside skill dir pointing outside is rejected`() {
        val link = File(skillDir, "assets/escape.html")
        Files.createSymbolicLink(link.toPath(), outsideFile.toPath())

        assertNull(resolveSkillWebviewUrl("../assets/escape.html", scriptFile, skillDir))
        assertNull(resolveSkillWebviewUrl("file://${link.absolutePath}", scriptFile, skillDir))
    }

    @Test
    fun `other absolute schemes are rejected`() {
        assertNull(resolveSkillWebviewUrl("javascript:alert(1)", scriptFile, skillDir))
        assertNull(resolveSkillWebviewUrl("content://me.rerere.rikkahub.provider/file", scriptFile, skillDir))
        assertNull(resolveSkillWebviewUrl("intent://scan/#Intent;scheme=zxing;end", scriptFile, skillDir))
    }

    @Test
    fun `virtual skill url resolves back to owning skill directory`() {
        val host = JsSkillRunner.skillOriginHost("demo")
        val url = "https://$host/skill/assets/ui.html?x=1"

        val target = resolveSkillWebviewAssetTarget(skillsRoot, url)

        assertNotNull(target)
        val resolvedTarget = target!!
        assertEquals(host, resolvedTarget.originHost)
        assertEquals(skillDir.canonicalFile, resolvedTarget.skillRoot.canonicalFile)
    }

    @Test
    fun `virtual skill url rejects unknown hosts wrong paths and traversal`() {
        val unknownHost = JsSkillRunner.skillOriginHost("missing-skill")
        assertNull(resolveSkillWebviewAssetTarget(skillsRoot, "https://$unknownHost/skill/index.html"))

        val host = JsSkillRunner.skillOriginHost("demo")
        assertNull(resolveSkillWebviewAssetTarget(skillsRoot, "https://$host/other/index.html"))
        assertNull(resolveSkillWebviewAssetTarget(skillsRoot, "https://$host/skill/../secret.txt"))
        assertNull(resolveSkillWebviewAssetTarget(skillsRoot, "http://$host/skill/assets/ui.html"))
        assertNull(resolveSkillWebviewAssetTarget(skillsRoot, "file://$host/skill/assets/ui.html"))
    }

    @Test
    fun `skill webview card validation rejects file and dangerous schemes but allows remote and virtual urls`() {
        val host = JsSkillRunner.skillOriginHost("demo")
        assertTrue(isAllowedSkillWebviewUrl("https://$host/skill/assets/ui.html?v=1"))
        assertTrue(isAllowedSkillWebviewUrl("https://maps.google.com/maps?q=x&output=embed"))
        assertTrue(isAllowedSkillWebviewUrl("http://example.com/page"))
        assertTrue(isAllowedSkillWebviewUrl("data:text/html,%3Ch1%3Ehi%3C%2Fh1%3E"))

        assertFalse(isAllowedSkillWebviewUrl("file:///data/user/0/excp.rikkahub.bot/files/datastore/settings.preferences_pb"))
        assertFalse(isAllowedSkillWebviewUrl("file:///tmp/secret.txt"))
        assertFalse(isAllowedSkillWebviewUrl("content://me.rerere.rikkahub.provider/file"))
        assertFalse(isAllowedSkillWebviewUrl("javascript:alert(1)"))
        assertFalse(isAllowedSkillWebviewUrl("intent://scan"))
        assertFalse(isAllowedSkillWebviewUrl("https://$host/skill/../secret.txt"))
        assertFalse(isAllowedSkillWebviewUrl("https://$host/other/index.html"))
        assertFalse(isAllowedSkillWebviewUrl(""))
    }

    @Test
    fun `skill asset url helper distinguishes virtual assets from ordinary urls`() {
        val host = JsSkillRunner.skillOriginHost("demo")
        assertTrue(isSkillWebviewAssetUrl("https://$host/skill/assets/ui.html"))
        assertFalse(isSkillWebviewAssetUrl("https://example.com/assets/ui.html"))
        assertFalse(isSkillWebviewAssetUrl("https://$host/other/ui.html"))
        assertFalse(isSkillWebviewAssetUrl("https://$host/skill/../secret.txt"))
        assertFalse(isSkillWebviewAssetUrl("file:///android_asset/ui.html"))
    }
}
