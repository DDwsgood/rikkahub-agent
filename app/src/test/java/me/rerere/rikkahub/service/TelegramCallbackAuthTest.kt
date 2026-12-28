package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.telegram.TELEGRAM_CONFIG_TOOL_NAMES
import me.rerere.rikkahub.data.telegram.TelegramApprovalScopeChoice
import me.rerere.rikkahub.data.telegram.TelegramBotConfig
import me.rerere.rikkahub.data.telegram.TelegramChatType
import me.rerere.rikkahub.data.telegram.isTelegramActorAuthorized
import me.rerere.rikkahub.data.telegram.isTelegramApprovalScopeAllowed
import me.rerere.rikkahub.data.telegram.isTelegramConfigTool
import me.rerere.rikkahub.data.telegram.isTelegramToolApprovalAllowed
import me.rerere.rikkahub.data.telegram.shouldDeleteTelegramMappingOnWhitelistChange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * P1-08 callback/approval authorization policy:
 *  - callback senders must be whitelisted (group chat id alone is not enough)
 *  - conversation/Always grants and Telegram config-tool approvals are private-chat only
 *  - global escalation capability grants are private-chat only
 *  - group approval keyboards omit conversation/Always buttons
 */
class TelegramCallbackAuthTest {

    private val token = "123456789:TEST_TOKEN_abcdef123456"

    private data class ScopeCase(
        val chatType: TelegramChatType,
        val scope: TelegramApprovalScopeChoice,
        val expected: Boolean,
    )

    @Test
    fun `approval scope policy allows standing grants only in private chats`() {
        val cases = listOf(
            ScopeCase(TelegramChatType.PRIVATE, TelegramApprovalScopeChoice.ONCE, true),
            ScopeCase(TelegramChatType.PRIVATE, TelegramApprovalScopeChoice.DENY, true),
            ScopeCase(TelegramChatType.PRIVATE, TelegramApprovalScopeChoice.CONVERSATION, true),
            ScopeCase(TelegramChatType.PRIVATE, TelegramApprovalScopeChoice.ALWAYS, true),
            ScopeCase(TelegramChatType.GROUP, TelegramApprovalScopeChoice.ONCE, true),
            ScopeCase(TelegramChatType.GROUP, TelegramApprovalScopeChoice.DENY, true),
            ScopeCase(TelegramChatType.GROUP, TelegramApprovalScopeChoice.CONVERSATION, false),
            ScopeCase(TelegramChatType.GROUP, TelegramApprovalScopeChoice.ALWAYS, false),
            ScopeCase(TelegramChatType.SUPERGROUP, TelegramApprovalScopeChoice.ONCE, true),
            ScopeCase(TelegramChatType.SUPERGROUP, TelegramApprovalScopeChoice.DENY, true),
            ScopeCase(TelegramChatType.SUPERGROUP, TelegramApprovalScopeChoice.CONVERSATION, false),
            ScopeCase(TelegramChatType.SUPERGROUP, TelegramApprovalScopeChoice.ALWAYS, false),
            ScopeCase(TelegramChatType.CHANNEL, TelegramApprovalScopeChoice.ONCE, true),
            ScopeCase(TelegramChatType.UNKNOWN, TelegramApprovalScopeChoice.ONCE, true),
        )
        for (case in cases) {
            assertEquals(
                "${case.chatType}/${case.scope}",
                case.expected,
                isTelegramApprovalScopeAllowed(case.chatType, case.scope),
            )
        }
    }

