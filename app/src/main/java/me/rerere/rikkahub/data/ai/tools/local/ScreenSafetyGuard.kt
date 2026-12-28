package me.rerere.rikkahub.data.ai.tools.local

import android.app.KeyguardManager
import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.text.InputType
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.service.ActionLogEntry
import me.rerere.rikkahub.service.RikkaAccessibilityService

/**
 * Immutable configuration snapshot for the screen-safety guard.
 *
 * [enabled] defaults to true and fails closed: if the persisted preferences cannot be read,
 * [ScreenSafetyGuard.loadConfig] returns an enabled config with the default protected apps.
 */
data class ScreenSafetyConfig(
    val enabled: Boolean = true,
    val customProtectedPackages: Set<String> = emptySet(),
)

internal enum class ProtectedAppCategory(val wire: String) {
    PAYMENT("payment"),
    BANKING("banking"),
    PASSWORD_MANAGER("password_manager"),
    AUTHENTICATOR("authenticator"),
    SYSTEM_PERMISSION("system_permission"),
    CREDENTIAL("credential_ui"),
    CUSTOM("custom"),
}

internal enum class SensitiveFieldReason(val wire: String) {
    PASSWORD_FIELD("password_field"),
    SENSITIVE_NODE("sensitive_node"),
    SENSITIVE_HINT("sensitive_hint"),
}

/**
 * Metadata-only facts about an accessibility node or focused editor. Deliberately excludes
 * node text: the guard evaluates safety without copying screen content into its state,
 * logs, or error envelopes.
 *
 * Note: Android's AccessibilityNodeInfo does not expose Autofill hints. Earlier revisions
 * carried a dead Autofill-hint field/rule that production could never populate (a false sense
 * of coverage); field detection now relies only on facts obtainable from the node.
 */
internal data class ScreenFieldFacts(
    val isPassword: Boolean = false,
    val isEditable: Boolean = false,
    val isAccessibilityDataSensitive: Boolean = false,
    val hint: String? = null,
    val viewId: String? = null,
    val className: String? = null,
    val contentDescription: String? = null,
    val inputType: Int? = null,
)

internal sealed class ScreenSafetyVerdict {
    data object Allow : ScreenSafetyVerdict()

    data class Deny(
        val reason: String,
        val category: String?,
        val packageName: String?,
        val toolName: String,
    ) : ScreenSafetyVerdict()
}

internal data class ScreenSafetyHit(
    val timestampMs: Long,
    val toolName: String,
    val reason: String,
    val category: String?,
    val packageName: String?,
)

internal sealed class FieldScanResult {
    data object Clear : FieldScanResult()
    data class Sensitive(val reason: SensitiveFieldReason) : FieldScanResult()
    data object Failed : FieldScanResult()
}

/**
 * Raw node metadata read from a platform node. Kept separate from [ScreenFieldFacts] so the
 * extraction logic (including API-level gating for hintText / isAccessibilityDataSensitive)
 * can be exercised on the JVM with a fake source.
 */
internal interface NodeFieldSource {
    val isPassword: Boolean
    val isEditable: Boolean
    val isAccessibilityDataSensitive: Boolean
    val hintText: String?
    val viewIdResourceName: String?
    val className: String?
    val contentDescription: String?
    val inputType: Int
}

/**
 * JVM-testable view of one accessibility node. Production wraps [AccessibilityNodeInfo];
 * tests build small fake trees. Hash-related members only need to be meaningful for the
 * combined safe-tree inspection used by `ScreenState`.
 */
internal interface SafetyNode : NodeFieldSource {
    val packageName: String? get() = null
    val childCount: Int get() = 0
    val isVisibleToUser: Boolean get() = true
    val isClickable: Boolean get() = false
    val isScrollable: Boolean get() = false
    val text: String? get() = null
    fun boundsInScreen(): IntArray = intArrayOf(0, 0, 0, 0)
    fun childAt(index: Int): SafetyNode? = null
    fun recycle() {}
}

/** JVM-testable view of the active-window + keyguard state. */
internal interface ScreenSafetyTree {
    fun isKeyguardLocked(): Boolean
    fun rootInActiveWindow(): SafetyNode?
}

