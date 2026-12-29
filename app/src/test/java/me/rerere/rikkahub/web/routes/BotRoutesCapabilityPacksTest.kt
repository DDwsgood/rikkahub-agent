package me.rerere.rikkahub.web.routes

import me.rerere.rikkahub.data.bot.CapabilityPack
import me.rerere.rikkahub.data.bot.CapabilityPackCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BotRoutesCapabilityPacksTest {
    @Test
    fun `workspace capability pack exposes authoritative catalog tools`() {
        val tools = toolsForPack(CapabilityPack.WORKSPACE)
        assertEquals(
            CapabilityPackCatalog.workerToolsForPack(CapabilityPack.WORKSPACE),
            tools,
        )
        assertTrue("WORKSPACE must not be empty", tools.isNotEmpty())
        assertTrue("workspace_shell" in tools)
        assertTrue("workspace_read_file" in tools)
        assertTrue("run_js" !in tools)
    }

    @Test
    fun `capability packs response maps every pack with sorted tools and enabled flags`() {
        val enabled = setOf(CapabilityPack.PHONE_DAILY, CapabilityPack.PRIVACY_EXTERNAL)
        val response = buildWebCapabilityPacksResponse(enabled)

        // Every enum entry is serialized in declaration order.
        assertEquals(CapabilityPack.entries.map { it.wire }, response.packs.map { it.wire })
        assertEquals(
            enabled.map { it.wire }.sorted(),
            response.enabled,
        )
        assertEquals(
            CapabilityPackCatalog.BASELINE_WEB_READ_TOOLS.sorted(),
            response.baselineTools,
        )

        val byWire = response.packs.associateBy { it.wire }
        for (pack in CapabilityPack.entries) {
            val dto = byWire.getValue(pack.wire)
            assertEquals(pack.name, dto.name)
            assertEquals(pack in CapabilityPack.HIGH_RISK, dto.highRisk)
            assertEquals(pack in enabled, dto.enabled)
            assertEquals("tools for ${pack.wire} must be sorted", dto.tools.sorted(), dto.tools)
            assertTrue("tools for ${pack.wire} must not be empty", dto.tools.isNotEmpty())
        }

        val phoneDaily = byWire.getValue(CapabilityPack.PHONE_DAILY.wire)
        assertTrue("post_notification" in phoneDaily.tools)
        assertTrue("run_js" !in phoneDaily.tools)
        assertFalse("PHONE_DAILY is not high risk", phoneDaily.highRisk)

        val workspace = byWire.getValue(CapabilityPack.WORKSPACE.wire)
        assertFalse("WORKSPACE was not enabled", workspace.enabled)

        val privacy = byWire.getValue(CapabilityPack.PRIVACY_EXTERNAL.wire)
        assertTrue("PRIVACY_EXTERNAL is high risk", privacy.highRisk)
        assertTrue("PRIVACY_EXTERNAL was enabled", privacy.enabled)
    }
}
