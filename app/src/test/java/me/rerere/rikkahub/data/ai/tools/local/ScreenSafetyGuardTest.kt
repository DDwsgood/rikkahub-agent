package me.rerere.rikkahub.data.ai.tools.local

import android.text.InputType
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenSafetyGuardTest {

    private val defaultConfig = ScreenSafetyConfig()

    private fun assertDenied(
        verdict: ScreenSafetyVerdict,
        reason: String,
        category: String? = null,
    ): ScreenSafetyVerdict.Deny {
        assertTrue("expected denial, got $verdict", verdict is ScreenSafetyVerdict.Deny)
        val deny = verdict as ScreenSafetyVerdict.Deny
        assertEquals(reason, deny.reason)
        if (category != null) assertEquals(category, deny.category)
        return deny
    }

    @Test
    fun `default protected apps include banking payment password manager authenticator and system permission`() {
        val cases = mapOf(
            "com.eg.android.AlipayGphone" to "payment",
            "com.icbc" to "banking",
            "cmb.pb" to "banking",
            "com.x8bit.bitwarden" to "password_manager",
            "com.google.android.apps.authenticator2" to "authenticator",
            "com.android.permissioncontroller" to "system_permission",
            "com.android.packageinstaller" to "system_permission",
            "com.android.credentialmanager" to "credential_ui",
        )
        cases.forEach { (pkg, category) ->
            val verdict = ScreenSafetyGuard.evaluateForeground(pkg, defaultConfig, "read_window_tree")
            assertDenied(verdict, "protected_app", category)
        }
    }

    @Test
    fun `package keyword heuristics protect custom banking wallet and password packages`() {
        assertEquals(
            "banking",
            ScreenSafetyGuard.protectedAppCategory("com.example.mybank", defaultConfig)?.wire,
        )
        assertEquals(
            "payment",
            ScreenSafetyGuard.protectedAppCategory("com.example.wallet", defaultConfig)?.wire,
        )
        assertEquals(
            "payment",
            ScreenSafetyGuard.protectedAppCategory("com.example.pay", defaultConfig)?.wire,
        )
        assertEquals(
            "password_manager",
            ScreenSafetyGuard.protectedAppCategory("com.example.passwordmanager", defaultConfig)?.wire,
        )
        assertEquals(
            "authenticator",
            ScreenSafetyGuard.protectedAppCategory("com.example.authenticator", defaultConfig)?.wire,
        )
    }

    @Test
    fun `normal apps are allowed including WeChat by default`() {
        listOf(
            "com.android.chrome",
            "com.termux",
            "com.android.settings",
            "com.tencent.mm", // intentionally allowed by default; can be added as custom
            "com.example.compass", // "pass" substring must not match a normal app
            "com.example.search",
        ).forEach { pkg ->
            val verdict = ScreenSafetyGuard.evaluateForeground(pkg, defaultConfig, "tap")
            assertTrue("expected $pkg allowed, got $verdict", verdict is ScreenSafetyVerdict.Allow)
        }
    }

    @Test
    fun `null or blank package fails closed as unknown foreground`() {
        listOf(null, "", "   ").forEach { pkg ->
            val verdict = ScreenSafetyGuard.evaluateForeground(pkg, defaultConfig, "read_window_tree")
            assertDenied(verdict, "unknown_foreground")
        }
    }

    @Test
    fun `custom protected package must be valid and is matched case-insensitively`() {
        assertNull(ScreenSafetyGuard.normalizePackageName("not a package"))
        assertNull(ScreenSafetyGuard.normalizePackageName("single"))
        assertEquals("com.tencent.mm", ScreenSafetyGuard.normalizePackageName(" Com.Tencent.MM "))
        val config = ScreenSafetyConfig(customProtectedPackages = setOf("com.tencent.mm"))
        val verdict = ScreenSafetyGuard.evaluateForeground("com.tencent.mm", config, "tap")
        assertDenied(verdict, "protected_app", "custom")
    }

    @Test
    fun `password node is denied as protected field`() {
        val facts = ScreenFieldFacts(isPassword = true, isEditable = true, className = "android.widget.EditText")
        val verdict = ScreenSafetyGuard.evaluateField(
            packageName = "com.example.app",
            facts = facts,
            config = defaultConfig,
            toolName = "read_window_tree",
        )
        assertDenied(verdict, "protected_field", "password_field")
    }

    @Test
    fun `password input type is denied even when isPassword flag is missing`() {
        val facts = ScreenFieldFacts(
            isEditable = true,
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            className = "android.widget.EditText",
        )
        val verdict = ScreenSafetyGuard.evaluateField("com.example.app", facts, defaultConfig, "set_text")
        assertDenied(verdict, "protected_field", "password_field")

        val numberPin = ScreenFieldFacts(
            isEditable = true,
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD,
        )
        assertDenied(
            ScreenSafetyGuard.evaluateField("com.example.app", numberPin, defaultConfig, "set_text"),
            "protected_field",
            "password_field",
        )
    }

    @Test
    fun `sensitive hint view id content description and autofill hints are detected`() {
        val hintFacts = ScreenFieldFacts(
            isEditable = true,
            hint = "Enter your PIN",
            className = "android.widget.EditText",
        )
        assertDenied(
            ScreenSafetyGuard.evaluateField("com.example.app", hintFacts, defaultConfig, "read_window_tree"),
            "protected_field",
            "sensitive_hint",
        )

        val viewIdFacts = ScreenFieldFacts(
            isEditable = true,
            viewId = "com.example:id/et_password",
            className = "android.widget.EditText",
        )
        assertDenied(
            ScreenSafetyGuard.evaluateField("com.example.app", viewIdFacts, defaultConfig, "read_window_tree"),
            "protected_field",
            "sensitive_hint",
        )

        val cjkFacts = ScreenFieldFacts(
            isEditable = true,
            hint = "请输入支付密码",
            className = "android.widget.EditText",
        )
        assertDenied(
            ScreenSafetyGuard.evaluateField("com.example.app", cjkFacts, defaultConfig, "click_node"),
            "protected_field",
            "sensitive_hint",
        )

        val autofillFacts = ScreenFieldFacts(
            isEditable = true,
            autofillHints = listOf("creditCardNumber"),
            className = "android.widget.EditText",
        )
        assertDenied(
            ScreenSafetyGuard.evaluateField("com.example.app", autofillFacts, defaultConfig, "read_window_tree"),
            "protected_field",
            "autofill_sensitive",
        )

        val sensitiveNodeFacts = ScreenFieldFacts(isAccessibilityDataSensitive = true)
        assertDenied(
            ScreenSafetyGuard.evaluateField("com.example.app", sensitiveNodeFacts, defaultConfig, "read_window_tree"),
            "protected_field",
            "sensitive_node",
        )
    }

    @Test
    fun `normal editable fields and labels are not flagged`() {
        val searchField = ScreenFieldFacts(
            isEditable = true,
            hint = "Search messages",
            viewId = "com.example:id/search_input",
            contentDescription = "Search",
            className = "android.widget.EditText",
        )
        assertNull(ScreenSafetyGuard.sensitiveFieldReason(searchField))
        assertTrue(
            ScreenSafetyGuard.evaluateField(
                "com.example.app", searchField, defaultConfig, "set_text",
            ) is ScreenSafetyVerdict.Allow
        )
        assertFalse(ScreenSafetyGuard.isSensitiveLabel("Email address"))
        assertFalse(ScreenSafetyGuard.isSensitiveLabel("shipping_address"))
        assertFalse(ScreenSafetyGuard.isSensitiveLabel("compass"))
        assertTrue(ScreenSafetyGuard.isSensitiveLabel("Enter CVV"))
        assertTrue(ScreenSafetyGuard.isSensitiveLabel("creditCardNumber"))
        assertTrue(ScreenSafetyGuard.isSensitiveLabel("请输入验证码"))
    }

    @Test
    fun `editor info preflight blocks password and protected package and allows normal field`() {
        assertDenied(
            ScreenSafetyGuard.evaluateEditorInfo(
                packageName = "com.example.app",
                fieldHint = "Password",
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
                isPassword = true,
                config = defaultConfig,
                toolName = "keyboard_type",
            ),
            "protected_field",
            "password_field",
        )
        assertDenied(
            ScreenSafetyGuard.evaluateEditorInfo(
                packageName = "com.icbc",
                fieldHint = "Search",
                inputType = InputType.TYPE_CLASS_TEXT,
                isPassword = false,
                config = defaultConfig,
                toolName = "keyboard_type",
            ),
            "protected_app",
            "banking",
        )
        assertDenied(
            ScreenSafetyGuard.evaluateEditorInfo(
                packageName = null,
                fieldHint = "Search",
                inputType = InputType.TYPE_CLASS_TEXT,
                isPassword = false,
                config = defaultConfig,
                toolName = "keyboard_read_field",
            ),
            "unknown_foreground",
        )
        val allowed = ScreenSafetyGuard.evaluateEditorInfo(
            packageName = "com.example.app",
            fieldHint = "Search",
            inputType = InputType.TYPE_CLASS_TEXT,
            isPassword = false,
            config = defaultConfig,
            toolName = "keyboard_type",
        )
        assertTrue(allowed is ScreenSafetyVerdict.Allow)
    }

    @Test
    fun `disabled protection allows every screen including protected app password field and unknown package`() {
        val disabled = ScreenSafetyConfig(enabled = false)
        assertTrue(
            ScreenSafetyGuard.evaluateForeground("com.icbc", disabled, "tap") is ScreenSafetyVerdict.Allow
        )
        assertTrue(
            ScreenSafetyGuard.evaluateForeground(null, disabled, "tap") is ScreenSafetyVerdict.Allow
        )
        val passwordFacts = ScreenFieldFacts(isPassword = true, isEditable = true)
        assertTrue(
            ScreenSafetyGuard.evaluateField("com.example.app", passwordFacts, disabled, "set_text") is ScreenSafetyVerdict.Allow
        )
        assertTrue(
            ScreenSafetyGuard.evaluateEditorInfo(
                packageName = "com.icbc",
                fieldHint = "Password",
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
                isPassword = true,
                config = disabled,
                toolName = "keyboard_type",
            ) is ScreenSafetyVerdict.Allow
        )
    }

    @Test
    fun `loadConfig fails closed when preferences throw and preserves explicit disable`() = runBlocking {
        val failed = ScreenSafetyGuard.loadConfig { error("datastore broken") }
        assertTrue(failed.enabled)
        assertTrue(failed.customProtectedPackages.isEmpty())

        val disabled = ScreenSafetyGuard.loadConfig { ScreenSafetyConfig(enabled = false) }
        assertFalse(disabled.enabled)

        val normalized = ScreenSafetyGuard.loadConfig {
            ScreenSafetyConfig(
                customProtectedPackages = setOf(" Com.Tencent.MM ", "invalid package"),
            )
        }
        assertEquals(setOf("com.tencent.mm"), normalized.customProtectedPackages)
    }

    @Test
    fun `structured refusal envelope is content free and does not leak sensitive hint`() {
        ScreenSafetyGuard.clearRecentHitsForTests()
        val secretHint = "Enter password hunter2-super-secret"
        val verdict = ScreenSafetyGuard.evaluateField(
            packageName = "com.example.app",
            facts = ScreenFieldFacts(
                isEditable = true,
                hint = secretHint,
                viewId = "com.example:id/secret_view_id",
                className = "android.widget.EditText",
            ),
            config = defaultConfig,
            toolName = "read_window_tree",
        )
        val deny = assertDenied(verdict, "protected_field", "sensitive_hint")
        assertFalse(deny.toString().contains("hunter2"))
        assertFalse(deny.toString().contains("secret_view_id"))

        val envelope = ScreenSafetyGuard.blockedResult(null, "read_window_tree", deny).toString()
        val json = Json.parseToJsonElement(envelope).jsonObject
        assertEquals("screen_safety_blocked", json["error"]?.jsonPrimitive?.content)
        assertEquals("protected_field", json["reason"]?.jsonPrimitive?.content)
        assertEquals("protected_field", json["safety_reason"]?.jsonPrimitive?.content)
        assertEquals("sensitive_hint", json["category"]?.jsonPrimitive?.content)
        assertEquals("true", json["paused"]?.jsonPrimitive?.content)
        assertEquals("true", json["requires_user_action"]?.jsonPrimitive?.content)
        assertTrue(json["recovery"]?.jsonPrimitive?.content?.isNotBlank() == true)
        assertFalse(envelope.contains("hunter2"))
        assertFalse(envelope.contains("secret_view_id"))
        assertFalse(envelope.contains(secretHint))

        val hit = ScreenSafetyGuard.recentHits.value.lastOrNull()
        assertNotNull(hit)
        assertEquals("read_window_tree", hit?.toolName)
        assertEquals("protected_field", hit?.reason)
        assertEquals("sensitive_hint", hit?.category)
        assertFalse(hit.toString().contains("hunter2"))
    }
}