internal class AndroidSafetyNode(
    private val node: AccessibilityNodeInfo,
) : SafetyNode {
    override val isPassword: Boolean get() = node.isPassword
    override val isEditable: Boolean get() = node.isEditable
    override val isAccessibilityDataSensitive: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            node.isAccessibilityDataSensitive
    override val hintText: String?
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) node.hintText?.toString() else null
    override val viewIdResourceName: String? get() = node.viewIdResourceName
    override val className: String? get() = node.className?.toString()
    override val contentDescription: String? get() = node.contentDescription?.toString()
    override val inputType: Int get() = node.inputType
    override val packageName: String? get() = node.packageName?.toString()
    override val childCount: Int get() = node.childCount
    override val isVisibleToUser: Boolean get() = node.isVisibleToUser
    override val isClickable: Boolean get() = node.isClickable
    override val isScrollable: Boolean get() = node.isScrollable
    override val text: String? get() = node.text?.toString()

    override fun boundsInScreen(): IntArray {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        return intArrayOf(rect.left, rect.top, rect.right, rect.bottom)
    }

    override fun childAt(index: Int): SafetyNode? =
        node.getChild(index)?.let(::AndroidSafetyNode)

    override fun recycle() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            @Suppress("DEPRECATION")
            runCatching { node.recycle() }
        }
    }
}

internal class AccessibilityScreenSafetyTree(
    private val svc: RikkaAccessibilityService,
) : ScreenSafetyTree {
    override fun isKeyguardLocked(): Boolean = try {
        (svc.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)?.isKeyguardLocked == true
    } catch (_: Throwable) {
        true // fail closed when lock-screen state cannot be read
    }

    override fun rootInActiveWindow(): SafetyNode? =
        svc.rootInActiveWindow?.let(::AndroidSafetyNode)
}

/**
 * Per-process (or per-test) recent-hit sink. Production uses the singleton held by
 * [ScreenSafetyGuard]; tests can pass a fresh instance to [ScreenSafetyGuard.blockedResult] /
 * [ScreenSafetyGuard.recordBlock] instead of clearing shared global state.
 */
internal class ScreenSafetyHits {
    private val _recentHits = MutableStateFlow<List<ScreenSafetyHit>>(emptyList())
    val recentHits: StateFlow<List<ScreenSafetyHit>> = _recentHits.asStateFlow()

    fun record(hit: ScreenSafetyHit, maxEntries: Int = 20) {
        _recentHits.update { current -> (current + hit).takeLast(maxEntries) }
    }

    fun clear() {
        _recentHits.value = emptyList()
    }
}

internal object ScreenSafetyGuard {

    /**
     * Intentionally NOT in the default protected set: WeChat is used for ordinary everyday
     * automation and is not purely a payment/credential UI. Users who want to protect it can
     * add this package as a custom protected app in Settings -> Accessibility.
     */
    const val WECHAT_PACKAGE = "com.tencent.mm"

