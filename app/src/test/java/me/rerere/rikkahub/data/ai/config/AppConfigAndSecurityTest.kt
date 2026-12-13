package me.rerere.rikkahub.data.ai.config

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.browser.shouldBlockBrowserNavigation
import me.rerere.rikkahub.data.ai.RequestLoggingInterceptor
import me.rerere.rikkahub.data.ai.tools.local.resolveBrowserSelector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class AppConfigAndSecurityTest {

    @Test
    fun `containsForbiddenAuthKey rejects tool authorization attempts`() {
        assertNotNull(containsForbiddenAuthKey(buildJsonObject { put("yolo", true) }))
        assertNotNull(containsForbiddenAuthKey(buildJsonObject { put("permission_mode", "full") }))
        assertNotNull(
            containsForbiddenAuthKey(
                buildJsonObject {
                    put("nested", buildJsonObject { put("always_allow", true) })
                }
            )
        )
        assertNull(
            containsForbiddenAuthKey(
                buildJsonObject {
                    put("appearance", buildJsonObject { put("color_mode", "DARK") })
                }
            )
        )
    }

    @Test
    fun `AppConfigApprovalRenderer redacts secrets including S3 access_key_id`() {
        val rendered = AppConfigApprovalRenderer.render(
            "app_config_patch",
            buildJsonObject {
                put("network", buildJsonObject {
                    put("proxy_url", "http://127.0.0.1:7890")
                    put("proxy_password", "super-secret-pw")
                })
                put("backup", buildJsonObject {
                    put("s3", buildJsonObject {
                        put("access_key_id", "AKIAIOSFODNN7EXAMPLE")
                        put("secret_access_key", "wJalrXUtnFEMI/K7MDENG")
                    })
                })
                put("api_key", "sk-123456")
            }
        )
        assertNotNull(rendered)
        assertFalse(rendered!!.contains("super-secret-pw"))
        assertFalse(rendered.contains("sk-123456"))
        assertFalse(rendered.contains("AKIAIOSFODNN7EXAMPLE"))
        assertFalse(rendered.contains("wJalrXUtnFEMI"))
        assertTrue(rendered.contains("***"))
        assertTrue(rendered.contains("http://127.0.0.1:7890"))
    }

    @Test
    fun `AppConfigSession matches setup conversation strictly by stable id`() {
        assertTrue(AppConfigSession.isSetupConversation(AppConfigSession.SETUP_CONVERSATION_ID))
        assertFalse(AppConfigSession.isSetupConversation(Uuid.random()))
    }

    @Test
    fun `AppConfig mutators require per-call confirmation and exclude mcp_control`() {
        assertFalse(me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.allowsAlwaysAllow("app_config_patch"))
        assertFalse(me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.allowsAlwaysAllow("app_assistant_upsert"))
        assertFalse(me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.allowsAlwaysAllow("app_assistant_delete"))
        assertFalse(me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.allowsAlwaysAllow("app_provider_update"))
        assertTrue(me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.requiresApproval("app_quick_message_manage"))
    }

    @Test
    fun `BrowserNavigationPolicy blocks non-web schemes and file hijacking`() {
        assertFalse(shouldBlockBrowserNavigation("https", "https://example.com"))
        assertFalse(shouldBlockBrowserNavigation("http", "https://example.com"))
        assertTrue(shouldBlockBrowserNavigation("zhihu", "https://www.zhihu.com"))
        assertTrue(shouldBlockBrowserNavigation("weibo", "https://m.weibo.cn"))
        assertTrue(shouldBlockBrowserNavigation("intent", "https://example.com"))
        assertTrue(shouldBlockBrowserNavigation("file", "https://example.com"))
        assertFalse(shouldBlockBrowserNavigation("file", "file:///android_asset/card.html"))
    }

    @Test
    fun `resolveBrowserSelector maps snapshot handles and preserves CSS selectors`() {
        assertEquals("""[data-rikka-uid="e12"]""", resolveBrowserSelector("@e12"))
        assertEquals("""[data-rikka-uid="e3"]""", resolveBrowserSelector("e3"))
        assertEquals("#login-btn", resolveBrowserSelector("#login-btn"))
    }

    @Test
    fun `RequestLoggingInterceptor redacts API keys and auth headers`() {
        assertTrue(RequestLoggingInterceptor.isSensitiveHeader("Authorization"))
        assertTrue(RequestLoggingInterceptor.isSensitiveHeader("Proxy-Authorization"))
        assertTrue(RequestLoggingInterceptor.isSensitiveHeader("x-api-key"))
        assertTrue(RequestLoggingInterceptor.isSensitiveHeader("X-Goog-Api-Key"))
        assertTrue(RequestLoggingInterceptor.isSensitiveHeader("Cookie"))
        assertFalse(RequestLoggingInterceptor.isSensitiveHeader("Content-Type"))
        assertFalse(RequestLoggingInterceptor.isSensitiveHeader("User-Agent"))
    }
}
