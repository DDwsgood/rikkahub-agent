package me.rerere.rikkahub.ui.pages.extensions.workspace

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.RootfsInstallProgress
import kotlin.uuid.Uuid

/**
 * Process-wide installation coordinator for PRoot rootfs / toolchain installs.
 *
 * Long-running installs must not be tied to a composable's `rememberCoroutineScope` or a
 * ViewModel (both are cancelled on rotation / navigation). All work runs on the application
 * scope, with progress/result exposed as a StateFlow keyed by a caller-owned key so sheets
 * can be reopened or recreated without losing state or starting a duplicate install.
 *
 * Duplicate suppression is workspace-scoped (see [WorkspaceInstallScheduler]): opening the Hub
 * or workspace detail while onboarding is installing the same workspace joins the in-flight
 * job and shares its state instead of starting a second concurrent install.
 */
class WorkspaceInstallCoordinator internal constructor(
    private val scope: CoroutineScope,
    private val repository: WorkspaceRepository,
    private val context: Context,
    private val ioDispatcher: CoroutineDispatcher,
    private val closeWorkspaceTerminals: suspend (String) -> Unit,
) {
    constructor(
        appScope: AppScope,
        repository: WorkspaceRepository,
        context: Context,
        terminalSessionManager: WorkspaceTerminalSessionManager,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) : this(
        scope = appScope,
        repository = repository,
        context = context,
        ioDispatcher = ioDispatcher,
        closeWorkspaceTerminals = { root -> terminalSessionManager.closeWorkspace(root) },
    )

    data class InstallState(
        val installingCore: Boolean = false,
        val installingToolchain: Boolean = false,
        val progress: RootfsInstallProgress? = null,
        val error: String? = null,
        val resultMessage: String? = null,
        val resultComplete: Boolean = true,
        val resultVersion: Int = 0,
    ) {
        val isBusy: Boolean get() = installingCore || installingToolchain
    }

    private val scheduler = WorkspaceInstallScheduler()

    val states: StateFlow<Map<String, InstallState>> = scheduler.states

    fun stateFlow(key: String): Flow<InstallState> =
        scheduler.states.map { it[key] ?: InstallState() }.distinctUntilChanged()

    fun isRunning(key: String): Boolean = scheduler.isRunning(key)

    fun clearError(key: String) {
        scheduler.update(key) { if (it.error != null) it.copy(error = null) else it }
    }

    fun clearResult(key: String) {
        scheduler.update(key) { if (it.resultMessage != null) it.copy(resultMessage = null) else it }
    }

    /**
     * One-click Bot workspace initialization: creates a workspace when [workspaceId] is null,
     * binds it to the Main Bot when unbound, installs the core rootfs, then installs missing
     * utility tools. Result is delivered through [states] instead of UI-local state.
     */
    fun startCoreInstall(
        key: String,
        workspaceId: String?,
        settingsStore: SettingsStore,
    ) {
        val claim = scheduler.claim(
            key = key,
            workspaceKey = workspaceId ?: MAIN_WORKSPACE_CLAIM_KEY,
            kind = WorkspaceInstallScheduler.Kind.CORE,
        )
        val slot = when (claim) {
            is WorkspaceInstallScheduler.Claim.Started -> claim.slot
            is WorkspaceInstallScheduler.Claim.Queued -> claim.slot
            else -> return
        }
        scope.launch(ioDispatcher) {
            var ownsSlot = true
            try {
                if (!scheduler.awaitTurn(slot)) return@launch
                val target = resolveOrCreateWorkspace(workspaceId, settingsStore)
                if (!scheduler.bindWorkspace(slot, target.id)) {
                    ownsSlot = false
                    return@launch
                }
                // Binding to a concrete workspace may have queued this slot behind a
                // different-kind install already running on that workspace.
                if (!scheduler.awaitTurn(slot)) return@launch
                // Stop interactive terminal sessions bound to the old rootfs before replacing it.
                // closeWorkspace is a no-op when the workspace has no live tabs.
                closeWorkspaceTerminals(target.root)
                val ok = repository.installCoreRootfs(
                    id = target.id,
                    context = context,
                    onProgress = { progress ->
                        update(slot) { it.copy(progress = progress) }
                    },
                )
                if (!ok) {
                    update(slot) {
                        it.copy(
                            installingCore = false,
                            progress = null,
                            error = context.getString(R.string.workspace_hub_core_install_failed),
                        )
                    }
                    return@launch
                }
                settingsStore.update { it.copy(prootSetupCompleted = true) }
                update(slot) {
                    it.copy(
                        progress = null,
                        installingCore = false,
                        installingToolchain = true,
                    )
                }
                runToolchainStep(slot, target.id)
            } catch (e: CancellationException) {
                update(slot) {
                    it.copy(installingCore = false, installingToolchain = false, progress = null)
                }
                throw e
            } catch (e: Throwable) {
                update(slot) {
                    it.copy(
                        installingCore = false,
                        installingToolchain = false,
                        progress = null,
                        error = e.message ?: context.getString(R.string.workspace_hub_install_err_net),
                    )
                }
            } finally {
                if (ownsSlot) scheduler.finish(slot)
            }
        }
    }

    fun startToolchainInstall(key: String, workspaceId: String) {
        val claim = scheduler.claim(
            key = key,
            workspaceKey = workspaceId,
            kind = WorkspaceInstallScheduler.Kind.TOOLCHAIN,
        )
        val slot = when (claim) {
            is WorkspaceInstallScheduler.Claim.Started -> claim.slot
            is WorkspaceInstallScheduler.Claim.Queued -> claim.slot
            else -> return
        }
        update(slot) { it.copy(installingToolchain = true, error = null) }
        scope.launch(ioDispatcher) {
            try {
                if (!scheduler.awaitTurn(slot)) return@launch
                runToolchainStep(slot, workspaceId)
            } catch (e: CancellationException) {
                update(slot) { it.copy(installingToolchain = false) }
                throw e
            } catch (e: Throwable) {
                update(slot) {
                    it.copy(
                        installingToolchain = false,
                        error = e.message ?: context.getString(R.string.workspace_hub_toolchain_err_net),
                        resultMessage = context.getString(
                            R.string.workspace_hub_toolchain_warning,
                            e.message.orEmpty(),
                        ),
                        resultComplete = false,
                        resultVersion = it.resultVersion + 1,
                    )
                }
            } finally {
                scheduler.finish(slot)
            }
        }
    }

    /** Install or reinstall a custom rootfs URL (validated by the caller). */
    fun startRootfsInstall(
        key: String,
        workspaceId: String,
        url: String,
        expectedSha256: String?,
    ) {
        val claim = scheduler.claim(
            key = key,
            workspaceKey = workspaceId,
            kind = WorkspaceInstallScheduler.Kind.ROOTFS,
        )
        val slot = when (claim) {
            is WorkspaceInstallScheduler.Claim.Started -> claim.slot
            is WorkspaceInstallScheduler.Claim.Queued -> claim.slot
            else -> return
        }
        scope.launch(ioDispatcher) {
            try {
                if (!scheduler.awaitTurn(slot)) return@launch
                val workspace = repository.getById(workspaceId)
                if (workspace == null) {
                    update(slot) {
                        it.copy(
                            installingCore = false,
                            error = context.getString(R.string.workspace_hub_err_no_target),
                        )
                    }
                    return@launch
                }
                closeWorkspaceTerminals(workspace.root)
                repository.installRootfs(
                    id = workspaceId,
                    url = url,
                    expectedSha256 = expectedSha256,
                    onProgress = { progress -> update(slot) { it.copy(progress = progress) } },
                )
                update(slot) {
                    it.copy(installingCore = false, progress = null, error = null)
                }
            } catch (e: CancellationException) {
                update(slot) { it.copy(installingCore = false, progress = null) }
                throw e
            } catch (e: Throwable) {
                update(slot) {
                    it.copy(
                        installingCore = false,
                        progress = null,
                        error = e.message ?: context.getString(R.string.workspace_detail_rootfs_install_failed),
                    )
                }
            } finally {
                scheduler.finish(slot)
            }
        }
    }

    private suspend fun resolveOrCreateWorkspace(
        workspaceId: String?,
        settingsStore: SettingsStore,
    ): WorkspaceEntity {
        val existing = workspaceId?.let { repository.getById(it) }
        val target = existing ?: repository.create("Bot Workspace")
        val workspaceUuid = runCatching { Uuid.parse(target.id) }.getOrNull()
        if (workspaceUuid != null) {
            settingsStore.update { current ->
                val main = current.assistants.firstOrNull { it.id == DEFAULT_ASSISTANT_ID }
                if (main != null && main.workspaceId == null) {
                    current.copy(
                        assistants = current.assistants.map { assistant ->
                            if (assistant.id == DEFAULT_ASSISTANT_ID) {
                                assistant.copy(workspaceId = workspaceUuid)
                            } else {
                                assistant
                            }
                        },
                    )
                } else {
                    current
                }
            }
        }
        return target
    }

    private suspend fun runToolchainStep(slot: WorkspaceInstallScheduler.Slot, workspaceId: String) {
        val result = repository.installMissingToolchain(workspaceId)
        val complete = runCatching { repository.probeCoreTools(workspaceId).missingTools.isEmpty() }
            .getOrDefault(false)
        result.onSuccess { summary ->
            update(slot) {
                it.copy(
                    installingToolchain = false,
                    resultMessage = summary,
                    resultComplete = complete,
                    resultVersion = it.resultVersion + 1,
                )
            }
        }.onFailure { err ->
            update(slot) {
                it.copy(
                    installingToolchain = false,
                    error = context.getString(R.string.workspace_hub_toolchain_warning, err.message.orEmpty()),
                    resultMessage = context.getString(
                        R.string.workspace_hub_toolchain_warning,
                        err.message.orEmpty(),
                    ),
                    resultComplete = false,
                    resultVersion = it.resultVersion + 1,
                )
            }
        }
    }

    private fun update(
        slot: WorkspaceInstallScheduler.Slot,
        transform: (InstallState) -> InstallState,
    ) {
        scheduler.update(slot.ownerKey, transform)
    }

    companion object {
        /** Synthetic workspace claim key used while "create/bind the main workspace" has no id yet. */
        internal const val MAIN_WORKSPACE_CLAIM_KEY = "__main_bot_workspace__"
    }
}