    private val DEFAULT_PROTECTED_PACKAGES: Map<String, ProtectedAppCategory> = mapOf(
        // Payment / digital wallets
        "com.eg.android.alipaygphone" to ProtectedAppCategory.PAYMENT,
        "com.unionpay" to ProtectedAppCategory.PAYMENT,
        "com.paypal.android.p2pmobile" to ProtectedAppCategory.PAYMENT,
        "com.google.android.apps.walletnfcrel" to ProtectedAppCategory.PAYMENT,
        "com.google.android.apps.nbu.paisa.user" to ProtectedAppCategory.PAYMENT,
        "com.samsung.android.spay" to ProtectedAppCategory.PAYMENT,
        "com.venmo" to ProtectedAppCategory.PAYMENT,
        "com.squareup.cash" to ProtectedAppCategory.PAYMENT,
        "net.one97.paytm" to ProtectedAppCategory.PAYMENT,

        // Banking
        "com.icbc" to ProtectedAppCategory.BANKING,
        "com.chinamworld.main" to ProtectedAppCategory.BANKING,
        "com.android.bankabc" to ProtectedAppCategory.BANKING,
        "com.chinamworld.bocmbci" to ProtectedAppCategory.BANKING,
        "com.bankcomm.bankcomm" to ProtectedAppCategory.BANKING,
        "cmb.pb" to ProtectedAppCategory.BANKING,
        "com.yitong.mbank.psbc" to ProtectedAppCategory.BANKING,
        "com.chase.sig.android" to ProtectedAppCategory.BANKING,
        "com.wf.wellsfargomobile" to ProtectedAppCategory.BANKING,
        "com.infonow.bofa" to ProtectedAppCategory.BANKING,
        "com.citi.citimobile" to ProtectedAppCategory.BANKING,
        "com.konylabs.capitalone" to ProtectedAppCategory.BANKING,
        "com.revolut.revolut" to ProtectedAppCategory.BANKING,
        "com.monzo.android" to ProtectedAppCategory.BANKING,
        "de.number26.android" to ProtectedAppCategory.BANKING,
        "uk.co.hsbc.hsbcukmobilebanking" to ProtectedAppCategory.BANKING,
        "com.barclays.android.barclaysmobilebanking" to ProtectedAppCategory.BANKING,

        // Password managers
        "com.x8bit.bitwarden" to ProtectedAppCategory.PASSWORD_MANAGER,
        "com.onepassword.android" to ProtectedAppCategory.PASSWORD_MANAGER,
        "com.kunzisoft.keepass.free" to ProtectedAppCategory.PASSWORD_MANAGER,
        "com.android.keepass" to ProtectedAppCategory.PASSWORD_MANAGER,
        "com.lastpass.ilps" to ProtectedAppCategory.PASSWORD_MANAGER,
        "com.dashlane" to ProtectedAppCategory.PASSWORD_MANAGER,
        "com.nordpass.android.app.password_manager" to ProtectedAppCategory.PASSWORD_MANAGER,
        "proton.android.pass" to ProtectedAppCategory.PASSWORD_MANAGER,
        "com.samsung.android.samsungpass" to ProtectedAppCategory.PASSWORD_MANAGER,
        "io.enpass.app" to ProtectedAppCategory.PASSWORD_MANAGER,
        "com.callpod.android_apps.keeper" to ProtectedAppCategory.PASSWORD_MANAGER,

        // Authenticators / 2FA
        "com.google.android.apps.authenticator2" to ProtectedAppCategory.AUTHENTICATOR,
        "com.azure.authenticator" to ProtectedAppCategory.AUTHENTICATOR,
        "com.authy.authy" to ProtectedAppCategory.AUTHENTICATOR,
        "com.beemdevelopment.aegis" to ProtectedAppCategory.AUTHENTICATOR,
        "org.freeotp" to ProtectedAppCategory.AUTHENTICATOR,
        "com.twofasapp" to ProtectedAppCategory.AUTHENTICATOR,
        "com.yubico.yubioath" to ProtectedAppCategory.AUTHENTICATOR,
        "com.okta.android.auth" to ProtectedAppCategory.AUTHENTICATOR,
        "com.duosecurity.duomobile" to ProtectedAppCategory.AUTHENTICATOR,

        // System permission / installer / credential UI
        "com.android.permissioncontroller" to ProtectedAppCategory.SYSTEM_PERMISSION,
        "com.google.android.permissioncontroller" to ProtectedAppCategory.SYSTEM_PERMISSION,
        "com.android.packageinstaller" to ProtectedAppCategory.SYSTEM_PERMISSION,
        "com.google.android.packageinstaller" to ProtectedAppCategory.SYSTEM_PERMISSION,
        "com.lbe.security.miui" to ProtectedAppCategory.SYSTEM_PERMISSION,
        "com.coloros.securitypermission" to ProtectedAppCategory.SYSTEM_PERMISSION,
        "com.oplus.safecenter" to ProtectedAppCategory.SYSTEM_PERMISSION,
        "com.android.credentialmanager" to ProtectedAppCategory.CREDENTIAL,
        "com.google.android.credentialmanager" to ProtectedAppCategory.CREDENTIAL,
    )

    // Long/distinctive package-name keywords catch OEM/custom apps whose package names are
    // unknown to the static list. Short generic words ("pay", "bank", "credential") are NOT
    // matched as arbitrary substrings here; they use segment/suffix boundaries below so
    // ordinary packages such as com.example.payload / embankment / credentialless stay usable.
    private val PACKAGE_KEYWORDS: List<Pair<String, ProtectedAppCategory>> = listOf(
        "permissioncontroller" to ProtectedAppCategory.SYSTEM_PERMISSION,
        "packageinstaller" to ProtectedAppCategory.SYSTEM_PERMISSION,
        "securitypermission" to ProtectedAppCategory.SYSTEM_PERMISSION,
        "credentialmanager" to ProtectedAppCategory.CREDENTIAL,
        "credentialui" to ProtectedAppCategory.CREDENTIAL,
        "keystore" to ProtectedAppCategory.CREDENTIAL,
        "keychain" to ProtectedAppCategory.CREDENTIAL,
        "authenticator" to ProtectedAppCategory.AUTHENTICATOR,
        "twofa" to ProtectedAppCategory.AUTHENTICATOR,
        "freeotp" to ProtectedAppCategory.AUTHENTICATOR,
        "aegis" to ProtectedAppCategory.AUTHENTICATOR,
        "yubico" to ProtectedAppCategory.AUTHENTICATOR,
        "password" to ProtectedAppCategory.PASSWORD_MANAGER,
        "passwd" to ProtectedAppCategory.PASSWORD_MANAGER,
        "passmanager" to ProtectedAppCategory.PASSWORD_MANAGER,
        "1password" to ProtectedAppCategory.PASSWORD_MANAGER,
        "bitwarden" to ProtectedAppCategory.PASSWORD_MANAGER,
        "keepass" to ProtectedAppCategory.PASSWORD_MANAGER,
        "lastpass" to ProtectedAppCategory.PASSWORD_MANAGER,
        "dashlane" to ProtectedAppCategory.PASSWORD_MANAGER,
        "nordpass" to ProtectedAppCategory.PASSWORD_MANAGER,
        "wallet" to ProtectedAppCategory.PAYMENT,
        "payment" to ProtectedAppCategory.PAYMENT,
        "paypal" to ProtectedAppCategory.PAYMENT,
        "alipay" to ProtectedAppCategory.PAYMENT,
        "unionpay" to ProtectedAppCategory.PAYMENT,
        "paytm" to ProtectedAppCategory.PAYMENT,
        "venmo" to ProtectedAppCategory.PAYMENT,
        "cashapp" to ProtectedAppCategory.PAYMENT,
        "banking" to ProtectedAppCategory.BANKING,
        "bankapp" to ProtectedAppCategory.BANKING,
        "bankmobile" to ProtectedAppCategory.BANKING,
    )

