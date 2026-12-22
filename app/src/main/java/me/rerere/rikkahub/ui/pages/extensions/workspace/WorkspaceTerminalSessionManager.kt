package me.rerere.rikkahub.ui.pages.extensions.workspace

import android.content.Context
import android.util.Log
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceBindMount
import java.util.concurrent.atomic.AtomicLong

/**
 * Owns workspace terminal sessions independently from the terminal page lifecycle.
 *
 * A page only attaches a [com.termux.view.TerminalView] to the selected tab. Navigating away
 * therefore keeps every shell and its screen buffer alive; a session is finished only when its
 * tab is explicitly closed (or the shell exits by itself).
 */
class WorkspaceTerminalSessionManager internal constructor(
    context: Context,
    private val appScope: CoroutineScope,
    private val workspaceRepository: WorkspaceRepository,
    private val mainDispatcher: CoroutineDispatcher,
    private val prepareTerminalRootfs: (Context, String) -> Boolean,
    private val createTerminalSession: (
        Context,
        String,
        TerminalSessionClient,
        List<WorkspaceBindMount>,
        Boolean,
    ) -> TerminalSession?,
) {
    /** Production/Koin constructor; keeps [AppScope] as the resolvable DI type. */
    internal constructor(
        context: Context,
        appScope: AppScope,
        workspaceRepository: WorkspaceRepository,
    ) : this(
        context = context,
        appScope = appScope,
        workspaceRepository = workspaceRepository,
        mainDispatcher = Dispatchers.Main.immediate,
        prepareTerminalRootfs = { ctx, root ->
            if (!workspaceRootfsReady(ctx, root)) {
                false
            } else {
                prepareWorkspaceTerminalSession(ctx, root)
                true
            }
        },
        createTerminalSession = { ctx, root, client, bindMounts, shellCompatibilityMode ->
            createWorkspaceTerminalSession(
                context = ctx,
                root = root,
                client = client,
                bindMounts = bindMounts,
                shellCompatibilityMode = shellCompatibilityMode,
            )
        },
    )
    private val appContext = context.applicationContext
    private val workspaceStates = MutableStateFlow<Map<String, WorkspaceTerminalTabsState>>(emptyMap())
    private val nextTabId = AtomicLong(1)
    private val creationJobs = java.util.concurrent.ConcurrentHashMap<String, Job>()
    private val creationJobsLock = Any()
    /** root -> workspace id, for registry bookkeeping once a session has been created. */
    private val workspaceIds = java.util.concurrent.ConcurrentHashMap<String, String>()
    /** root -> watcher that restarts tabs after the workspace's mount policy changed. */
    private val mountWatchers = java.util.concurrent.ConcurrentHashMap<String, Job>()
    /** root -> shell compatibility mode of the most recently created tab, reused on restart. */
    private val lastShellCompatibilityMode = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    internal fun observeWorkspace(root: String): Flow<WorkspaceTerminalTabsState> =
        workspaceStates
            .map { states -> states[root] ?: WorkspaceTerminalTabsState() }
            .distinctUntilChanged()

    /** True while at least one terminal tab is open for [root] (used for delete warnings). */
    internal fun hasActiveTabs(root: String): Boolean =
        workspaceStates.value[root]?.tabs?.isNotEmpty() == true

    internal fun ensureSession(root: String, shellCompatibilityMode: Boolean) {
        launchCreateTab(root = root, onlyIfEmpty = true, shellCompatibilityMode = shellCompatibilityMode)
    }

    internal fun createTab(root: String, shellCompatibilityMode: Boolean) {
        launchCreateTab(root = root, onlyIfEmpty = false, shellCompatibilityMode = shellCompatibilityMode)
    }

    internal fun selectTab(root: String, tabId: Long) {
        updateState(root) { state ->
            if (state.tabs.none { it.id == tabId }) state else state.copy(selectedTabId = tabId)
        }
    }

    internal fun closeTab(root: String, tabId: Long) {
        var closedTab: WorkspaceTerminalTab? = null
        updateState(root) { state ->
            val closedIndex = state.tabs.indexOfFirst { it.id == tabId }
            if (closedIndex < 0) return@updateState state

            closedTab = state.tabs[closedIndex]
            val remainingTabs = state.tabs.filterNot { it.id == tabId }
            val selectedTabId = if (state.selectedTabId == tabId) {
                remainingTabs.getOrNull(closedIndex)?.id
                    ?: remainingTabs.getOrNull(closedIndex - 1)?.id
            } else {
                state.selectedTabId
            }
            state.copy(
                tabs = remainingTabs,
                selectedTabId = selectedTabId,
            )
        }

        // Remove it from observable state before finishing so the finish callback cannot put it
        // back into the UI while the selected TerminalView is being disposed.
        closedTab?.let { tab ->
            tab.client.terminalView = null
            tab.session.finishIfRunning()
            workspaceIds[root]?.let { WorkspaceTerminalRegistry.unregister(it, tab.session) }
        }
        if (currentState(root).tabs.isEmpty()) {
            mountWatchers.remove(root)?.cancel()
        }
    }

    /**
     * Stops all sessions owned by [root] before its rootfs is replaced or the workspace is deleted.
     */
    internal suspend fun closeWorkspace(root: String) = withContext(mainDispatcher) {
        // Always cancel the mount watcher, even if no tabs were created yet — otherwise a
        // reopened/recreated workspace would leak a watcher coroutine per close.
        mountWatchers.remove(root)?.cancel()
        // Wait for rootfs preparation to leave its IO section before callers delete or replace the
        // same files. CancellationException is deliberately rethrown by createTab().
        creationJobs[root]?.cancelAndJoin()
        creationJobs.remove(root)

        val state = workspaceStates.getAndUpdate { states -> states - root }[root]
            ?: return@withContext
        state.tabs.forEach { tab ->
            tab.client.terminalView = null
            tab.session.finishIfRunning()
            workspaceIds[root]?.let { WorkspaceTerminalRegistry.unregister(it, tab.session) }
        }
        lastShellCompatibilityMode.remove(root)
    }

    /**
     * Fork: /sdcard access mode and shared-folder toggles change a workspace's bind mounts. The
     * repository then bumps the mount generation and finishes every registered shell, so the
     * old tabs would otherwise stay on screen as dead shells with stale mounts. Replace them
     * with one fresh tab bound to the new mounts.
     */
    private fun watchMountGeneration(root: String, workspaceId: String) {
        mountWatchers.computeIfAbsent(root) { key ->
            // Capture the baseline synchronously: a policy change can bump the generation before
            // the launched collector gets its first turn, and StateFlow would otherwise emit the
            // new value as if it were the stale baseline.
            val initialGeneration = WorkspaceTerminalRegistry.currentGeneration(workspaceId)
            appScope.launch {
                var lastGeneration = initialGeneration
                WorkspaceTerminalRegistry.generationFlow(workspaceId).collect { generation ->
                    if (generation == lastGeneration) return@collect
                    lastGeneration = generation
                    restartAfterMountChange(key, workspaceId)
                }
            }
        }
    }

    private suspend fun restartAfterMountChange(root: String, workspaceId: String) =
        withContext(mainDispatcher) {
            // A tab being created right now was registered under the old generation and was
            // dropped by its own generation check; wait for that attempt to unwind first.
            creationJobs[root]?.cancelAndJoin()
            val state = currentState(root)
            if (state.tabs.isEmpty()) return@withContext

            state.tabs.forEach { tab ->
                tab.client.terminalView = null
                tab.session.finishIfRunning()
                WorkspaceTerminalRegistry.unregister(workspaceId, tab.session)
            }
            updateState(root) { it.copy(tabs = emptyList(), selectedTabId = null) }
            createTab(
                root = root,
                onlyIfEmpty = false,
                shellCompatibilityMode = lastShellCompatibilityMode[root] ?: false,
            )
        }

    private fun launchCreateTab(root: String, onlyIfEmpty: Boolean, shellCompatibilityMode: Boolean) {
        lateinit var job: Job
        job = appScope.launch(start = CoroutineStart.LAZY) {
            createTab(root = root, onlyIfEmpty = onlyIfEmpty, shellCompatibilityMode = shellCompatibilityMode)
        }
        synchronized(creationJobsLock) {
            if (creationJobs.putIfAbsent(root, job) != null) {
                job.cancel()
                return
            }
        }
        job.invokeOnCompletion {
            synchronized(creationJobsLock) { creationJobs.remove(root, job) }
        }
        job.start()
    }

    private suspend fun createTab(root: String, onlyIfEmpty: Boolean, shellCompatibilityMode: Boolean) = withContext(mainDispatcher) {
        val initialState = currentState(root)
        if (initialState.isCreating || (onlyIfEmpty && initialState.tabs.isNotEmpty())) {
            return@withContext
        }
        updateState(root) { it.copy(isCreating = true) }
        try {
            val workspaceId = workspaceRepository.getAll().firstOrNull { it.root == root }?.id
            if (workspaceId != null) {
                // Hold the workspace mount lock across preparation, snapshot, and PTY start so
                // rootfs installs/mount-policy changes cannot race this tab onto a stale rootfs.
                workspaceRepository.withTerminalCreationLock(workspaceId) {
                    currentCoroutineContext().ensureActive()
                    createTabLocked(
                        root = root,
                        workspaceId = workspaceId,
                        mountSnapshot = workspaceRepository.terminalBindMountsSnapshotLocked(workspaceId),
                        shellCompatibilityMode = shellCompatibilityMode,
                    )
                }
            } else {
                createTabLocked(
                    root = root,
                    workspaceId = null,
                    mountSnapshot = null,
                    shellCompatibilityMode = shellCompatibilityMode,
                )
            }
        } finally {
            // Cancellation can unwind at any suspension point (rootfs prep/IO, mount lock, or
            // start). Always clear isCreating without resurrecting an already-closed workspace.
            // Clearing the flag and releasing the per-root creation slot must be atomic with
            // launchCreateTab(): otherwise an immediate retry that observes !isCreating can be
            // dropped because the completed job's entry has not been removed yet.
            synchronized(creationJobsLock) {
                workspaceStates.update { states ->
                    val state = states[root] ?: return@update states
                    if (!state.isCreating) states else states + (root to state.copy(isCreating = false))
                }
                creationJobs.remove(root)
            }
        }
    }

    private suspend fun createTabLocked(
        root: String,
        workspaceId: String?,
        mountSnapshot: WorkspaceRepository.TerminalMountSnapshot?,
        shellCompatibilityMode: Boolean,
    ) {
        val state = currentState(root)
        val prepared = if (state.readiness == WorkspaceTerminalReadiness.Ready) {
            true
        } else {
            try {
                withContext(Dispatchers.IO) {
                    prepareTerminalRootfs(appContext, root)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                runCatching { Log.e(TAG, "Failed to prepare terminal for workspace $root", error) }
                false
            }
        }

        if (!prepared) {
            updateState(root) {
                it.copy(
                    readiness = WorkspaceTerminalReadiness.NotInstalled,
                    isCreating = false,
                )
            }
            return
        }
        currentCoroutineContext().ensureActive()

        val tabId = nextTabId.getAndIncrement()
        val tabNumber = currentState(root).nextTabNumber
        val client = WorkspaceTerminalSessionClient(
            context = appContext,
            onTitleUpdated = { title -> updateTitle(root, tabId, title) },
            onFinished = { markFinished(root = root, tabId = tabId) },
        )
        // Fork: terminals must see the workspace's own bind mounts (/sdcard read-only or
        // read-write, the shared folder) and must be registered under the mount generation so a
        // later mount-policy change finishes them instead of leaving a shell with stale mounts.
        val session = runCatching {
            createTerminalSession(
                appContext,
                root,
                client,
                mountSnapshot?.bindMounts.orEmpty(),
                shellCompatibilityMode,
            )
        }.onFailure { error ->
            runCatching { Log.e(TAG, "Failed to create terminal for workspace $root", error) }
        }.getOrNull()

        if (session == null) {
            updateState(root) { it.copy(isCreating = false) }
            return
        }

        // Register/start under the already-held mount lock. A snapshot taken before a policy
        // change fails the generation check and the session is dropped instead of escaping the
        // teardown that follows.
        val started = if (workspaceId != null && mountSnapshot != null) {
            WorkspaceTerminalRegistry.registerAndStart(workspaceId, session, mountSnapshot.generation) {
                // The first updateSize launches Termux's child; later View calls only resize it.
                session.updateSize(80, 24)
            }
        } else {
            session.updateSize(80, 24)
            true
        }
        if (!started) {
            runCatching { session.finishIfRunning() }
            updateState(root) { it.copy(isCreating = false) }
            return
        }
        if (workspaceId != null) {
            workspaceIds[root] = workspaceId
            lastShellCompatibilityMode[root] = shellCompatibilityMode
            watchMountGeneration(root, workspaceId)
        }

        val tab = WorkspaceTerminalTab(
            id = tabId,
            number = tabNumber,
            session = session,
            client = client,
        )
        updateState(root) { state ->
            state.copy(
                tabs = state.tabs + tab,
                selectedTabId = tab.id,
                readiness = WorkspaceTerminalReadiness.Ready,
                isCreating = false,
                nextTabNumber = tabNumber + 1,
            )
        }
    }

    private fun updateTitle(root: String, tabId: Long, title: String?) {
        val normalizedTitle = title?.trim()?.takeIf { it.isNotEmpty() }
        workspaceStates.update { states ->
            val state = states[root] ?: return@update states
            if (state.tabs.none { it.id == tabId }) return@update states

            states + (root to state.copy(
                tabs = state.tabs.map { tab ->
                    if (tab.id == tabId) tab.copy(title = normalizedTitle) else tab
                },
            ))
        }
    }

    private fun markFinished(root: String, tabId: Long) {
        workspaceStates.update { states ->
            val state = states[root] ?: return@update states
            if (state.tabs.none { it.id == tabId }) return@update states

            states + (root to state.copy(
                tabs = state.tabs.map { tab ->
                    if (tab.id == tabId) tab.copy(finished = true) else tab
                },
            ))
        }
    }

    private fun currentState(root: String): WorkspaceTerminalTabsState =
        workspaceStates.value[root] ?: WorkspaceTerminalTabsState()

    private inline fun updateState(
        root: String,
        transform: (WorkspaceTerminalTabsState) -> WorkspaceTerminalTabsState,
    ) {
        workspaceStates.update { states ->
            states + (root to transform(states[root] ?: WorkspaceTerminalTabsState()))
        }
    }

    private companion object {
        const val TAG = "WorkspaceTerminalManager"
    }
}

internal data class WorkspaceTerminalTabsState(
    val tabs: List<WorkspaceTerminalTab> = emptyList(),
    val selectedTabId: Long? = null,
    val readiness: WorkspaceTerminalReadiness = WorkspaceTerminalReadiness.Loading,
    val isCreating: Boolean = false,
    val nextTabNumber: Int = 1,
)

internal data class WorkspaceTerminalTab(
    val id: Long,
    val number: Int,
    val session: TerminalSession,
    val client: WorkspaceTerminalSessionClient,
    val title: String? = null,
    val finished: Boolean = false,
)

internal enum class WorkspaceTerminalReadiness {
    Loading,
    Ready,
    NotInstalled,
}
