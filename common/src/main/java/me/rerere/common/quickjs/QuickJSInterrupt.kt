package me.rerere.common.quickjs

import com.whl.quickjs.wrapper.QuickJSContext
import java.io.Closeable
import java.lang.reflect.Field

/**
 * Cooperative interrupt control for a [QuickJSContext] created by the upstream
 * `wang.harlon.quickjs:wrapper-android` artifact.
 *
 * The 3.2.3 wrapper has no public interrupt API, but its native library exports the
 * standard `JS_SetInterruptHandler` symbol and [QuickJSContext] keeps its `JSRuntime*`
 * in a private `long runtime` field. [QuickJSInterrupt] binds that symbol through a tiny
 * JNI shim (see `common/src/main/cpp/quickjs_interrupt.c`) and flips an atomic flag from
 * another thread. QuickJS polls the handler inside its bytecode loop and throws an
 * uncatchable "interrupted" error, so a pure-JS `while (true) {}` unwinds promptly and
 * the worker can run `qjs.destroy()` and exit instead of leaking a thread and native heap.
 *
 * All calls are best-effort: if the native library or symbol cannot be loaded (for
 * example on a JVM unit-test classpath without the Android AAR), [install] returns null
 * and callers fall back to their existing cancellation path.
 */
class QuickJSInterruptHandle internal constructor(
    private val runtimePtr: Long,
    initialState: Long,
) : Closeable {
    private val lock = Any()
    private var state: Long = initialState

    /** Ask QuickJS to abort the currently running script. Safe to call from any thread. */
    fun requestInterrupt() {
        synchronized(lock) {
            val current = state
            if (current != 0L) {
                runCatching { QuickJSInterrupt.requestInterruptNative(current) }
            }
        }
    }

    /** Detach the native handler and free its state. Must be called before `qjs.destroy()`. */
    override fun close() {
        synchronized(lock) {
            val current = state
            if (current == 0L) return
            state = 0L
            runCatching { QuickJSInterrupt.uninstallNative(runtimePtr, current) }
        }
    }
}

object QuickJSInterrupt {
    @Volatile
    private var nativeLoadAttempted = false
    @Volatile
    private var nativeAvailable = false

    private val runtimeField: Field? by lazy {
        runCatching {
            QuickJSContext::class.java.getDeclaredField("runtime").apply { isAccessible = true }
        }.getOrNull()
    }

    @Synchronized
    private fun ensureNativeLoaded(): Boolean {
        if (nativeLoadAttempted) return nativeAvailable
        nativeLoadAttempted = true
        nativeAvailable = runCatching {
            System.loadLibrary("riq_quickjs_interrupt")
            true
        }.getOrDefault(false)
        return nativeAvailable
    }

    /**
     * Installs an interrupt handler on [context]'s runtime. Returns null when the native
     * shim is unavailable or the runtime pointer cannot be resolved; callers must treat
     * that as "no cooperative interrupt" and still keep their timeout/cleanup path.
     */
    fun install(context: QuickJSContext): QuickJSInterruptHandle? {
        if (!ensureNativeLoaded()) return null
        val runtime = runCatching {
            runtimeField?.getLong(context)
        }.getOrNull() ?: return null
        if (runtime == 0L) return null
        val state = runCatching { nativeInstall(runtime) }.getOrNull() ?: return null
        if (state == 0L) return null
        return QuickJSInterruptHandle(runtime, state)
    }

    internal fun requestInterruptNative(statePtr: Long) = nativeRequestInterrupt(statePtr)

    internal fun uninstallNative(runtimePtr: Long, statePtr: Long) =
        nativeUninstall(runtimePtr, statePtr)

    private external fun nativeInstall(runtimePtr: Long): Long

    private external fun nativeRequestInterrupt(statePtr: Long)

    private external fun nativeUninstall(runtimePtr: Long, statePtr: Long)
}
