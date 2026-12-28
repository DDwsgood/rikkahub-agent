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

    // -- protected apps / package heuristics ------------------------------------------------

    @Test
    fun `default protected apps include banking payment password manager authenticator and system permission`() {
        val cases = mapOf(
            "com.eg.android.AlipayGphone" to "payment",
            "com.unionpay" to "payment",
            "com.squareup.cash" to "payment",
            "com.icbc" to "banking",
            "cmb.pb" to "banking",
            "com.chase.sig.android" to "banking",
            "com.wf.wellsfargomobile" to "banking",
            "com.x8bit.bitwarden" to "password_manager",
            "io.enpass.app" to "password_manager",
            "com.callpod.android_apps.keeper" to "password_manager",
            "com.google.android.apps.authenticator2" to "authenticator",
            "com.yubico.yubioath" to "authenticator",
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
            "banking",
            ScreenSafetyGuard.protectedAppCategory("com.example.bankapp", defaultConfig)?.wire,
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
            "payment",
            ScreenSafetyGuard.protectedAppCategory("com.example.mypay", defaultConfig)?.wire,
        )
        assertEquals(
            "password_manager",
            ScreenSafetyGuard.protectedAppCategory("com.example.passwordmanager", defaultConfig)?.wire,
        )
        assertEquals(
            "authenticator",
            ScreenSafetyGuard.protectedAppCategory("com.example.authenticator", defaultConfig)?.wire,
        )
        assertEquals(
            "credential_ui",
            ScreenSafetyGuard.protectedAppCategory("com.example.credentialmanager", defaultConfig)?.wire,
        )
    }

    @Test
    fun `package heuristics do not false-positive on ordinary packages containing pay bank or credential`() {
        listOf(
            "com.example.payload",
            "com.example.display",
            "com.example.payroll",
            "com.example.embankment",
            "com.example.banknote",
            "com.example.credentialless",
            "com.example.mycredential",
            "com.example.sketchbook",
        ).forEach { pkg ->
            assertNull(
                "expected $pkg to be allowed, got ${ScreenSafetyGuard.protectedAppCategory(pkg, defaultConfig)}",
                ScreenSafetyGuard.protectedAppCategory(pkg, defaultConfig),
            )
        }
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
        assertNull(ScreenSafetyGuard.normalizePackageName("com.example."))
        assertEquals("com.tencent.mm", ScreenSafetyGuard.normalizePackageName(" Com.Tencent.MM "))
        val config = ScreenSafetyConfig(customProtectedPackages = setOf("com.tencent.mm"))
        val verdict = ScreenSafetyGuard.evaluateForeground("com.tencent.mm", config, "tap")
        assertDenied(verdict, "protected_app", "custom")
    }

    // -- fields / labels -------------------------------------------------------------------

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
    fun `sensitive hint view id content description and sensitive node flag are detected`() {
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

        val contentDescriptionFacts = ScreenFieldFacts(
            isEditable = true,
            contentDescription = "Enter password",
            className = "android.widget.EditText",
        )
        assertDenied(
            ScreenSafetyGuard.evaluateField("com.example.app", contentDescriptionFacts, defaultConfig, "click_node"),
            "protected_field",
            "sensitive_hint",
        )

        val sensitiveNodeFacts = ScreenFieldFacts(isAccessibilityDataSensitive = true)
        assertDenied(
            ScreenSafetyGuard.evaluateField("com.example.app", sensitiveNodeFacts, defaultConfig, "read_window_tree"),
            "protected_field",
            "sensitive_node",
        )
    }

    @Test
    fun `sensitive labels cover simplified traditional CJK English Japanese and Korean`() {
        val sensitive = listOf(
            // Simplified / Traditional Chinese
            "请输入支付密码",
            "請輸入驗證碼",
            "銀行卡卡號",
            "請輸入憑證",
            // Japanese
            "パスワードを入力",
            "暗証番号",
            "認証コード",
            "カード番号",
            // Korean
            "비밀번호 입력",
            "인증번호",
            "카드번호",
            // English
            "Enter CVV",
            "creditCardNumber",
            "Card verification value",
            "Two-factor code",
            "Routing number",
        )
        sensitive.forEach { label ->
            assertTrue("expected sensitive label: $label", ScreenSafetyGuard.isSensitiveLabel(label))
        }
        val normal = listOf(
            "Search messages",
            "Email address",
            "shipping_address",
            "compass",
            "Please verify your email",
            "一般搜尋",
            "通常の検索",
            "일반 검색",
        )
        normal.forEach { label ->
            assertFalse("expected normal label: $label", ScreenSafetyGuard.isSensitiveLabel(label))
        }
    }

    @Test
    fun `localized sensitive fields in editable nodes are denied as sensitive hint`() {
        listOf(
            "請輸入密碼",
            "パスワード",
            "暗証番号",
            "비밀번호",
            "카드번호",
        ).forEach { hint ->
            val facts = ScreenFieldFacts(
                isEditable = true,
                hint = hint,
                className = "android.widget.EditText",
            )
            assertDenied(
                ScreenSafetyGuard.evaluateField("com.example.app", facts, defaultConfig, "read_window_tree"),
                "protected_field",
                "sensitive_hint",
            )
        }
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

    // -- node facts extraction seam --------------------------------------------------------

    @Test
    fun `node field facts extract real metadata and gate API 34 sensitive flag by sdk`() {
        val node = TestSafetyNode(
            pkg = "com.example.app",
            facts = ScreenFieldFacts(
                isPassword = true,
                isEditable = true,
                isAccessibilityDataSensitive = true,
                hint = "Enter PIN",
                viewId = "com.example:id/et_password",
                className = "android.widget.EditText",
                contentDescription = "Password field",
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            ),
        )
        val sdk34 = ScreenSafetyGuard.screenFieldFactsOf(node, sdkInt = 34)
        assertTrue(sdk34.isPassword)
        assertTrue(sdk34.isEditable)
        assertTrue(sdk34.isAccessibilityDataSensitive)
        assertEquals("Enter PIN", sdk34.hint)
        assertEquals("com.example:id/et_password", sdk34.viewId)
        assertEquals("android.widget.EditText", sdk34.className)
        assertEquals("Password field", sdk34.contentDescription)
        assertEquals(
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            sdk34.inputType,
        )

        val sdk33 = ScreenSafetyGuard.screenFieldFactsOf(node, sdkInt = 33)
        assertFalse("isAccessibilityDataSensitive is API 34+ only", sdk33.isAccessibilityDataSensitive)
        val sdk25 = ScreenSafetyGuard.screenFieldFactsOf(node, sdkInt = 25)
        assertNull("hintText is API 26+ only", sdk25.hint)

        assertEquals(sdk34, ScreenSafetyGuard.nodeFieldFacts(node))
        assertDenied(
            ScreenSafetyGuard.sensitiveNodeVerdict("com.example.app", node, "click_node", defaultConfig)!!,
            "protected_field",
            "password_field",
        )
        assertNull(
            ScreenSafetyGuard.sensitiveNodeVerdict(
                "com.example.app",
                TestSafetyNode(facts = ScreenFieldFacts(isEditable = true, hint = "Search")),
                "click_node",
                defaultConfig,
            )
        )
    }

    @Test
    fun `viewId hint and content description are only treated as sensitive for editable or input nodes`() {
        val staticLabel = ScreenFieldFacts(
            isEditable = false,
            className = "android.widget.TextView",
            hint = "Enter password",
            viewId = "id/et_password",
            contentDescription = "Password",
        )
        assertNull(ScreenSafetyGuard.sensitiveFieldReason(staticLabel))
    }

    // -- root / active screen / scan / tree-safe ------------------------------------------

    @Test
    fun `evaluateRoot denies keyguard protected app sensitive field and fail-closed errors`() {
        val safeRoot = TestSafetyNode(pkg = "com.example.app")
        assertDenied(
            ScreenSafetyGuard.evaluateRoot(
                TestSafetyTree(rootNode = safeRoot, keyguardLocked = true),
                safeRoot,
                "tap",
                defaultConfig,
            ),
            "keyguard_locked",
            "system_auth",
        )
        assertDenied(
            ScreenSafetyGuard.evaluateRoot(
                TestSafetyTree(rootNode = safeRoot, keyguardThrows = true),
                safeRoot,
                "tap",
                defaultConfig,
            ),
            "keyguard_locked",
            "system_auth",
        )
        assertDenied(
            ScreenSafetyGuard.evaluateRoot(
                TestSafetyTree(rootNode = safeRoot),
                TestSafetyNode(pkg = "com.icbc"),
                "tap",
                defaultConfig,
            ),
            "protected_app",
            "banking",
        )
        assertDenied(
            ScreenSafetyGuard.evaluateRoot(
                TestSafetyTree(rootNode = safeRoot),
                TestSafetyNode(pkg = null),
                "tap",
                defaultConfig,
            ),
            "unknown_foreground",
        )
        assertDenied(
            ScreenSafetyGuard.evaluateRoot(
                TestSafetyTree(rootNode = safeRoot),
                TestSafetyNode(packageThrows = true),
                "tap",
                defaultConfig,
            ),
            "safety_check_failed",
            "guard_error",
        )

        val child = TestSafetyNode(
            facts = ScreenFieldFacts(
                isEditable = true,
                hint = "Enter your PIN",
                className = "android.widget.EditText",
            ),
        )
        val rootWithField = TestSafetyNode(pkg = "com.example.app", children = listOf(child))
        assertDenied(
            ScreenSafetyGuard.evaluateRoot(
                TestSafetyTree(rootNode = rootWithField),
                rootWithField,
                "read_window_tree",
                defaultConfig,
            ),
            "protected_field",
            "sensitive_hint",
        )
        assertEquals("visited non-root node must be recycled", 1, child.recycleCount)
        assertEquals("root must not be recycled by scan", 0, rootWithField.recycleCount)

        val failingChild = TestSafetyNode(classNameThrows = true)
        val rootWithFailingChild = TestSafetyNode(pkg = "com.example.app", children = listOf(failingChild))
        assertDenied(
            ScreenSafetyGuard.evaluateRoot(
                TestSafetyTree(rootNode = rootWithFailingChild),
                rootWithFailingChild,
                "read_window_tree",
                defaultConfig,
            ),
            "safety_check_failed",
            "guard_error",
        )
        assertEquals(1, failingChild.recycleCount)
    }

    @Test
    fun `evaluateActiveScreen handles keyguard root missing root exceptions and disabled config`() {
        val safeRoot = TestSafetyNode(pkg = "com.example.app")
        assertDenied(
            ScreenSafetyGuard.evaluateActiveScreen(
                TestSafetyTree(rootNode = safeRoot, keyguardLocked = true),
                "tap",
                defaultConfig,
            ),
            "keyguard_locked",
            "system_auth",
        )
        assertDenied(
            ScreenSafetyGuard.evaluateActiveScreen(TestSafetyTree(rootNode = null), "tap", defaultConfig),
            "unknown_foreground",
        )
        assertDenied(
            ScreenSafetyGuard.evaluateActiveScreen(TestSafetyTree(rootThrows = true), "tap", defaultConfig),
            "safety_check_failed",
            "guard_error",
        )
        assertTrue(
            ScreenSafetyGuard.evaluateActiveScreen(
                TestSafetyTree(rootNode = safeRoot),
                "tap",
                defaultConfig,
            ) is ScreenSafetyVerdict.Allow
        )

        val disabled = ScreenSafetyConfig(enabled = false)
        assertTrue(
            ScreenSafetyGuard.evaluateActiveScreen(
                TestSafetyTree(rootNode = null, keyguardLocked = true, rootThrows = true),
                "tap",
                disabled,
            ) is ScreenSafetyVerdict.Allow
        )
        assertTrue(
            ScreenSafetyGuard.evaluateRoot(
                TestSafetyTree(keyguardLocked = true),
                TestSafetyNode(pkg = "com.icbc"),
                "tap",
                disabled,
            ) is ScreenSafetyVerdict.Allow
        )
    }

    @Test
    fun `scanSensitiveFields returns clear sensitive and failed and recycles queued siblings`() {
        val safeChild = TestSafetyNode(facts = ScreenFieldFacts(isEditable = true, hint = "Search"))
        val okRoot = TestSafetyNode(pkg = "com.example.app", children = listOf(safeChild))
        assertEquals(FieldScanResult.Clear, ScreenSafetyGuard.scanSensitiveFields(okRoot))
        assertEquals(1, safeChild.recycleCount)
        assertEquals(0, okRoot.recycleCount)

        val passwordChild = TestSafetyNode(facts = ScreenFieldFacts(isPassword = true))
        val sibling = TestSafetyNode()
        val sensitiveRoot = TestSafetyNode(
            pkg = "com.example.app",
            children = listOf(passwordChild, sibling),
        )
        val result = ScreenSafetyGuard.scanSensitiveFields(sensitiveRoot)
        assertTrue(result is FieldScanResult.Sensitive)
        assertEquals(SensitiveFieldReason.PASSWORD_FIELD, (result as FieldScanResult.Sensitive).reason)
        assertEquals(1, passwordChild.recycleCount)
        assertEquals("queued sibling must be recycled when scan stops early", 1, sibling.recycleCount)
        assertEquals(0, sensitiveRoot.recycleCount)

        val throwingChild = TestSafetyNode(classNameThrows = true)
        val badRoot = TestSafetyNode(pkg = "com.example.app", children = listOf(throwingChild))
        assertEquals(FieldScanResult.Failed, ScreenSafetyGuard.scanSensitiveFields(badRoot))
        assertEquals(1, throwingChild.recycleCount)
    }

    @Test
    fun `isTreeReadSafe returns false for unsafe or failing trees and true when disabled`() {
        assertTrue(
            ScreenSafetyGuard.isTreeReadSafe(
                TestSafetyTree(rootNode = TestSafetyNode(pkg = "com.example.app")),
                defaultConfig,
            )
        )
        assertFalse(
            ScreenSafetyGuard.isTreeReadSafe(
                TestSafetyTree(rootNode = TestSafetyNode(pkg = "com.icbc")),
                defaultConfig,
            )
        )
        assertFalse(
            ScreenSafetyGuard.isTreeReadSafe(
                TestSafetyTree(rootNode = null),
                defaultConfig,
            )
        )
        assertFalse(
            ScreenSafetyGuard.isTreeReadSafe(
                TestSafetyTree(rootNode = TestSafetyNode(pkg = "com.example.app", classNameThrows = true)),
                defaultConfig,
            )
        )
        assertFalse(
            ScreenSafetyGuard.isTreeReadSafe(
                TestSafetyTree(rootNode = TestSafetyNode(pkg = "com.example.app"), keyguardLocked = true),
                defaultConfig,
            )
        )
        assertTrue(
            ScreenSafetyGuard.isTreeReadSafe(
                TestSafetyTree(rootNode = null, keyguardLocked = true, rootThrows = true),
                ScreenSafetyConfig(enabled = false),
            )
        )
    }

    @Test
    fun `evaluateRunningAccessibilityScreen uses provided tree and fails closed`() {
        val safeTree = TestSafetyTree(rootNode = TestSafetyNode(pkg = "com.example.app"))
        assertTrue(
            ScreenSafetyGuard.evaluateRunningAccessibilityScreen(
                "keyboard_type",
                defaultConfig,
                treeProvider = { safeTree },
            ) is ScreenSafetyVerdict.Allow
        )
        val protectedTree = TestSafetyTree(rootNode = TestSafetyNode(pkg = "com.icbc"))
        assertDenied(
            ScreenSafetyGuard.evaluateRunningAccessibilityScreen(
                "keyboard_type",
                defaultConfig,
                treeProvider = { protectedTree },
            ),
            "protected_app",
            "banking",
        )
        assertTrue(
            ScreenSafetyGuard.evaluateRunningAccessibilityScreen(
                "keyboard_type",
                defaultConfig,
                treeProvider = { null },
            ) is ScreenSafetyVerdict.Allow
        )
        assertDenied(
            ScreenSafetyGuard.evaluateRunningAccessibilityScreen(
                "keyboard_type",
                defaultConfig,
                treeProvider = { throw IllegalStateException("boom") },
            ),
            "safety_check_failed",
            "guard_error",
        )
        assertTrue(
            ScreenSafetyGuard.evaluateRunningAccessibilityScreen(
                "keyboard_type",
                ScreenSafetyConfig(enabled = false),
                treeProvider = { throw IllegalStateException("should not be called") },
            ) is ScreenSafetyVerdict.Allow
        )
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
        assertNull(
            ScreenSafetyGuard.sensitiveNodeVerdict(
                "com.example.app",
                TestSafetyNode(facts = ScreenFieldFacts(isPassword = true)),
                "set_text",
                disabled,
            )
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
    fun `structured refusal envelope is content free and uses an injectable hit store`() {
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

        val hits = ScreenSafetyHits()
        val envelope = ScreenSafetyGuard.blockedResult(null, "read_window_tree", deny, hits).toString()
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

        val hit = hits.recentHits.value.lastOrNull()
        assertNotNull(hit)
        assertEquals("read_window_tree", hit?.toolName)
        assertEquals("protected_field", hit?.reason)
        assertEquals("sensitive_hint", hit?.category)
        assertFalse(hit.toString().contains("hunter2"))

        val secondHits = ScreenSafetyHits()
        ScreenSafetyGuard.recordBlock("tap", deny, nowMs = 1234L, hits = secondHits)
        assertEquals(1234L, secondHits.recentHits.value.single().timestampMs)
        assertTrue("local store isolation: default global store untouched by test store", hits.recentHits.value.size == 1)
    }
}