    private val EXACT_SEGMENT_CATEGORIES: Map<String, ProtectedAppCategory> = mapOf(
        "pay" to ProtectedAppCategory.PAYMENT,
        "pass" to ProtectedAppCategory.PASSWORD_MANAGER,
        "auth" to ProtectedAppCategory.AUTHENTICATOR,
        "bank" to ProtectedAppCategory.BANKING,
        "credential" to ProtectedAppCategory.CREDENTIAL,
        "credentials" to ProtectedAppCategory.CREDENTIAL,
    )

    // Short generic segment suffixes that still reliably identify finance/credential apps,
    // without matching unrelated words that merely contain the substring (e.g. "compass",
    // "payload", "embankment").
    private val SEGMENT_SUFFIX_CATEGORIES: List<Pair<String, ProtectedAppCategory>> = listOf(
        "bank" to ProtectedAppCategory.BANKING,
        "pay" to ProtectedAppCategory.PAYMENT,
    )

    private val PACKAGE_NAME_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+$")

    private val SENSITIVE_ASCII_TOKENS = setOf(
        "password", "passwd", "passcode", "passphrase", "passkey", "passkeys", "pwd",
        "pin", "pincode", "otp", "totp", "hotp", "2fa", "mfa", "cvv", "cvc", "cvc2",
        "cvv2", "ssn", "iban", "secret", "credential", "credentials", "mnemonic",
        "seed", "sensitive",
    )

    private val SENSITIVE_ASCII_TOKEN_SUBSTRINGS = listOf(
        "password", "passwd", "passcode", "passphrase", "passkey", "credential",
        "authenticator", "privatekey", "secretkey", "apikey", "accesskey",
        "verificationcode", "authcode", "cardnumber", "creditcard", "debitcard",
    )

    private val SENSITIVE_ASCII_PHRASES = listOf(
        "pin code", "one time", "one-time", "verification code", "verify code",
        "security code", "auth code", "authentication code", "access code",
        "card number", "credit card", "debit card", "bank card", "card holder",
        "card verification", "card verification value", "card verification code",
        "expiration date", "expiry date", "date of birth", "recovery phrase",
        "recovery code", "backup code", "seed phrase", "private key", "api key",
        "access key", "secret key", "social security", "national id",
        "account number", "account no", "routing number", "routing no",
        "bank account", "swift code", "two factor", "two-factor",
    )

    // Simplified Chinese, Traditional Chinese, Japanese and Korean sensitive UI labels.
    private val SENSITIVE_LOCALIZED_SUBSTRINGS = listOf(
        // Simplified Chinese
        "密码", "口令", "验证码", "校验码", "安全码", "动态码", "银行卡", "卡号",
        "信用卡", "借记卡", "身份证", "密钥", "私钥", "助记词", "凭据", "凭证",
        "认证码", "证件号", "银行账号", "支付账号",
        // Traditional Chinese
        "密碼", "驗證碼", "校驗碼", "安全碼", "動態碼", "銀行卡", "卡號",
        "信用卡", "借記卡", "身分證", "身份證", "密鑰", "私鑰", "助記詞",
        "憑證", "憑據", "認證碼", "證件號", "銀行帳號", "支付帳號", "簡訊驗證碼",
        // Japanese
        "パスワード", "パスコード", "暗証番号", "暗証番號", "認証コード", "認證コード",
        "確認コード", "セキュリティコード", "ワンタイムパスワード", "カード番号",
        "クレジットカード", "デビットカード", "キャッシュカード", "銀行口座",
        "口座番号", "暗号鍵", "秘密鍵", "シードフレーズ", "リカバリーフレーズ",
        "ニーモニック", "本人確認", "マイナンバー",
        // Korean
        "비밀번호", "비번", "패스워드", "패스코드", "인증번호", "인증 번호",
        "인증코드", "인증 코드", "보안코드", "보안 코드", "카드번호", "카드 번호",
        "신용카드", "체크카드", "계좌번호", "계좌 번호", "주민등록번호",
        "개인키", "비밀키", "비밀 키", "시드 문구", "복구 문구", "일회용 코드",
        "일회용 비밀번호", "잠금번호",
    )