    @Test
    fun `telegram config tools require private-chat approval and are all in config tool set`() {
        val expected = setOf(
            "telegram_set_token",
            "telegram_enable",
            "telegram_disable",
            "telegram_add_whitelist",
            "telegram_remove_whitelist",
            "telegram_set_default_chat",
            "telegram_set_assistant",
            "telegram_set_commands",
            "telegram_delete_commands",
        )
        assertTrue(TELEGRAM_CONFIG_TOOL_NAMES.containsAll(expected))
        for (tool in expected) {
            assertTrue("$tool must be a config tool", isTelegramConfigTool(tool))
            assertTrue("$tool private approval allowed", isTelegramToolApprovalAllowed(TelegramChatType.PRIVATE, tool))
            assertFalse("$tool group approval denied", isTelegramToolApprovalAllowed(TelegramChatType.GROUP, tool))
            assertFalse("$tool supergroup approval denied", isTelegramToolApprovalAllowed(TelegramChatType.SUPERGROUP, tool))
            assertFalse("$tool unknown approval denied", isTelegramToolApprovalAllowed(TelegramChatType.UNKNOWN, tool))
        }
        assertFalse(isTelegramConfigTool("telegram_send_message"))
        assertTrue(isTelegramToolApprovalAllowed(TelegramChatType.GROUP, "telegram_send_message"))
        assertTrue(isTelegramToolApprovalAllowed(TelegramChatType.SUPERGROUP, "workspace_shell"))
    }

    @Test
    fun `escalation global grant is private only while once deny options work in groups`() {
        assertTrue(isEscalationActionAllowedInChat(TelegramChatType.PRIVATE, ESCALATION_ACTION_ALLOW_GLOBAL))
        assertFalse(isEscalationActionAllowedInChat(TelegramChatType.GROUP, ESCALATION_ACTION_ALLOW_GLOBAL))
        assertFalse(isEscalationActionAllowedInChat(TelegramChatType.SUPERGROUP, ESCALATION_ACTION_ALLOW_GLOBAL))
        assertFalse(isEscalationActionAllowedInChat(TelegramChatType.UNKNOWN, ESCALATION_ACTION_ALLOW_GLOBAL))

        for (chatType in listOf(
            TelegramChatType.PRIVATE,
            TelegramChatType.GROUP,
            TelegramChatType.SUPERGROUP,
        )) {
            assertTrue(isEscalationActionAllowedInChat(chatType, ESCALATION_ACTION_ALLOW_ONCE))
            assertTrue(isEscalationActionAllowedInChat(chatType, ESCALATION_ACTION_DENY))
            assertTrue(isEscalationActionAllowedInChat(chatType, "${ESCALATION_ACTION_OPTION_PREFIX}0"))
        }
    }

    @Test
    fun `escalation tool approval for config tools is rejected in supergroup and allowed in private`() {
        val toolName = "telegram_set_token"
        val supergroupRejection = telegramEscalationToolApprovalRejection(
            chatType = TelegramChatType.SUPERGROUP,
            kind = me.rerere.rikkahub.data.bot.TaskEscalationCoordinator.KIND_TOOL_APPROVAL,
            toolName = toolName,
        )
        assertEquals("Configuration tools require approval in a private chat", supergroupRejection)
        assertTrue(
            "group escalation approval must be refused",
            supergroupRejection != null,
        )
        assertTrue(
            "private escalation approval must be allowed",
            telegramEscalationToolApprovalRejection(
                chatType = TelegramChatType.PRIVATE,
                kind = me.rerere.rikkahub.data.bot.TaskEscalationCoordinator.KIND_TOOL_APPROVAL,
                toolName = toolName,
            ) == null,
        )
        assertTrue(
            "non-config tool escalation stays allowed in groups",
            telegramEscalationToolApprovalRejection(
                chatType = TelegramChatType.SUPERGROUP,
                kind = me.rerere.rikkahub.data.bot.TaskEscalationCoordinator.KIND_TOOL_APPROVAL,
                toolName = "workspace_shell",
            ) == null,
        )
        assertTrue(
            "capability/clarification escalations are unaffected",
            telegramEscalationToolApprovalRejection(
                chatType = TelegramChatType.SUPERGROUP,
                kind = me.rerere.rikkahub.data.bot.TaskEscalationCoordinator.KIND_CAPABILITY_REQUEST,
                toolName = null,
            ) == null,
        )
        for (configTool in TELEGRAM_CONFIG_TOOL_NAMES) {
            assertTrue(
                "$configTool escalation must be denied in supergroup",
                telegramEscalationToolApprovalRejection(
                    chatType = TelegramChatType.SUPERGROUP,
                    kind = me.rerere.rikkahub.data.bot.TaskEscalationCoordinator.KIND_TOOL_APPROVAL,
                    toolName = configTool,
                ) != null,
            )
        }
    }

