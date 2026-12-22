package me.rerere.rikkahub.ui.pages.extensions.workspace

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Serializes install claims by workspace while keeping different install kinds distinct.
 *
 * Multiple UI entry points (onboarding, hub sheet, workspace detail) can target the same
 * workspace with different caller keys. Claims for the same workspace and [Kind] join the
 * existing slot so the UI observes the same state and no duplicate job runs. Claims for a
 * different kind are queued behind the current slot instead of being silently dropped;
 * coordinators suspend in [awaitTurn] until their slot becomes the head of every workspace
 * queue it is registered for. Caller keys are tracked individually so one UI cannot start two
 * jobs for itself.
 */
internal class WorkspaceInstallScheduler {

    enum class Kind { CORE, TOOLCHAIN, ROOTFS }

    class Slot internal constructor(
        val ownerKey: String,
        val kind: Kind,
        var workspaceKey: String,
    ) {
        val keys: LinkedHashSet<String> = linkedSetOf(ownerKey)
        val claimedWorkspaceKeys: LinkedHashSet<String> = linkedSetOf(workspaceKey)
        internal var mergedInto: Slot? = null
        internal var turnWaiter: CompletableDeferred<Unit>? = null
    }

    sealed interface Claim {
        data object Ignored : Claim
        data class Started(val slot: Slot) : Claim
        data class Queued(val slot: Slot) : Claim
        data class Joined(val slot: Slot) : Claim
    }

    private val lock = Any()
    private val _states = MutableStateFlow<Map<String, WorkspaceInstallCoordinator.InstallState>>(emptyMap())
    val states: StateFlow<Map<String, WorkspaceInstallCoordinator.InstallState>> = _states.asStateFlow()

    private val activeByKey = mutableMapOf<String, Slot>()
    private val workspaceQueues = mutableMapOf<String, MutableList<Slot>>()

    fun claim(key: String, workspaceKey: String, kind: Kind): Claim = synchronized(lock) {
        if (key in activeByKey) return Claim.Ignored
        val queue = workspaceQueues.getOrPut(workspaceKey) { mutableListOf() }
        queue.firstOrNull { it.kind == kind && it.mergedInto == null }?.let { existing ->
            joinSlotLocked(existing, key)
            return Claim.Joined(existing)
        }
        val slot = Slot(ownerKey = key, kind = kind, workspaceKey = workspaceKey)
        val wasEmpty = queue.isEmpty()
        activeByKey[key] = slot
        queue.add(slot)
        _states.update { it + (key to initialState(kind)) }
        refreshReadyLocked()
        if (wasEmpty) Claim.Started(slot) else Claim.Queued(slot)
    }

    /**
     * Binds a slot initially claimed by a synthetic workspace key (e.g. "create the main
     * workspace") to the concrete workspace id. The synthetic key stays aliased while the job
     * is active so a concurrent "create main workspace" request joins or queues behind it.
     *
     * A same-kind slot already installed on the concrete workspace is merged into (returns
     * false), preserving dedupe. A different-kind slot is queued behind the existing job
     * (returns true) so it still executes once its turn arrives.
     */
    fun bindWorkspace(slot: Slot, workspaceId: String): Boolean = synchronized(lock) {
        if (slot.mergedInto != null || activeByKey[slot.ownerKey] !== slot) return false
        if (workspaceId in slot.claimedWorkspaceKeys) return true
        val queue = workspaceQueues[workspaceId]
        val sameKind = queue?.firstOrNull {
            it !== slot && it.kind == slot.kind && it.mergedInto == null
        }
        if (sameKind != null) {
            mergeSlotIntoLocked(source = slot, target = sameKind)
            return false
        }
        slot.workspaceKey = workspaceId
        slot.claimedWorkspaceKeys.add(workspaceId)
        workspaceQueues.getOrPut(workspaceId) { mutableListOf() }.add(slot)
        refreshReadyLocked()
        true
    }

    /**
     * Suspends until [slot] is the head of every workspace queue it participates in. Returns
     * false when the slot was merged into another slot or is no longer registered (e.g. it
     * was cancelled while waiting).
     */
    suspend fun awaitTurn(slot: Slot): Boolean {
        while (true) {
            val wait = synchronized(lock) {
                if (slot.mergedInto != null) return false
                if (activeByKey[slot.ownerKey] !== slot) return false
                if (isReadyLocked(slot)) return true
                slot.turnWaiter ?: CompletableDeferred<Unit>().also { slot.turnWaiter = it }
            }
            try {
                wait.await()
            } catch (e: CancellationException) {
                synchronized(lock) {
                    if (slot.turnWaiter === wait) slot.turnWaiter = null
                }
                throw e
            }
        }
    }

