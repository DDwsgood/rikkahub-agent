package me.rerere.rikkahub.subagent

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.agentrun.AgentRunKind
import me.rerere.rikkahub.data.agentrun.AgentRunRepository
import me.rerere.rikkahub.data.agentrun.AgentRunStatus
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.service.ChatService
import kotlin.uuid.Uuid

private const val TAG = "SubAgentEngine"

/** Bounded wait for a cancelled foreground execution coroutine to unwind and report terminal. */
private const val SUB_AGENT_FOREGROUND_JOIN_TIMEOUT_MS = 5_000L

/**
 * Turn a wait-for-completion outcome into a stop decision, stopping the still-running
 * generation via [stop] when the wait timed out. Returns true on timeout, false on
 * natural completion. The generation itself is NOT cancelled by withTimeoutOrNull — that
 * only abandons the wait, leaving the LLM call running in ChatService's own session job.
 * Left uncalled, a timed-out sub-agent keeps burning tokens (and, if it later succeeds,
 * races a duplicate parallel run against whatever the parent does next). Retained as the
 * pure decision helper pinned by SubAgentTimeoutStopTest; production runs now go through
 * [awaitSubAgentTurn], which also joins the generation job and runs stop under
 * [NonCancellable]. Kept out of this file's Android Log path so it stays testable without a
 * live ChatService.
 */
internal suspend fun finishSubAgentWait(completed: Boolean, stop: suspend () -> Unit): Boolean {
    if (!completed) {
        stop()
        return true
    }
    return false
}

/**
 * Resolves subagent_dispatch's `model_id` (uuid, provider model id, or display name) against
 * the CHAT-type models of ENABLED providers. #28: `model_id` was parsed, stored and
 * echoed back but never used to pick a model - the sub-agent silently inherited the parent's.
 * That silent fallback is the bug; this resolver fails loudly instead.
 */
internal object SubAgentModelResolver {
    sealed class Result {
        data object Inherit : Result()
        data class Resolved(val modelId: Uuid) : Result()
        data class Failed(val message: String) : Result()
    }

    /**
     * [modelIdInput] null/blank -> [Result.Inherit] (today's behavior unchanged). Otherwise
     * tried in order - uuid exact match, then case-insensitive exact match on [Model.modelId],
     * then case-insensitive exact match on [Model.displayName] - stopping at the first step
     * with any match. Exactly one match at a step resolves; more than one is ambiguous;
     * falling through all three with nothing is unknown. Both failure cases list the
     * candidates as "displayName (providerName) -> uuid" so the caller can retry unambiguously.
     */
    fun resolve(modelIdInput: String?, providers: List<ProviderSetting>): Result {
        if (modelIdInput.isNullOrBlank()) return Result.Inherit

        val chatModels: List<Pair<ProviderSetting, Model>> = providers
            .filter { it.enabled }
            .flatMap { provider -> provider.models.filter { it.type == ModelType.CHAT }.map { provider to it } }

        val asUuid = runCatching { Uuid.parse(modelIdInput) }.getOrNull()
        if (asUuid != null) {
            chatModels.firstOrNull { (_, model) -> model.id == asUuid }
                ?.let { (_, model) -> return Result.Resolved(model.id) }
        }

        val byModelId = chatModels.filter { (_, model) -> model.modelId.equals(modelIdInput, ignoreCase = true) }
        if (byModelId.size == 1) return Result.Resolved(byModelId[0].second.id)
        if (byModelId.size > 1) return Result.Failed(ambiguousMessage(modelIdInput, byModelId))

        val byDisplayName = chatModels.filter { (_, model) -> model.displayName.equals(modelIdInput, ignoreCase = true) }
        if (byDisplayName.size == 1) return Result.Resolved(byDisplayName[0].second.id)
        if (byDisplayName.size > 1) return Result.Failed(ambiguousMessage(modelIdInput, byDisplayName))

        return Result.Failed(unknownMessage(modelIdInput, chatModels))
    }

    private fun candidateLine(candidate: Pair<ProviderSetting, Model>): String {
        val (provider, model) = candidate
        return "${model.displayName} (${provider.name}) -> ${model.id}"
    }

    private fun ambiguousMessage(input: String, matches: List<Pair<ProviderSetting, Model>>): String =
        "model_id \"$input\" matches multiple models - retry with one of these uuids:\n" +
            matches.joinToString("\n") { candidateLine(it) }