    private val defaultHits = ScreenSafetyHits()
    internal val recentHits: StateFlow<List<ScreenSafetyHit>> get() = defaultHits.recentHits

    fun defaultConfig(): ScreenSafetyConfig = ScreenSafetyConfig()

    internal fun normalizePackageName(raw: String?): String? {
        val normalized = raw?.trim()?.lowercase() ?: return null
        if (normalized.isEmpty() || normalized.length > 255) return null
        if (!PACKAGE_NAME_REGEX.matches(normalized)) return null
        return normalized
    }

    /**
     * Loads the guard config. Any read failure fails closed to protection enabled with the
     * default protected-app list. Cancellation is rethrown as usual.
     */
    suspend fun loadConfig(provider: suspend () -> ScreenSafetyConfig): ScreenSafetyConfig {
        val loaded = try {
            provider()
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            ScreenSafetyConfig(enabled = true)
        }
        return loaded.copy(
            customProtectedPackages = loaded.customProtectedPackages
                .mapNotNull { normalizePackageName(it) }
                .toSet(),
        )
    }

    internal fun protectedAppCategory(
        packageName: String?,
        config: ScreenSafetyConfig = ScreenSafetyConfig(),
    ): ProtectedAppCategory? {
        if (!config.enabled) return null
        val pkg = packageName?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        if (config.customProtectedPackages.mapNotNull { normalizePackageName(it) }.contains(pkg)) {
            return ProtectedAppCategory.CUSTOM
        }
        DEFAULT_PROTECTED_PACKAGES[pkg]?.let { return it }
        val segments = pkg.split('.').filter { it.isNotEmpty() }
        for (segment in segments) {
            EXACT_SEGMENT_CATEGORIES[segment]?.let { return it }
        }
        for ((keyword, category) in PACKAGE_KEYWORDS) {
            if (segments.any { it.contains(keyword) }) return category
        }
        for ((suffix, category) in SEGMENT_SUFFIX_CATEGORIES) {
            if (segments.any { it.length > suffix.length && it.endsWith(suffix) }) return category
        }
        return null
    }

    internal fun isProtectedPackage(
        packageName: String?,
        config: ScreenSafetyConfig = ScreenSafetyConfig(),
    ): Boolean = protectedAppCategory(packageName, config) != null

    internal fun evaluateForeground(
        packageName: String?,
        config: ScreenSafetyConfig,
        toolName: String,
    ): ScreenSafetyVerdict {
        if (!config.enabled) return ScreenSafetyVerdict.Allow
        val pkg = packageName?.trim()?.takeIf { it.isNotEmpty() }
            ?: return ScreenSafetyVerdict.Deny("unknown_foreground", "unknown", null, toolName)
        val category = protectedAppCategory(pkg, config)
            ?: return ScreenSafetyVerdict.Allow
        return ScreenSafetyVerdict.Deny("protected_app", category.wire, pkg, toolName)
    }