    fun update(key: String, transform: (WorkspaceInstallCoordinator.InstallState) -> WorkspaceInstallCoordinator.InstallState) {
        synchronized(lock) {
            val slot = activeByKey[key]
            if (slot != null) {
                val base = _states.value[slot.ownerKey] ?: initialState(slot.kind)
                val next = transform(base)
                _states.update { states ->
                    var updated = states
                    slot.keys.forEach { member ->
                        updated = updated + (member to next)
                    }
                    updated
                }
            } else {
                _states.update { states ->
                    val current = states[key] ?: WorkspaceInstallCoordinator.InstallState()
                    states + (key to transform(current))
                }
            }
        }
    }

    fun finish(slot: Slot) {
        synchronized(lock) {
            if (slot.mergedInto != null) return
            slot.claimedWorkspaceKeys.forEach { key ->
                val queue = workspaceQueues[key] ?: return@forEach
                queue.removeAll { it === slot }
                if (queue.isEmpty()) workspaceQueues.remove(key)
            }
            slot.keys.forEach { key ->
                if (activeByKey[key] === slot) activeByKey.remove(key)
            }
            slot.turnWaiter?.let { waiter ->
                slot.turnWaiter = null
                waiter.complete(Unit)
            }
            refreshReadyLocked()
        }
    }

    fun isRunning(key: String): Boolean = synchronized(lock) { key in activeByKey }

    fun isWorkspaceRunning(workspaceKey: String): Boolean =
        synchronized(lock) { workspaceQueues[workspaceKey]?.isNotEmpty() == true }

    private fun joinSlotLocked(existing: Slot, key: String) {
        existing.keys.add(key)
        activeByKey[key] = existing
        val existingState = _states.value[existing.ownerKey] ?: initialState(existing.kind)
        _states.update { it + (key to existingState) }
    }

    private fun mergeSlotIntoLocked(source: Slot, target: Slot) {
        source.mergedInto = target
        val targetState = _states.value[target.ownerKey] ?: initialState(target.kind)
        source.keys.forEach { key ->
            target.keys.add(key)
            activeByKey[key] = target
        }
        _states.update { states ->
            var next = states
            source.keys.forEach { key -> next = next + (key to targetState) }
            next
        }
        source.claimedWorkspaceKeys.forEach { workspaceKey ->
            target.claimedWorkspaceKeys.add(workspaceKey)
            val queue = workspaceQueues[workspaceKey] ?: return@forEach
            replaceSlotInQueueLocked(queue, source, target)
        }
        source.turnWaiter?.let { waiter ->
            source.turnWaiter = null
            waiter.complete(Unit)
        }
        refreshReadyLocked()
    }

    private fun replaceSlotInQueueLocked(queue: MutableList<Slot>, old: Slot, new: Slot) {
        val oldIndex = queue.indexOfFirst { it === old }
        if (oldIndex < 0) return
        queue.removeAt(oldIndex)
        if (queue.none { it === new }) {
            queue.add(oldIndex.coerceAtMost(queue.size), new)
        }
    }

    private fun isReadyLocked(slot: Slot): Boolean {
        if (slot.mergedInto != null) return false
        if (slot.claimedWorkspaceKeys.isEmpty()) return false
        return slot.claimedWorkspaceKeys.all { key ->
            workspaceQueues[key]?.firstOrNull() === slot
        }
    }

    private fun refreshReadyLocked() {
        val slots = activeByKey.values.toSet()
        for (slot in slots) {
            if (slot.mergedInto != null) {
                slot.turnWaiter?.let { waiter ->
                    slot.turnWaiter = null
                    waiter.complete(Unit)
                }
                continue
            }
            val waiter = slot.turnWaiter ?: continue
            if (activeByKey[slot.ownerKey] !== slot || isReadyLocked(slot)) {
                slot.turnWaiter = null
                waiter.complete(Unit)
            }
        }
    }

    private fun initialState(kind: Kind): WorkspaceInstallCoordinator.InstallState = when (kind) {
        Kind.CORE, Kind.ROOTFS -> WorkspaceInstallCoordinator.InstallState(installingCore = true)
        Kind.TOOLCHAIN -> WorkspaceInstallCoordinator.InstallState(installingToolchain = true)
    }
}