    private fun unknownMessage(input: String, available: List<Pair<ProviderSetting, Model>>): String =
        if (available.isEmpty()) {
            "model_id \"$input\" did not match any model, and no chat models are available from enabled providers"
        } else {
            "model_id \"$input\" did not match any model. Available models:\n" +
                available.joinToString("\n") { candidateLine(it) }
        }
}

/**
 * #36: resolves subagent_dispatch's `agent` (a [SubAgentProfile] name) against the
 * user's configured profiles. Mirrors [SubAgentModelResolver]'s contract: no input is not an
 * error (nothing was requested), an unknown or disabled name fails loudly with the list of
 * valid names rather than silently falling back to the parent's model - the same
 * silent-inheritance bug `model_id` had before #28 fixed it.
 */
internal object SubAgentProfileResolver {
    sealed class Result {
        data object NotRequested : Result()
        data class Resolved(val profile: SubAgentProfile) : Result()
        data class Failed(val message: String) : Result()
    }

    /**
     * Profiles eligible for dispatch or for listing in `subagent_dispatch`'s description - a
     * disabled profile is neither resolvable nor discoverable, so it behaves exactly as if it
     * didn't exist. Shared by [resolve] and the tool description built in SubAgentTools.kt so
     * there's a single definition of "eligible" to test.
     */
    fun enabledProfiles(profiles: List<SubAgentProfile>): List<SubAgentProfile> =
        profiles.filter { it.enabled }

    /**
     * [agentName] null/blank -> [Result.NotRequested]. Otherwise matched case-insensitively by
     * [SubAgentProfile.name] against only the ENABLED profiles. More than one enabled profile
     * sharing a name (case-insensitively) is ambiguous and fails loudly naming the duplicate,
     * mirroring [SubAgentModelResolver]'s ambiguous-`model_id` handling - a sub-agent must never
     * silently run on whichever of two same-named profiles happened to come first.
     */
    fun resolve(agentName: String?, profiles: List<SubAgentProfile>): Result {
        if (agentName.isNullOrBlank()) return Result.NotRequested

        val enabled = enabledProfiles(profiles)
        val matches = enabled.filter { it.name.equals(agentName, ignoreCase = true) }
        if (matches.size > 1) {
            return Result.Failed(
                "agent \"$agentName\" matches multiple sub-agent profiles - rename one of these " +
                    "duplicates: " + matches.joinToString(", ") { it.name }
            )
        }
        val match = matches.firstOrNull()
        if (match != null) return Result.Resolved(match)

        return Result.Failed(
            if (enabled.isEmpty()) {
                "agent \"$agentName\" did not match any sub-agent profile, and no profiles are configured"
            } else {
                "agent \"$agentName\" did not match any enabled sub-agent profile. Available: " +
                    enabled.joinToString(", ") { it.name }
            }
        )
    }
}

/**
 * #36: combines `model_id`'s resolution with an `agent` profile's model - `model_id`
 * always wins when it resolved to something (or failed - a bad explicit model_id must surface,
 * not be papered over by falling back to the profile's model). Only when `model_id` was never
 * given ([SubAgentModelResolver.Result.Inherit]) does the profile's model get a chance, and only
 * if [profile] is non-null and its `modelId` is set - otherwise this is a no-op, exactly
 * preserving the behavior before named sub-agent profiles when no agent was requested. Split
 * out as a pure function (same rationale as [finishSubAgentWait]) so the precedence rule is
 * unit-testable without a live
 * [SubAgentEngine].
 */
internal fun resolveSubAgentModel(
    modelResolution: SubAgentModelResolver.Result,
    profile: SubAgentProfile?,
): SubAgentModelResolver.Result = when (modelResolution) {
    is SubAgentModelResolver.Result.Inherit ->
        profile?.modelId?.let { SubAgentModelResolver.Result.Resolved(it) } ?: modelResolution
    else -> modelResolution
}

/**
 * Resolves which [me.rerere.rikkahub.data.model.Assistant] id executes the sub-agent run.
 * If [profile] binds a full [SubAgentProfile.assistantId] that still exists in [assistants],
 * that assistant's tools, skills, MCP servers, workspace, and prompt are used; otherwise we
 * fall back to [parentAssistantId].
 */
