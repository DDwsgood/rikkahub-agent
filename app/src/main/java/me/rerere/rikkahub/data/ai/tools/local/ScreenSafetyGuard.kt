package me.rerere.rikkahub.data.ai.tools.local

import android.app.KeyguardManager
import android.content.Context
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
    AUTOFILL_SENSITIVE("autofill_sensitive"),
    SENSITIVE_HINT("sensitive_hint"),
}

/**
 * Metadata-only facts about an accessibility node or focused editor. Deliberately excludes
 * node text: the guard evaluates safety without copying screen content into its state,
 * logs, or error envelopes.
 */
internal data class ScreenFieldFacts(
    val isPassword: Boolean = false,
    val isEditable: Boolean = false,
    val isAccessibilityDataSensitive: Boolean = false,
    val hint: String? = null,
    val viewId: String? = null,
    val className: String? = null,
    val contentDescription: String? = null,
    val autofillHints: List<String> = emptyList(),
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

        // Banking
        "com.icbc" to ProtectedAppCategory.BANKING,
        "com.chinamworld.main" to ProtectedAppCategory.BANKING,
        "com.android.bankabc" to ProtectedAppCategory.BANKING,
        "com.chinamworld.bocmbci" to ProtectedAppCategory.BANKING,
        "com.bankcomm.bankcomm" to ProtectedAppCategory.BANKING,
        "cmb.pb" to ProtectedAppCategory.BANKING,
        "com.yitong.mbank.psbc" to ProtectedAppCategory.BANKING,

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

        // Authenticators / 2FA
        "com.google.android.apps.authenticator2" to ProtectedAppCategory.AUTHENTICATOR,
        "com.azure.authenticator" to ProtectedAppCategory.AUTHENTICATOR,
        "com.authy.authy" to ProtectedAppCategory.AUTHENTICATOR,
        "com.beemdevelopment.aegis" to ProtectedAppCategory.AUTHENTICATOR,
        "org.freeotp" to ProtectedAppCategory.AUTHENTICATOR,
        "com.twofasapp" to ProtectedAppCategory.AUTHENTICATOR,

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

    // Package-name keywords catch OEM/custom banking/payment/password-manager apps whose
    // package names are unknown to the static list.
    private val PACKAGE_KEYWORDS: List<Pair<String, ProtectedAppCategory>> = listOf(
        "permissioncontroller" to ProtectedAppCategory.SYSTEM_PERMISSION,
        "packageinstaller" to ProtectedAppCategory.SYSTEM_PERMISSION,
        "securitypermission" to ProtectedAppCategory.SYSTEM_PERMISSION,
        "credentialmanager" to ProtectedAppCategory.CREDENTIAL,
        "credential" to ProtectedAppCategory.CREDENTIAL,
        "keystore" to ProtectedAppCategory.CREDENTIAL,
        "keychain" to ProtectedAppCategory.CREDENTIAL,
        "authenticator" to ProtectedAppCategory.AUTHENTICATOR,
        "twofa" to ProtectedAppCategory.AUTHENTICATOR,
        "freeotp" to ProtectedAppCategory.AUTHENTICATOR,
        "aegis" to ProtectedAppCategory.AUTHENTICATOR,
        "password" to ProtectedAppCategory.PASSWORD_MANAGER,
        "passwd" to ProtectedAppCategory.PASSWORD_MANAGER,
        "passmanager" to ProtectedAppCategory.PASSWORD_MANAGER,
        "1password" to ProtectedAppCategory.PASSWORD_MANAGER,
        "bitwarden" to ProtectedAppCategory.PASSWORD_MANAGER,
        "keepass" to ProtectedAppCategory.PASSWORD_MANAGER,
        "lastpass" to ProtectedAppCategory.PASSWORD_MANAGER,
        "dashlane" to ProtectedAppCategory.PASSWORD_MANAGER,
        "nordpass" to ProtectedAppCategory.PASSWORD_MANAGER,
        "bank" to ProtectedAppCategory.BANKING,
        "wallet" to ProtectedAppCategory.PAYMENT,
        "payment" to ProtectedAppCategory.PAYMENT,
        "paypal" to ProtectedAppCategory.PAYMENT,
        "alipay" to ProtectedAppCategory.PAYMENT,
        "unionpay" to ProtectedAppCategory.PAYMENT,
        "pay" to ProtectedAppCategory.PAYMENT,
    )

    private val EXACT_SEGMENT_CATEGORIES: Map<String, ProtectedAppCategory> = mapOf(
        "pay" to ProtectedAppCategory.PAYMENT,
        "pass" to ProtectedAppCategory.PASSWORD_MANAGER,
        "auth" to ProtectedAppCategory.AUTHENTICATOR,
    )

    private val PACKAGE_NAME_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+$")

    private val SENSITIVE_ASCII_TOKENS = setOf(
        "password", "passwd", "passcode", "passphrase", "pwd", "pin",
        "otp", "totp", "hotp", "cvv", "cvc", "cvc2",
        "secret", "credential", "credentials", "mnemonic", "seed", "sensitive",
    )

    private val SENSITIVE_ASCII_TOKEN_SUBSTRINGS = listOf(
        "password", "passwd", "passcode", "passphrase", "credential",
        "authenticator", "privatekey", "secretkey", "apikey", "accesskey",
    )

    private val SENSITIVE_ASCII_PHRASES = listOf(
        "pin code", "one time", "one-time", "verification code", "verify code",
        "security code", "auth code", "authentication code", "access code",
        "card number", "credit card", "debit card", "bank card", "card holder",
        "expiration date", "expiry date", "recovery phrase", "seed phrase",
        "private key", "api key", "access key", "secret key", "social security",
        "national id", "account number", "routing number",
    )

    private val SENSITIVE_CJK_SUBSTRINGS = listOf(
        "密码", "口令", "验证码", "校验码", "安全码", "动态码", "银行卡", "卡号",
        "信用卡", "借记卡", "身份证", "密钥", "私钥", "助记词", "凭据",
    )

    private val _recentHits = MutableStateFlow<List<ScreenSafetyHit>>(emptyList())
    internal val recentHits: StateFlow<List<ScreenSafetyHit>> = _recentHits.asStateFlow()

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
        for ((keyword, category) in PACKAGE_KEYWORDS) {
            if (pkg.contains(keyword) || segments.any { it.contains(keyword) }) return category
        }
        for (segment in segments) {
            EXACT_SEGMENT_CATEGORIES[segment]?.let { return it }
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
        if (SENSITIVE_CJK_SUBSTRINGS.any { value.contains(it) }) return true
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
        if (facts.autofillHints.any { isSensitiveLabel(it) }) {
            return SensitiveFieldReason.AUTOFILL_SENSITIVE
        }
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
        val field = evaluateField(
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
        return field
    }

    internal fun nodeFieldFacts(node: AccessibilityNodeInfo): ScreenFieldFacts {
        val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            node.hintText?.toString()
        } else null
        val sensitiveNode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            node.isAccessibilityDataSensitive
        } else false
        return ScreenFieldFacts(
            isPassword = node.isPassword,
            isEditable = node.isEditable,
            isAccessibilityDataSensitive = sensitiveNode,
            hint = hint,
            viewId = node.viewIdResourceName,
            className = node.className?.toString(),
            contentDescription = node.contentDescription?.toString(),
            inputType = node.inputType,
        )
    }

    internal fun scanSensitiveFields(
        svc: RikkaAccessibilityService,
        root: AccessibilityNodeInfo,
    ): FieldScanResult {
        var found: SensitiveFieldReason? = null
        return try {
            svc.traverseTree(
                root = root,
                filter = { node, _ ->
                    val reason = sensitiveFieldReason(nodeFieldFacts(node))
                    if (reason != null) found = reason
                    reason != null
                },
                cap = 1,
                emit = { _, _, _ -> },
                recycle = true,
            )
            found?.let { FieldScanResult.Sensitive(it) } ?: FieldScanResult.Clear
        } catch (_: Throwable) {
            FieldScanResult.Failed
        }
    }

    internal fun sensitiveNodeVerdict(
        packageName: String?,
        node: AccessibilityNodeInfo,
        toolName: String,
        config: ScreenSafetyConfig,
    ): ScreenSafetyVerdict.Deny? {
        if (!config.enabled) return null
        val reason = try {
            sensitiveFieldReason(nodeFieldFacts(node))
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

    private fun isKeyguardLocked(svc: RikkaAccessibilityService): Boolean = try {
        (svc.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)?.isKeyguardLocked == true
    } catch (_: Throwable) {
        true // fail closed when lock-screen state cannot be read
    }

    internal fun evaluateRoot(
        svc: RikkaAccessibilityService,
        root: AccessibilityNodeInfo,
        toolName: String,
        config: ScreenSafetyConfig,
    ): ScreenSafetyVerdict {
        if (!config.enabled) return ScreenSafetyVerdict.Allow
        if (isKeyguardLocked(svc)) {
            return ScreenSafetyVerdict.Deny("keyguard_locked", "system_auth", null, toolName)
        }
        val pkg = try {
            root.packageName?.toString()
        } catch (_: Throwable) {
            return ScreenSafetyVerdict.Deny("safety_check_failed", "guard_error", null, toolName)
        }
        val foreground = evaluateForeground(pkg, config, toolName)
        if (foreground is ScreenSafetyVerdict.Deny) return foreground
        return when (val scan = scanSensitiveFields(svc, root)) {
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

    internal fun evaluateActiveScreen(
        svc: RikkaAccessibilityService,
        toolName: String,
        config: ScreenSafetyConfig,
    ): ScreenSafetyVerdict {
        if (!config.enabled) return ScreenSafetyVerdict.Allow
        if (isKeyguardLocked(svc)) {
            return ScreenSafetyVerdict.Deny("keyguard_locked", "system_auth", null, toolName)
        }
        val root = try {
            svc.rootInActiveWindow
        } catch (_: Throwable) {
            return ScreenSafetyVerdict.Deny("safety_check_failed", "guard_error", null, toolName)
        } ?: return ScreenSafetyVerdict.Deny("unknown_foreground", "unknown", null, toolName)
        return evaluateRoot(svc, root, toolName, config)
    }

    /** True when it is safe to hash/read the active node tree for change detection. */
    internal fun isTreeReadSafe(svc: RikkaAccessibilityService, config: ScreenSafetyConfig): Boolean {
        if (!config.enabled) return true
        if (isKeyguardLocked(svc)) return false
        val root = try {
            svc.rootInActiveWindow
        } catch (_: Throwable) {
            return false
        } ?: return false
        val pkg = try {
            root.packageName?.toString()
        } catch (_: Throwable) {
            return false
        }
        if (evaluateForeground(pkg, config, "tree") is ScreenSafetyVerdict.Deny) return false
        return when (scanSensitiveFields(svc, root)) {
            FieldScanResult.Clear -> true
            else -> false
        }
    }

    /**
     * Keyboard tools can run without the accessibility service. When the service is live,
     * re-check its active screen too; otherwise fall back to the IME editor-info preflight.
     */
    internal fun evaluateRunningAccessibilityScreen(
        toolName: String,
        config: ScreenSafetyConfig,
    ): ScreenSafetyVerdict {
        if (!config.enabled) return ScreenSafetyVerdict.Allow
        val svc = RikkaAccessibilityService.instance ?: return ScreenSafetyVerdict.Allow
        return evaluateActiveScreen(svc, toolName, config)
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
    ) {
        _recentHits.update { current ->
            (current + ScreenSafetyHit(
                timestampMs = nowMs,
                toolName = toolName,
                reason = verdict.reason,
                category = verdict.category,
                packageName = verdict.packageName?.takeIf { it.isNotBlank() },
            )).takeLast(20)
        }
    }

    /**
     * Records a structured block, appends a content-free action-log entry, and returns the
     * refusal envelope. Never copies screen text, hints, view ids, or node payloads.
     */
    internal fun blockedResult(
        svc: RikkaAccessibilityService?,
        toolName: String,
        verdict: ScreenSafetyVerdict.Deny,
    ): JsonObject {
        recordBlock(toolName, verdict)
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

    internal fun clearRecentHitsForTests() {
        _recentHits.value = emptyList()
    }
}