    internal fun labelTokens(raw: String): List<String> {
        val split = raw
            .replace(Regex("([a-z0-9])([A-Z])"), "$1 $2")
            .replace(Regex("([A-Z]+)([A-Z][a-z])"), "$1 $2")
            .lowercase()
        return split.split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }
    }

    internal fun isSensitiveLabel(raw: String?): Boolean {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return false
        if (SENSITIVE_LOCALIZED_SUBSTRINGS.any { value.contains(it) }) return true
        val tokens = labelTokens(value)
        if (tokens.any { it in SENSITIVE_ASCII_TOKENS }) return true
        if (tokens.any { token -> SENSITIVE_ASCII_TOKEN_SUBSTRINGS.any { token.contains(it) } }) return true
        val normalized = " " + tokens.joinToString(" ") + " "
        return SENSITIVE_ASCII_PHRASES.any { phrase -> normalized.contains(" $phrase ") }
    }

    internal fun isPasswordInputType(inputType: Int?): Boolean {
        if (inputType == null) return false
        val cls = inputType and InputType.TYPE_MASK_CLASS
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        return when (cls) {
            InputType.TYPE_CLASS_TEXT -> variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }
    }

    private fun isInputClass(className: String?): Boolean {
        val name = className?.lowercase().orEmpty()
        return "edittext" in name ||
            "textinput" in name ||
            "autocompletetextview" in name ||
            "searchautocomplete" in name
    }

    internal fun sensitiveFieldReason(facts: ScreenFieldFacts): SensitiveFieldReason? {
        if (facts.isPassword) return SensitiveFieldReason.PASSWORD_FIELD
        if (isPasswordInputType(facts.inputType)) return SensitiveFieldReason.PASSWORD_FIELD
        if (facts.isAccessibilityDataSensitive) return SensitiveFieldReason.SENSITIVE_NODE
        if (facts.isEditable || isInputClass(facts.className)) {
            if (isSensitiveLabel(facts.hint) ||
                isSensitiveLabel(facts.viewId) ||
                isSensitiveLabel(facts.contentDescription)
            ) {
                return SensitiveFieldReason.SENSITIVE_HINT
            }
        }
        return null
    }

    internal fun evaluateField(
        packageName: String?,
        facts: ScreenFieldFacts,
        config: ScreenSafetyConfig,
        toolName: String,
    ): ScreenSafetyVerdict {
        if (!config.enabled) return ScreenSafetyVerdict.Allow
        val reason = sensitiveFieldReason(facts) ?: return ScreenSafetyVerdict.Allow
        return ScreenSafetyVerdict.Deny(
            reason = "protected_field",
            category = reason.wire,
            packageName = packageName?.trim()?.takeIf { it.isNotEmpty() },
            toolName = toolName,
        )
    }

    internal fun evaluateEditorInfo(
        packageName: String?,
        fieldHint: String?,
        inputType: Int?,
        isPassword: Boolean,
        config: ScreenSafetyConfig,
        toolName: String,
    ): ScreenSafetyVerdict {
        if (!config.enabled) return ScreenSafetyVerdict.Allow
        val foreground = evaluateForeground(packageName, config, toolName)
        if (foreground is ScreenSafetyVerdict.Deny) return foreground
        return evaluateField(
            packageName = packageName,
            facts = ScreenFieldFacts(
                isPassword = isPassword,
                isEditable = true,
                hint = fieldHint,
                inputType = inputType,
            ),
            config = config,
            toolName = toolName,
        )
    }

    /**
     * Maps node metadata from a [NodeFieldSource] to guard facts.
     *
     * Platform API gating lives in the adapter ([AndroidSafetyNode]): hintText is guarded for
     * API 26+ and isAccessibilityDataSensitive for API 34+. Do NOT gate on
     * Build.VERSION.SDK_INT here: it is 0 in JVM unit tests, which would erase hint/sensitive
     * facts from fake nodes and let scans silently miss sensitive fields.
     */
    internal fun screenFieldFactsOf(source: NodeFieldSource): ScreenFieldFacts = ScreenFieldFacts(
        isPassword = source.isPassword,
        isEditable = source.isEditable,
        isAccessibilityDataSensitive = source.isAccessibilityDataSensitive,
        hint = source.hintText,
        viewId = source.viewIdResourceName,
        className = source.className,
        contentDescription = source.contentDescription,
        inputType = source.inputType,
    )

    /**
     * Pure API-level gating variant kept for explicit platform-level regression tests and
     * edge evaluation (sdk 25/26/33/34). Production adapters apply the same guards when
     * reading real AccessibilityNodeInfo properties.
     */
    internal fun screenFieldFactsOf(
        source: NodeFieldSource,
        sdkInt: Int,
    ): ScreenFieldFacts {
        val hint = if (sdkInt >= Build.VERSION_CODES.O) source.hintText else null
        val sensitiveNode = sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            source.isAccessibilityDataSensitive
        return ScreenFieldFacts(
            isPassword = source.isPassword,
            isEditable = source.isEditable,
            isAccessibilityDataSensitive = sensitiveNode,
            hint = hint,
            viewId = source.viewIdResourceName,
            className = source.className,
            contentDescription = source.contentDescription,
            inputType = source.inputType,
        )
    }

    internal fun nodeFieldFacts(node: AccessibilityNodeInfo): ScreenFieldFacts =
        screenFieldFactsOf(AndroidSafetyNode(node))

    internal fun nodeFieldFacts(source: NodeFieldSource): ScreenFieldFacts =
        screenFieldFactsOf(source)

    /**
     * Depth-first preorder walk with the same depth cap and recycling discipline as the
     * service's `traverseTree`. [visit] returns true to stop touching the remaining tree.
     * Every visited non-root node is recycled (once) even when [visit] or a getter throws;
     * queued unvisited nodes are drained and recycled in `finally`.
     */
    internal fun walkSafetyTree(
        root: SafetyNode,
        maxDepth: Int = 60,
        visit: (SafetyNode, Int) -> Boolean,
    ) {
        val stack = ArrayDeque<Pair<SafetyNode, Int>>()
        stack.addLast(root to 0)
        try {
            while (stack.isNotEmpty()) {
                val (node, depth) = stack.removeLast()
                var stop = false
                try {
                    stop = visit(node, depth)
                    if (!stop && depth < maxDepth) {
                        val count = node.childCount
                        for (i in count - 1 downTo 0) {
                            val child = node.childAt(i) ?: continue
                            stack.addLast(child to depth + 1)
                        }
                    }
                } finally {
                    if (node !== root) runCatching { node.recycle() }
                }
                if (stop) break
            }
        } finally {
            while (stack.isNotEmpty()) {
                val (node, _) = stack.removeLast()
                if (node !== root) runCatching { node.recycle() }
            }
        }
    }

    internal fun scanSensitiveFields(
        root: SafetyNode,
        factsOf: (SafetyNode) -> ScreenFieldFacts = { screenFieldFactsOf(it) },
    ): FieldScanResult {
        var found: SensitiveFieldReason? = null
        return try {
            walkSafetyTree(root) { node, _ ->
                val reason = sensitiveFieldReason(factsOf(node))
                if (reason != null) {
                    found = reason
                    true
                } else {
                    false
                }
            }
            found?.let { FieldScanResult.Sensitive(it) } ?: FieldScanResult.Clear
        } catch (_: Throwable) {
            FieldScanResult.Failed
        }
    }

    internal fun scanSensitiveFields(
        @Suppress("UNUSED_PARAMETER") svc: RikkaAccessibilityService,
        root: AccessibilityNodeInfo,
    ): FieldScanResult = scanSensitiveFields(AndroidSafetyNode(root))

    internal fun sensitiveNodeVerdict(
        packageName: String?,
        node: SafetyNode,
        toolName: String,
        config: ScreenSafetyConfig,
    ): ScreenSafetyVerdict.Deny? {
        if (!config.enabled) return null
        val reason = try {
            sensitiveFieldReason(screenFieldFactsOf(node))
        } catch (_: Throwable) {
            return ScreenSafetyVerdict.Deny(
                reason = "safety_check_failed",
                category = "guard_error",
                packageName = packageName?.takeIf { it.isNotBlank() },
                toolName = toolName,
            )
        } ?: return null
        return ScreenSafetyVerdict.Deny(
            reason = "protected_field",
            category = reason.wire,
            packageName = packageName?.takeIf { it.isNotBlank() },
            toolName = toolName,
        )
    }

    internal fun sensitiveNodeVerdict(
        packageName: String?,
        node: AccessibilityNodeInfo,
        toolName: String,
        config: ScreenSafetyConfig,
    ): ScreenSafetyVerdict.Deny? =
        sensitiveNodeVerdict(packageName, AndroidSafetyNode(node), toolName, config)

    internal fun evaluateRoot(
        tree: ScreenSafetyTree,
        root: SafetyNode,
        toolName: String,
        config: ScreenSafetyConfig,
    ): ScreenSafetyVerdict {
        if (!config.enabled) return ScreenSafetyVerdict.Allow
        val locked = try {
            tree.isKeyguardLocked()
        } catch (_: Throwable) {
            true
        }
        if (locked) {
            return ScreenSafetyVerdict.Deny("keyguard_locked", "system_auth", null, toolName)
        }
        val pkg = try {
            root.packageName
        } catch (_: Throwable) {
            return ScreenSafetyVerdict.Deny("safety_check_failed", "guard_error", null, toolName)
        }
        val foreground = evaluateForeground(pkg, config, toolName)
        if (foreground is ScreenSafetyVerdict.Deny) return foreground
        return when (val scan = scanSensitiveFields(root)) {
            FieldScanResult.Clear -> ScreenSafetyVerdict.Allow
            is FieldScanResult.Sensitive -> ScreenSafetyVerdict.Deny(
                reason = "protected_field",
                category = scan.reason.wire,
                packageName = pkg?.takeIf { it.isNotBlank() },
                toolName = toolName,
            )
            FieldScanResult.Failed -> ScreenSafetyVerdict.Deny(
                reason = "safety_check_failed",
                category = "guard_error",
                packageName = pkg?.takeIf { it.isNotBlank() },
                toolName = toolName,
            )
        }
    }

    internal fun evaluateRoot(
        svc: RikkaAccessibilityService,
        root: AccessibilityNodeInfo,
        toolName: String,
        config: ScreenSafetyConfig,
    ): ScreenSafetyVerdict = evaluateRoot(
        tree = AccessibilityScreenSafetyTree(svc),
        root = AndroidSafetyNode(root),
        toolName = toolName,
        config = config,
    )

    internal fun evaluateActiveScreen(
        tree: ScreenSafetyTree,
        toolName: String,
        config: ScreenSafetyConfig,
    ): ScreenSafetyVerdict {
        if (!config.enabled) return ScreenSafetyVerdict.Allow
        val locked = try {
            tree.isKeyguardLocked()
        } catch (_: Throwable) {
            true
        }
        if (locked) {
            return ScreenSafetyVerdict.Deny("keyguard_locked", "system_auth", null, toolName)
        }
        val root = try {
            tree.rootInActiveWindow()
        } catch (_: Throwable) {
            return ScreenSafetyVerdict.Deny("safety_check_failed", "guard_error", null, toolName)
        } ?: return ScreenSafetyVerdict.Deny("unknown_foreground", "unknown", null, toolName)
        return evaluateRoot(tree, root, toolName, config)
    }

    internal fun evaluateActiveScreen(
        svc: RikkaAccessibilityService,
        toolName: String,
        config: ScreenSafetyConfig,
    ): ScreenSafetyVerdict = evaluateActiveScreen(
        tree = AccessibilityScreenSafetyTree(svc),
        toolName = toolName,
        config = config,
    )

    /** True when it is safe to hash/read the active node tree for change detection. */
    internal fun isTreeReadSafe(tree: ScreenSafetyTree, config: ScreenSafetyConfig): Boolean {
        if (!config.enabled) return true
        return evaluateActiveScreen(tree, "tree", config) is ScreenSafetyVerdict.Allow
    }

    internal fun isTreeReadSafe(svc: RikkaAccessibilityService, config: ScreenSafetyConfig): Boolean =
        isTreeReadSafe(AccessibilityScreenSafetyTree(svc), config)

    /**
     * Keyboard tools can run without the accessibility service. When the service is live,
     * re-check its active screen too; otherwise fall back to the IME editor-info preflight.
     */
    internal fun evaluateRunningAccessibilityScreen(
        toolName: String,
        config: ScreenSafetyConfig,
        treeProvider: () -> ScreenSafetyTree? = {
            AccessibilityServiceHandle.activeService()?.let(::AccessibilityScreenSafetyTree)
        },
    ): ScreenSafetyVerdict {
        if (!config.enabled) return ScreenSafetyVerdict.Allow
        val tree = try {
            treeProvider()
        } catch (_: Throwable) {
            return ScreenSafetyVerdict.Deny("safety_check_failed", "guard_error", null, toolName)
        } ?: return ScreenSafetyVerdict.Allow
        return evaluateActiveScreen(tree, toolName, config)
    }

    private fun detailMessage(verdict: ScreenSafetyVerdict.Deny): String = when (verdict.reason) {
        "protected_app" -> buildString {
            append("Screen automation is paused because the foreground app is protected for safety")
            verdict.category?.let { append(" (").append(it).append(")") }
            append(".")
        }
        "protected_field" ->
            "Screen automation is paused because a sensitive input field was detected. Its text and node details were not read."
        "unknown_foreground" ->
            "Screen automation is paused because the foreground app could not be identified safely."
        "safety_check_failed" ->
            "Screen automation is paused because the screen safety check could not complete."
        "keyguard_locked" ->
            "Screen automation is paused while the lock screen is active."
        else -> "Screen automation is paused by the screen safety guard."
    }

    private const val SAFETY_RECOVERY =
        "Ask the user to take over this step or switch to a nonsensitive app; do not try to bypass. " +
            "The user can manage protected apps or turn screen protection off in Settings -> Accessibility."

    internal fun blockedEnvelope(verdict: ScreenSafetyVerdict.Deny): JsonObject = buildJsonObject {
        put("error", "screen_safety_blocked")
        put("reason", verdict.reason)
        // Preserved through appendHumanErrorToToolResult (which consumes the standard "reason" key).
        put("safety_reason", verdict.reason)
        verdict.category?.let { put("category", it) }
        verdict.packageName?.takeIf { it.isNotBlank() }?.let { put("package", it) }
        put("paused", true)
        put("requires_user_action", true)
        put("detail", detailMessage(verdict))
        put("recovery", SAFETY_RECOVERY)
    }

    internal fun recordBlock(
        toolName: String,
        verdict: ScreenSafetyVerdict.Deny,
        nowMs: Long = System.currentTimeMillis(),
        hits: ScreenSafetyHits = defaultHits,
    ) {
        hits.record(
            ScreenSafetyHit(
                timestampMs = nowMs,
                toolName = toolName,
                reason = verdict.reason,
                category = verdict.category,
                packageName = verdict.packageName?.takeIf { it.isNotBlank() },
            )
        )
    }

    /**
     * Records a structured block, appends a content-free action-log entry, and returns the
     * refusal envelope. Never copies screen text, hints, view ids, or node payloads.
     */
    internal fun blockedResult(
        svc: RikkaAccessibilityService?,
        toolName: String,
        verdict: ScreenSafetyVerdict.Deny,
        hits: ScreenSafetyHits = defaultHits,
    ): JsonObject {
        recordBlock(toolName, verdict, hits = hits)
        try {
            svc?.appendLog(
                ActionLogEntry(
                    type = toolName,
                    paramsSummary = "blocked_by_screen_safety reason=${verdict.reason}" +
                        (verdict.category?.let { " category=$it" } ?: ""),
                    success = false,
                    timestampMs = System.currentTimeMillis(),
                )
            )
        } catch (_: Throwable) {
            // Logging must never turn a safety refusal into a failure/open path.
        }
        return blockedEnvelope(verdict)
    }
}