internal fun resolveEffectiveSubAgentAssistantId(
    parentAssistantId: Uuid,
    profile: SubAgentProfile?,
    assistants: List<me.rerere.rikkahub.data.model.Assistant>,
): Uuid {
    val boundId = profile?.assistantId ?: return parentAssistantId
    return if (assistants.any { it.id == boundId }) boundId else parentAssistantId
}

/**
 * Phase 11 — sub-agent dispatch engine.
 *
 * The engine reuses the existing cron-headless dispatch pattern (mark conv headless,
 * sendMessage, await generation flow's terminal state). It deliberately does NOT
 * re-implement [me.rerere.rikkahub.data.ai.GenerationHandler] — that path is already
 * battle-tested and any duplicate would diverge.
 *
 * Recursion guard: SubAgentEngine refuses to dispatch if the calling conversation is
 * itself headless (i.e. we're already inside a sub-agent / cron / external-automation
 * run). The four `subagent_*` tools are also not registered for headless conversations
 * via the standard tool gating in [me.rerere.rikkahub.data.ai.tools.LocalTools] — but the
 * engine-level check is the load-bearing guard since a misconfigured assistant could
 * still try to call us. v1: no recursion.
 *
 * Concurrency caps:
 *  - Per-assistant cap from [me.rerere.rikkahub.data.model.Assistant.maxConcurrentSubAgents]
 *  - Global cap from [SubAgentDefaults.GLOBAL_CONCURRENCY_CAP]
 *  - Both enforced at dispatch entry — over-cap requests fail fast (background) or block
 *    up to 30s waiting for a slot before failing (foreground, per spec).
 */
