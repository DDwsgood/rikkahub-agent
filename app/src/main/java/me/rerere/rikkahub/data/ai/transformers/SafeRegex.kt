package me.rerere.rikkahub.data.ai.transformers

import android.util.Log
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Small bounded-time regular-expression helper for user-supplied / model-supplied
 * patterns used by the input/output transformers.
 *
 * Kotlin/Java's Regex has no match timeout. A catastrophic backtracking pattern would
 * otherwise run on the caller's coroutine thread and block generation (or the UI when
 * applied during streaming). We therefore:
 *  - cache compiled patterns (bounded LRU) so streaming ticks do not recompile;
 *  - cap the scanned input for both contains (most recent slice) and replace (skip long
 *    input rather than handing unbounded text to a user regex);
 *  - run the actual match/replace on a small bounded daemon thread pool with a short
 *    timeout. Java regex ignores interrupts, so a timed-out task may hold one of the fixed
 *    worker threads until it finishes, but the pool size/queue are bounded and timed-out
 *    patterns are circuit-broken to avoid repeated queuing;
 *  - on timeout/overload, return the conservative result (no match / original text).
 */
internal object SafeRegex {
    private const val TAG = "SafeRegex"
    private const val CACHE_CAPACITY = 256
    private const val DEFAULT_TIMEOUT_MS = 200L
    private const val WORKER_THREADS = 2
    private const val MAX_QUEUED_TASKS = 64
    internal const val MAX_MATCH_INPUT_CHARS = 32_768

    private data class CacheKey(val pattern: String, val ignoreCase: Boolean)

    private val cache = object : LinkedHashMap<CacheKey, Result<Regex>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, Result<Regex>>?): Boolean =
            size > CACHE_CAPACITY
    }
    private val timedOutPatterns = object : LinkedHashMap<CacheKey, Unit>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, Unit>?): Boolean =
            size > CACHE_CAPACITY
    }
    private val cacheLock = Any()

    private val executor = ThreadPoolExecutor(
        WORKER_THREADS,
        WORKER_THREADS,
        30L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue<Runnable>(MAX_QUEUED_TASKS),
        ThreadFactory { runnable ->
            Thread(runnable, "rikka-safe-regex").apply { isDaemon = true }
        },
        ThreadPoolExecutor.AbortPolicy(),
    ).apply {
        allowCoreThreadTimeOut(true)
    }

    fun compile(pattern: String, ignoreCase: Boolean = false): Regex? {
        val key = CacheKey(pattern, ignoreCase)
        synchronized(cacheLock) {
            if (timedOutPatterns.containsKey(key)) return null
            cache[key]?.let { return it.getOrNull() }
        }
        val options = if (ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet()
        val result = runCatching { Regex(pattern, options) }
        synchronized(cacheLock) {
            cache[key] = result
        }
        return result.onFailure {
            logWarn("Invalid regex pattern (${pattern.length} chars)", it)
        }.getOrNull()
    }

    fun contains(pattern: String, input: String, ignoreCase: Boolean = false, timeoutMs: Long = DEFAULT_TIMEOUT_MS): Boolean {
        if (pattern.isEmpty()) return false
        val key = CacheKey(pattern, ignoreCase)
        val compiled = compile(pattern, ignoreCase) ?: return false
        val bounded = if (input.length > MAX_MATCH_INPUT_CHARS) {
            input.takeLast(MAX_MATCH_INPUT_CHARS)
        } else {
            input
        }
        return try {
            runWithTimeout(
                timeoutMs = timeoutMs,
                onTimeout = { markTimedOut(key) },
            ) { compiled.containsMatchIn(bounded) } ?: false
        } catch (e: Exception) {
            logWarn("Regex match failed; treating as no-match", e)
            false
        }
    }

    /**
     * Replaces all matches of [pattern] in [input] using Kotlin's replacement syntax.
     * Returns null when the pattern is invalid, the input exceeds [MAX_MATCH_INPUT_CHARS],
     * evaluation times out/overloads, or the replacement string references a missing group;
     * callers keep the original text in that case.
     */
    fun replace(
        pattern: String,
        replacement: String,
        input: String,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): String? {
        if (pattern.isEmpty()) return input
        if (input.length > MAX_MATCH_INPUT_CHARS) {
            logWarn(
                "Regex replace skipped: input length ${input.length} exceeds $MAX_MATCH_INPUT_CHARS",
            )
            return null
        }
        val key = CacheKey(pattern, ignoreCase = false)
        val compiled = compile(pattern, ignoreCase = false) ?: return null
        return try {
            runWithTimeout(
                timeoutMs = timeoutMs,
                onTimeout = { markTimedOut(key) },
            ) { compiled.replace(input, replacement) }
        } catch (e: Exception) {
            logWarn("Regex replace failed; keeping original text", e)
            null
        }
    }

    private fun markTimedOut(key: CacheKey) {
        synchronized(cacheLock) {
            timedOutPatterns[key] = Unit
        }
    }

    private fun <T> runWithTimeout(
        timeoutMs: Long,
        onTimeout: (() -> Unit)? = null,
        block: () -> T,
    ): T? {
        val future = try {
            executor.submit(Callable<T> { block() })
        } catch (e: RejectedExecutionException) {
            logWarn("Regex worker pool saturated; using safe fallback", e)
            return null
        }
        return try {
            future.get(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            // Java regex cannot be force-stopped safely. The fixed worker pool bounds how many
            // abandoned tasks can exist, and the timed-out pattern is circuit-broken so it is
            // not queued again. Callers receive the safe fallback immediately.
            future.cancel(true)
            logWarn("Regex evaluation timed out after ${timeoutMs}ms")
            onTimeout?.invoke()
            null
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        } catch (e: InterruptedException) {
            future.cancel(true)
            Thread.currentThread().interrupt()
            throw e
        }
    }

    private fun logWarn(message: String, error: Throwable? = null) {
        // android.util.Log is not available in plain JVM unit tests; never let logging fail
        // the safe fallback path.
        runCatching {
            if (error != null) Log.w(TAG, message, error) else Log.w(TAG, message)
        }
    }

    internal fun poolThreadCountForTest(): Int = executor.poolSize
}
