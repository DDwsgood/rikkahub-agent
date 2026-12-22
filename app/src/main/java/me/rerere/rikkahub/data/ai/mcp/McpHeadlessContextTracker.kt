package me.rerere.rikkahub.data.ai.mcp

import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

/**
 * Tracks which egress policy (headless = no loopback, interactive = loopback allowed for
 * Termux/mcp-proxy) each MCP server connection must use.
 *
 * - [markPending] lets an MCP control tool record the caller's context before persisting a
 *   settings change, so the settings-flow reconciler cannot race ahead and connect with the
 *   default interactive client.
 * - [setActive] records the context used by the latest connection; transport-triggered
 *   reconnects and token-refresh reconnects reuse that context instead of silently falling
 *   back to interactive mode.
 */
internal class McpHeadlessContextTracker {
    private val pending = ConcurrentHashMap<Uuid, Boolean>()
    private val active = ConcurrentHashMap<Uuid, Boolean>()

    fun markPending(serverId: Uuid, headless: Boolean) {
        pending[serverId] = headless
    }

    fun consumePending(serverId: Uuid): Boolean? = pending.remove(serverId)

    fun setActive(serverId: Uuid, headless: Boolean) {
        active[serverId] = headless
    }

    fun headlessFor(serverId: Uuid): Boolean = active[serverId] ?: false

    fun clearActive(serverId: Uuid) {
        active.remove(serverId)
    }

    fun clear(serverId: Uuid) {
        pending.remove(serverId)
        active.remove(serverId)
    }

    /**
     * Drops active contexts for servers no longer present in the current settings snapshot.
     *
     * Pending intents are deliberately NOT pruned here: control tools call [markPending]
     * immediately before persisting a settings update, so a concurrent reconcile of an older
     * settings emission legitimately does not contain the new/not-yet-enabled server id yet.
     * Pruning pending in that window would silently fall back to the interactive client for
     * the first connection. Pending entries are consumed by the matching connection/reconcile
     * or explicitly cleared by [clear] on remove.
     */
    fun retainOnly(activeServerIds: Set<Uuid>) {
        active.keys.toList().forEach { if (it !in activeServerIds) active.remove(it) }
    }
}