class SubAgentEngine(
    private val registry: SubAgentRegistry,
    private val conversationRepo: ConversationRepository,
    private val settingsStore: SettingsStore,
    private val appScope: AppScope,
    /**
     * Phase 24 — unified AgentRun ledger writer. The [SubAgentRegistry] is in-memory only,
     * so a backgrounded sub-agent does NOT survive process death — its registry entry is
     * gone on restart. Writing each sub-agent run to the persistent ledger closes that gap:
     * a run left `running` when the process dies is flipped to `process_lost` by
     * [me.rerere.rikkahub.data.agentrun.AgentRunBootRecovery] on next start, so the user
     * (and `subagent_get`, via the ledger) can see what actually happened. No DI-cycle
     * risk: AgentRunRepository depends only on its DAO.
     */
    private val agentRunRepo: AgentRunRepository,
) {

    /**
     * [ChatService] is resolved lazily via Koin to break the construction cycle:
     *   - [ChatService] constructor takes [LocalTools]
     *   - [LocalTools] constructor takes [SubAgentEngine] (so subagent_dispatch can fire)
     *   - [SubAgentEngine] needs [ChatService] only at dispatch time (sendMessage), so
     *     eager constructor injection here would close the cycle.
     * Same lazy-Koin pattern as [me.rerere.rikkahub.workflow.execution.WorkflowEngine.localTools].
     * Verified post-DI-fix 2026-05-08 — installed APK reaches MainActivity without crash.
     */
    private val chatService: ChatService by lazy {
        org.koin.java.KoinJavaComponent.getKoin().get<ChatService>()
    }

    /**
     * Phase 24 — maps a sub-agent run id to its `agent_runs` ledger row id. Populated when
     * the run is dispatched, consulted by [executeRun] / [markTerminal] when transitioning
     * the ledger row, removed when the run reaches a terminal status. A run with no entry
     * here simply skips the ledger write (best-effort — the ledger never breaks a run).
     */
    private val ledgerIds = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val dispatchMutex = Mutex()

    sealed class DispatchResult {
        data class Ok(val run: SubAgentRun) : DispatchResult()
        data class Reject(val error: String, val detail: String) : DispatchResult()
    }

    /**
     * Dispatch a sub-agent. For foreground runs, blocks until terminal status; for
     * background, returns immediately with a PENDING-then-RUNNING run that the caller
     * can poll via subagent_get.
     */
    suspend fun dispatch(
        parentAssistantId: String,
        parentChatId: String?,
        request: SubAgentRequest,
    ): DispatchResult = withContext(Dispatchers.Default) {
        // Recursion guard: if the caller is in a headless context already (cron job /
        // workflow / another sub-agent), reject. v1 does not allow nested sub-agents.
        if (parentChatId != null) {
            val parentUuid = runCatching { Uuid.parse(parentChatId) }.getOrNull()
            if (parentUuid != null && HeadlessConversations.isHeadless(parentUuid)) {
                return@withContext DispatchResult.Reject(
                    "no_recursion",
                    "sub-agent dispatch is not allowed from inside another headless run"
                )
            }
        }
        val liveSettings = try {
            settingsStore.awaitLoadedSettings().takeIf { !it.init }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            null
        } ?: return@withContext DispatchResult.Reject(
            "settings_unavailable",
            "Settings are unavailable; refusing to dispatch a sub-agent with fallback/default configuration.",
        )
        if (liveSettings.botModeMigrated) {
            return@withContext DispatchResult.Reject(
                "legacy_subagent_retired",
                "Legacy subagent_dispatch is retired in Bot mode. Delegate via task_dispatch with explicit capability_packs instead.",
            )
        }
        val validation = SubAgentRequestValidator.validate(request)
        if (validation is SubAgentRequestValidator.Result.Reject) {
            return@withContext DispatchResult.Reject(validation.error, validation.detail)
        }
        val cleaned = (validation as SubAgentRequestValidator.Result.Ok).request

        val runId = Uuid.random().toString()
        val initialRun = dispatchMutex.withLock {
            // Concurrency cap. Global first (cheaper), then per-assistant — serialized by
            // dispatchMutex so parallel tools.batch dispatches cannot TOCTOU past the cap.
            if (registry.globalActiveCount() >= SubAgentDefaults.GLOBAL_CONCURRENCY_CAP) {
                return@withContext DispatchResult.Reject(
                    "global_cap_reached",
                    "max ${SubAgentDefaults.GLOBAL_CONCURRENCY_CAP} concurrent sub-agents across all assistants"
                )
            }
            val perAssistantCap = currentAssistantCap(parentAssistantId, liveSettings)
            if (registry.activeCountForAssistant(parentAssistantId) >= perAssistantCap) {
                return@withContext DispatchResult.Reject(
                    "assistant_cap_reached",
                    "this assistant's max_concurrent_sub_agents cap of $perAssistantCap is reached"
                )
            }

            val now = System.currentTimeMillis()
            val run = SubAgentRun(
                id = runId,
                parentChatId = parentChatId,
                parentAssistantId = parentAssistantId,
                label = cleaned.label?.takeIf { it.isNotBlank() } ?: cleaned.task.take(60),
                task = cleaned.task,
                modelId = cleaned.modelId,
                tools = cleaned.tools,
                runInBackground = cleaned.runInBackground,
                noResult = cleaned.noResult,
                timeoutSeconds = cleaned.timeoutSeconds,
                maxTrips = cleaned.maxTrips,
                status = SubAgentStatus.PENDING,
                startedAtMs = now,
            )
            registry.addPending(run)
            run
        }

        // Phase 24 — open the cross-pillar ledger row. domain_id is the sub-agent run id.
        // The row starts in `queued` (the execution coroutine hasn't been launched yet);
        // executeRun() flips it to `running`. If the process dies before then, boot
        // recovery flips the stranded `queued` row to `process_lost`.
        val ledgerId = agentRunRepo.open(
            kind = AgentRunKind.SubAgent,
            domainId = runId,
            parentRunId = parentChatId,
            status = AgentRunStatus.queued,
            metadata = buildJsonObject {
                put("label", initialRun.label)
                put("parent_assistant_id", parentAssistantId)
                put("run_in_background", cleaned.runInBackground)
            },
        )
        ledgerIds[runId] = ledgerId

        // UNDISPATCHED starts executeRun synchronously up to its first suspension so a cancel
        // immediately after dispatch cannot cancel the job before its lifecycle try/catch is
        // installed (which would leave the ledger row stranded without a terminal write).
        val executionJob = appScope.launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            executeRun(runId, parentAssistantId, parentChatId, cleaned)
        }
        registry.setJob(runId, executionJob)

        if (cleaned.runInBackground) {
            // Return immediately; final status delivered via registry observation.
            DispatchResult.Ok(registry.get(runId) ?: initialRun)
        } else {
            // Foreground — block until terminal. If the caller is cancelled while waiting,
            // cancel the owned job, wait for its NonCancellable cleanup to stop generation
            // and write the ledger, then propagate the cancellation instead of detaching it.
            try {
                executionJob.join()
            } catch (ce: CancellationException) {
                executionJob.cancel(ce)
                val joined = withContext(NonCancellable) {
                    withTimeoutOrNull(SUB_AGENT_FOREGROUND_JOIN_TIMEOUT_MS) {
                        executionJob.join()
                    } != null
                }
                if (!joined) {
                    Log.w(
                        TAG,
                        "foreground sub-agent $runId did not finish cancellation within " +
                            "${SUB_AGENT_FOREGROUND_JOIN_TIMEOUT_MS}ms; marking cancelled and detaching",
                    )
                    withContext(NonCancellable) {
                        markTerminal(runId, subAgentTerminalForException(ce))
                    }
                }
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "foreground sub-agent join failed for $runId", t)
            }
            DispatchResult.Ok(registry.get(runId) ?: initialRun)
        }
    }

    private fun currentAssistantCap(parentAssistantId: String, settings: Settings): Int {
        val asstUuid = runCatching { Uuid.parse(parentAssistantId) }.getOrNull() ?: return SubAgentDefaults.MAX_PER_ASSISTANT_CAP
        val asst = settings.assistants.firstOrNull { it.id == asstUuid }
            ?: return SubAgentDefaults.MAX_PER_ASSISTANT_CAP
        return asst.maxConcurrentSubAgents.coerceIn(
            SubAgentDefaults.MIN_PER_ASSISTANT_CAP,
            SubAgentDefaults.MAX_PER_ASSISTANT_CAP,
        )
    }

    private suspend fun executeRun(
        runId: String,
        parentAssistantId: String,
        parentChatId: String?,
        request: SubAgentRequest,
    ) {
        try {
            registry.update(runId) { it.copy(status = SubAgentStatus.RUNNING) }
            ledgerIds[runId]?.let { agentRunRepo.setStatus(it, AgentRunStatus.running) }

            val parentAsstUuid = runCatching { Uuid.parse(parentAssistantId) }.getOrNull()
            if (parentAsstUuid == null) {
                finalizeRun(
                    runId,
                    parentChatId,
                    SubAgentTerminal(SubAgentStatus.FAILED, error = "bad parent assistant id"),
                )
                return
            }
            val settings = settingsStore.awaitLoadedSettings()
            // #36: resolve `agent` before `model_id` so model_id's own resolution can
            // fall back to the profile's model when model_id is absent - `model_id` still wins
            // when both are given (see SubAgentTools' parameter description).
            val profileResolution = SubAgentProfileResolver.resolve(request.agentName, settings.subAgents)
            val profile = when (profileResolution) {
                is SubAgentProfileResolver.Result.NotRequested -> null
                is SubAgentProfileResolver.Result.Resolved -> profileResolution.profile
                is SubAgentProfileResolver.Result.Failed -> {
                    finalizeRun(
                        runId,
                        parentChatId,
                        SubAgentTerminal(SubAgentStatus.FAILED, error = profileResolution.message),
                    )
                    return
                }
            }
            val modelResolution = resolveSubAgentModel(
                SubAgentModelResolver.resolve(request.modelId, settings.providers),
                profile,
            )
            val resolvedChatModelId = when (modelResolution) {
                is SubAgentModelResolver.Result.Inherit -> null
                is SubAgentModelResolver.Result.Resolved -> modelResolution.modelId
                is SubAgentModelResolver.Result.Failed -> {
                    finalizeRun(
                        runId,
                        parentChatId,
                        SubAgentTerminal(SubAgentStatus.FAILED, error = modelResolution.message),
                    )
                    return
                }
            }
            val effectiveAssistantId = resolveEffectiveSubAgentAssistantId(
                parentAssistantId = parentAsstUuid,
                profile = profile,
                assistants = settings.assistants,
            )
            val effectiveTimeoutSeconds = if (
                !request.explicitTimeout &&
                profile?.defaultTimeoutSeconds != null &&
                profile.defaultTimeoutSeconds >= 1
            ) {
                profile.defaultTimeoutSeconds
            } else {
                request.timeoutSeconds
            }
            val effectiveMaxTrips = if (
                !request.explicitMaxTrips &&
                profile?.defaultMaxTrips != null &&
                profile.defaultMaxTrips in 1..SubAgentDefaults.MAX_MAX_TRIPS
            ) {
                profile.defaultMaxTrips
            } else {
                request.maxTrips
            }
            registry.update(runId) {
                it.copy(
                    timeoutSeconds = effectiveTimeoutSeconds,
                    maxTrips = effectiveMaxTrips,
                )
            }
            val promptPrefix = listOfNotNull(
                profile?.systemPrompt?.trim()?.takeIf { it.isNotEmpty() },
                request.systemPrompt?.trim()?.takeIf { it.isNotEmpty() },
            ).joinToString("\n\n")
            val effectiveTask = if (promptPrefix.isNotEmpty()) {
                "$promptPrefix\n\n${request.task}"
            } else {
                request.task
            }
            val conv = Conversation.ofId(
                id = Uuid.random(),
                assistantId = effectiveAssistantId,
                newConversation = true,
            ).copy(
                title = "[Sub-agent] ${request.label?.take(40) ?: request.task.take(40)}",
                chatModelId = resolvedChatModelId,
            )
            conversationRepo.insertConversation(conv)
            chatService.initializeConversation(conv.id, updateGlobalAssistant = false)
            // Prepend a wrap-up instruction. Some models naturally write a summary paragraph
            // after their tool-call sequence; others stop after the last tool result and emit
            // no closing text. Without explicit text the parent has nothing to harvest and
            // the sub-agent's findings are lost.
            val taskWithWrapup = buildString {
                append(effectiveTask)
                appendLine()
                appendLine()
                append("Tool-call step budget: aim to complete within $effectiveMaxTrips tool rounds. ")
                append("When you have finished, end with one short paragraph in plain text that summarises what you did and what you found. Do NOT stop on a tool call — finish with assistant text. The dispatcher harvests only your final text reply, so this paragraph is the entire response the parent sees.")
            }
            executeSubAgentTurn(
                conversationId = conv.id,
                timeoutSeconds = effectiveTimeoutSeconds,
                startTurn = {
                    chatService.startMessageTurn(
                        conversationId = conv.id,
                        content = listOf(UIMessagePart.Text(taskWithWrapup)),
                    )
                },
                stopGeneration = { chatService.stopGeneration(conv.id) },
                harvestFinalText = { harvestFinalText(conv.id) },
                reportTerminal = { terminal -> markTerminal(runId, terminal) },
            )
            notifyParentIfBackground(parentChatId, registry.get(runId))
        } catch (ce: CancellationException) {
            // Setup-phase cancellation; generation-phase cancellation is stopped/reported by
            // executeSubAgentTurn before rethrowing. NonCancellable guarantees the terminal
            // ledger write and parent wake still happen for a cancelled run.
            withContext(NonCancellable) {
                finalizeRun(runId, parentChatId, subAgentTerminalForException(ce))
            }
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "sub-agent run failed", t)
            withContext(NonCancellable) {
                finalizeRun(runId, parentChatId, subAgentTerminalForException(t))
            }
        } finally {
            registry.clearJob(runId)
        }
    }

    /** Single terminal path: freeze/write the outcome once and wake a background parent. */
    private suspend fun finalizeRun(
        runId: String,
        parentChatId: String?,
        terminal: SubAgentTerminal,
    ) {
        markTerminal(runId, terminal)
        notifyParentIfBackground(parentChatId, registry.get(runId))
    }

    private suspend fun markTerminal(runId: String, terminal: SubAgentTerminal) {
        val claimed = registry.markTerminal(
            id = runId,
            status = terminal.status,
            result = terminal.result,
            error = terminal.error,
        )
        // subagent_cancel may have frozen the run as CANCELLED before the engine observed
        // cancellation. Still write the matching ledger terminal using the frozen outcome;
        // ledgerIds.remove makes the ledger write at-most-once across duplicate terminal paths.
        val effectiveTerminal = if (claimed) {
            terminal
        } else {
            registry.get(runId)?.takeIf { it.status.isTerminal }?.let { frozen ->
                SubAgentTerminal(
                    status = frozen.status,
                    result = frozen.result,
                    error = frozen.error,
                )
            } ?: terminal
        }
        val ledgerId = ledgerIds.remove(runId) ?: return
        withContext(NonCancellable) {
            runCatching {
                agentRunRepo.markTerminal(
                    id = ledgerId,
                    status = subAgentLedgerStatus(effectiveTerminal.status),
                    lastError = effectiveTerminal.error,
                )
            }.onFailure {
                Log.w(TAG, "sub-agent ledger terminal write failed for $runId", it)
            }
        }
    }

    /**
     * Wake the parent conversation when a backgrounded sub-agent finishes — the parent's
     * LLM gets a synthetic user message describing the completion and naturally synthesises
     * a reply. Without this, the parent has no way to know the sub-agent finished except by
     * the user manually asking "what happened?".
     *
     * Skip rules:
     *  - Foreground runs: dispatch is synchronous (executionJob.join() in dispatch()), so the
     *    tool result already carries the final state. No wake needed.
     *  - Parents in headless mode: would loop / fork weirdly with cron + sub-agent + workflow
     *    runs. The parent must be a regular interactive (in-app or Telegram-bot) conversation.
     *  - parentChatId / runs missing: defensive.
     *
     * Delivery uses [ChatService.enqueueTaskEvent] (the same queue/turn pipeline as task
     * events) instead of calling sendMessage directly: a raw sendMessage cancels any active
     * generation in the parent conversation, so a late background completion could cut off
     * the user's current main-thread turn. enqueueTaskEvent queues behind an active turn or
     * pending tool approval and never interrupts it.
     */
    private fun notifyParentIfBackground(parentChatId: String?, run: SubAgentRun?) {
        if (parentChatId == null || run == null || !run.runInBackground) return
        val parentUuid = runCatching { Uuid.parse(parentChatId) }.getOrNull() ?: return
        if (HeadlessConversations.isHeadless(parentUuid)) return

        val message = buildString {
            appendLine("[Sub-agent ${run.label} — ${run.status.name}]")
            run.error?.takeIf { it.isNotBlank() }?.let {
                appendLine("Error: $it")
            }
            if (!run.noResult) {
                run.result?.takeIf { it.isNotBlank() }?.let {
                    appendLine()
                    append(it)
                }
            }
        }.trimEnd()

        runCatching {
            chatService.enqueueTaskEvent(
                conversationId = parentUuid,
                text = message,
                origin = ChatService.TurnOrigin.TASK,
            )
        }.onFailure {
            Log.w(TAG, "failed to notify parent $parentChatId of subagent completion", it)
        }
    }

    private suspend fun harvestFinalText(conversationId: Uuid): String {
        // The Conversation persisted by the generation pipeline contains the full message
        // history (messageNodes). Each MessageNode holds parallel branches in
        // `messages: List<UIMessage>` keyed by `selectIndex`. Walk the currently-selected
        // branch and pull text from the last assistant message — that's the sub-agent's
        // final summary.
        //
        // Robustness: if the last assistant message has NO Text part (some models stop
        // after a tool call and emit no closing text), walk back through previous assistant
        // messages and concatenate their Text parts so we don't return empty. Better to
        // surface partial intermediate text than to return "" and lose the sub-agent's
        // work entirely.
        // Keep CancellationException propagating: runCatching would swallow it and turn a
        // cancelled read into an empty-result FAILED report.
        return try {
            val conv = conversationRepo.getConversationById(conversationId)
            if (conv == null) {
                ""
            } else {
                val selectedMessages = conv.messageNodes.mapNotNull { node ->
                    node.messages.getOrNull(node.selectIndex)
                }
                val assistantMessages = selectedMessages.filter { msg ->
                    msg.role.name.equals("assistant", ignoreCase = true)
                }
                if (assistantMessages.isEmpty()) {
                    ""
                } else {
                    // Try the last assistant message's text first.
                    val lastTexts = assistantMessages.last().parts
                        .filterIsInstance<UIMessagePart.Text>()
                        .joinToString("\n") { it.text }
                        .trim()
                    if (lastTexts.isNotBlank()) {
                        lastTexts
                    } else {
                        // Fallback: collect text from all assistant messages (preserve order).
                        assistantMessages
                            .flatMap { it.parts.filterIsInstance<UIMessagePart.Text>() }
                            .joinToString("\n") { it.text }
                            .trim()
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            ""
        }
    }
}