    @Test
    fun `escalation forwarding targets exclude groups for config tools and keep private chats`() {
        val configKind = me.rerere.rikkahub.data.bot.TaskEscalationCoordinator.KIND_TOOL_APPROVAL
        val capabilityKind = me.rerere.rikkahub.data.bot.TaskEscalationCoordinator.KIND_CAPABILITY_REQUEST
        val groupId = -100123L
        val privateId = 42L

        assertTrue(
            "group-only whitelist must not receive config-tool escalation",
            selectTelegramEscalationForwardChat(
                defaultChatId = groupId,
                mappedChats = listOf(groupId),
                whitelist = setOf(groupId),
                kind = configKind,
                toolName = "telegram_set_token",
            ) == null,
        )
        assertTrue(
            "single group whitelist entry must not fall back for config-tool escalation",
            selectTelegramEscalationForwardChat(
                defaultChatId = null,
                mappedChats = emptyList(),
                whitelist = setOf(groupId),
                kind = configKind,
                toolName = "telegram_set_token",
            ) == null,
        )
        assertEquals(
            "private whitelist receives config-tool escalation",
            privateId,
            selectTelegramEscalationForwardChat(
                defaultChatId = privateId,
                mappedChats = emptyList(),
                whitelist = setOf(privateId),
                kind = configKind,
                toolName = "telegram_set_token",
            ),
        )
        assertEquals(
            "group default is skipped in favour of an authorized mapped private chat",
            privateId,
            selectTelegramEscalationForwardChat(
                defaultChatId = groupId,
                mappedChats = listOf(privateId, groupId),
                whitelist = setOf(groupId, privateId),
                kind = configKind,
                toolName = "telegram_set_token",
            ),
        )
        assertEquals(
            "non-config tool escalation may still target a whitelisted group",
            groupId,
            selectTelegramEscalationForwardChat(
                defaultChatId = groupId,
                mappedChats = emptyList(),
                whitelist = setOf(groupId, privateId),
                kind = configKind,
                toolName = "workspace_shell",
            ),
        )
        assertEquals(
            "capability escalation may still target a whitelisted group",
            groupId,
            selectTelegramEscalationForwardChat(
                defaultChatId = groupId,
                mappedChats = emptyList(),
                whitelist = setOf(groupId),
                kind = capabilityKind,
                toolName = null,
            ),
        )
    }

    @Test
    fun `escalation callback handler gates tool approval before consuming token and calling ChatService`() {
        val source = repoFile("src/main/java/me/rerere/rikkahub/service/TelegramBotService.kt").readText()
        val start = source.indexOf("private suspend fun handleEscalationCallback(")
        val end = source.indexOf("private fun startInForeground", start)
        assertTrue("could not locate handleEscalationCallback", start >= 0 && end > start)
        val body = source.substring(start, end)
        val peekIndex = body.indexOf("EscalationPickRegistry.peek(token)")
        val gateIndex = body.indexOf("isTelegramToolApprovalAllowed(cq.chatType, pending.toolName")
        val resolveIndex = body.indexOf("EscalationPickRegistry.resolve(token)")
        val approvalIndex = body.indexOf("chatService.handleToolApproval(")
        assertTrue("callback must peek before policy check", peekIndex >= 0 && gateIndex > peekIndex)
        assertTrue("rejected callback must return before consuming token", resolveIndex > gateIndex)
        assertTrue("policy check must precede handleToolApproval", approvalIndex > gateIndex)
        val watcherStart = source.indexOf("private suspend fun watchPendingEscalationsForTelegram(")
        val watcherEnd = source.indexOf("private fun buildEscalationPromptText", watcherStart)
        assertTrue(watcherStart >= 0 && watcherEnd > watcherStart)
        assertTrue(
            "escalation watcher must use the filtered target selector",
            source.substring(watcherStart, watcherEnd).contains("selectTelegramEscalationForwardChat("),
        )
    }

