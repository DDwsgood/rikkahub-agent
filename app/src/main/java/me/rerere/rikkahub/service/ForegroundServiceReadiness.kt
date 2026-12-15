package me.rerere.rikkahub.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Coordinates an asynchronous Android foreground-service promotion with work that must not
 * start until the process has actually entered foreground-service state.
 */
internal class ForegroundServiceReadiness {
    private val lock = Any()
    private var requested = false
    private var retryAllowed = false
    private var owner: Any? = null
    private var ready = CompletableDeferred(false)

    /** Only the first caller should ask Android to start or re-promote the service. */
    fun requestStart(): Boolean = synchronized(lock) {
        if (requested && !retryAllowed) return@synchronized false
        if (!requested) ready = CompletableDeferred()
        retryAllowed = false
        requested = true
        true
    }

    fun markReady(service: Any = Unit) {
        synchronized(lock) {
            if (!requested) return
            retryAllowed = false
            owner = service
            ready.complete(true)
        }
    }

    fun markUnavailable(service: Any? = null) {
        synchronized(lock) {
            // A previous instance may be destroyed after a new start was requested.
            if (service != null && owner !== service) return
            owner = null
            requested = false
            if (!ready.complete(false)) ready = CompletableDeferred(false)
        }
    }

    fun requestStop() = markUnavailable()

    suspend fun awaitReady(timeoutMillis: Long): Boolean {
        val signal = synchronized(lock) { ready }
        return withTimeoutOrNull(timeoutMillis.coerceAtLeast(1L)) {
            signal.await()
        } ?: synchronized(lock) {
            // A delayed promotion is still accepted, but a lost command must not block retries.
            if (ready === signal && !signal.isCompleted) retryAllowed = true
            false
        }
    }
}
