package me.rerere.rikkahub.ui.pages.chat

import me.rerere.rikkahub.data.bot.SessionKind

/** Resolves the effective session kind for a chat surface that only knows the persisted row. */
internal fun resolveChatSessionKind(isMainBot: Boolean, taskRowKind: SessionKind?): SessionKind? = when {
    // Web-created/forked Main Bot conversations carry an explicit MAIN_BOT task row instead of
    // the pinned MAIN_BOT_CONVERSATION_ID; both surfaces are Main Bot sessions at runtime.
    isMainBot || taskRowKind == SessionKind.MAIN_BOT -> SessionKind.MAIN_BOT
    taskRowKind == SessionKind.TASK -> SessionKind.TASK
    taskRowKind == SessionKind.SCRATCHPAD -> SessionKind.SCRATCHPAD
    // Ordinary (legacy / forked main) conversations have no task_sessions row.
    else -> null
}

/** Effective Main Bot flag shared by chat UI; mirrors ChatService.resolveSessionToolPolicy. */
internal fun isMainBotChatSession(isMainBotById: Boolean, sessionKind: SessionKind?): Boolean =
    isMainBotById || sessionKind == SessionKind.MAIN_BOT

internal fun SessionKind?.isScratchpad(): Boolean = this == SessionKind.SCRATCHPAD

internal fun SessionKind?.isTaskSession(): Boolean = this == SessionKind.TASK

/** Voice mode is only meaningful for normal conversations and the Main Bot/scratchpads. */
internal fun isVoiceModeAllowedForSession(kind: SessionKind?): Boolean = kind != SessionKind.TASK

/** Auto-play TTS is not run for isolated task sessions. */
internal fun isTtsAutoPlayAllowedForSession(kind: SessionKind?): Boolean = kind != SessionKind.TASK