    @Test
    fun `callback sender must be authorized by chat type whitelist rules`() {
        val groupCfg = TelegramBotConfig(token = token, enabled = true, whitelist = setOf(-100123L))
        assertFalse(
            "group chat id alone does not authorize arbitrary member callback",
            isTelegramActorAuthorized(groupCfg, TelegramChatType.SUPERGROUP, -100123L, 7L),
        )
        assertTrue(
            isTelegramActorAuthorized(
                groupCfg.copy(whitelist = setOf(-100123L, 7L)),
                TelegramChatType.SUPERGROUP,
                -100123L,
                7L,
            )
        )
        val privateCfg = TelegramBotConfig(token = token, enabled = true, whitelist = setOf(42L))
        assertTrue(isTelegramActorAuthorized(privateCfg, TelegramChatType.PRIVATE, 42L, 42L))
        assertTrue(isTelegramActorAuthorized(privateCfg, TelegramChatType.PRIVATE, 42L, 99L))
        assertFalse(isTelegramActorAuthorized(privateCfg.copy(enabled = false), TelegramChatType.PRIVATE, 42L, 42L))
    }

    @Test
    fun `group approval keyboard hides conversation and Always buttons`() {
        val groupKeyboard = buildApprovalKeyboard(
            toolCallId = "call-1",
            toolName = "workspace_shell",
            chatType = TelegramChatType.SUPERGROUP,
        ).toString()
        assertTrue(groupKeyboard.contains("${APPROVAL_CB_PREFIX}${APPROVAL_CB_ONCE}:call-1"))
        assertTrue(groupKeyboard.contains("${APPROVAL_CB_PREFIX}${APPROVAL_CB_DENY}:call-1"))
        assertFalse(groupKeyboard.contains("${APPROVAL_CB_PREFIX}${APPROVAL_CB_ALWAYS}:call-1"))
        assertFalse(groupKeyboard.contains("${APPROVAL_CB_PREFIX}${APPROVAL_CB_CHAT}:call-1"))

        val privateKeyboard = buildApprovalKeyboard(
            toolCallId = "call-1",
            toolName = "workspace_shell",
            chatType = TelegramChatType.PRIVATE,
        ).toString()
        assertTrue(privateKeyboard.contains("${APPROVAL_CB_PREFIX}${APPROVAL_CB_ALWAYS}:call-1"))
        assertTrue(privateKeyboard.contains("${APPROVAL_CB_PREFIX}${APPROVAL_CB_CHAT}:call-1"))

        val privateConfigKeyboard = buildApprovalKeyboard(
            toolCallId = "call-1",
            toolName = "telegram_set_token",
            chatType = TelegramChatType.PRIVATE,
        ).toString()
        assertFalse(privateConfigKeyboard.contains("${APPROVAL_CB_PREFIX}${APPROVAL_CB_ALWAYS}:call-1"))
        assertFalse(privateConfigKeyboard.contains("${APPROVAL_CB_PREFIX}${APPROVAL_CB_CHAT}:call-1"))
        assertTrue(privateConfigKeyboard.contains("${APPROVAL_CB_PREFIX}${APPROVAL_CB_ONCE}:call-1"))
    }

    @Test
    fun `mapping cleanup decisions match revocation policy`() {
        assertFalse(shouldDeleteTelegramMappingOnWhitelistChange(42L, setOf(42L)))
        assertTrue(shouldDeleteTelegramMappingOnWhitelistChange(42L, setOf(7L)))
        assertFalse(shouldDeleteTelegramMappingOnWhitelistChange(-100123L, setOf(7L)))
    }

    private fun repoFile(path: String): File =
        listOf(File(path), File("app/$path")).firstOrNull { it.isFile }
            ?: error("could not find $path")
}
