package me.rerere.rikkahub.ui.overlay

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Rect
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.Dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import kotlinx.coroutines.flow.collectLatest
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

private const val TAG = "OverlayWindow"
private const val SHOW_DURATION_MILLIS = 200
private const val HIDE_DURATION_MILLIS = 150
private const val SETTLE_DURATION_MILLIS = 200L

fun canDrawOverlays(context: Context): Boolean = Settings.canDrawOverlays(context)

/**
 * 屏幕上避开系统栏和刘海的区域，屏幕坐标。
 * R 以下没有屏幕级 insets 的公开入口：顶部用状态栏高度，右下用不含导航栏的应用区域。
 */
fun overlaySafeArea(context: Context): Rect {
    val wm = context.getSystemService(WindowManager::class.java)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        val metrics = wm.currentWindowMetrics
        val insets = metrics.windowInsets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        val bounds = metrics.bounds
        return Rect(
            bounds.left + insets.left,
            bounds.top + insets.top,
            bounds.right - insets.right,
            bounds.bottom - insets.bottom,
        )
    }
    val appSize = Point()
    @Suppress("DEPRECATION")
    wm.defaultDisplay.getSize(appSize)
    return Rect(0, statusBarHeight(context), appSize.x, appSize.y)
}

@SuppressLint("DiscouragedApi", "InternalInsetResource")
private fun statusBarHeight(context: Context): Int {
    val id = context.resources.getIdentifier("status_bar_height", "dimen", "android")
    return if (id > 0) context.resources.getDimensionPixelSize(id) else 0
}

enum class OverlayEdge { Left, Right }

/** 贴边位置：贴哪条边，以及窗口中心在安全区里的纵向位置（0 是顶端，1 是底端），旋转屏幕后按比例还原 */
data class OverlayDock(val edge: OverlayEdge, val verticalBias: Float)

sealed interface OverlayPlacement {
    data class Top(val offset: Dp) : OverlayPlacement

    /** 可拖动，松手后吸附到近的一边 */
    class EdgeDocked(
        val margin: Dp,
        val initial: OverlayDock,
        val onDockChanged: (OverlayDock) -> Unit,
    ) : OverlayPlacement
}

enum class OverlayAnimation { Fade, Scale }

/**
 * 把一段 Compose 内容挂成系统悬浮窗（TYPE_APPLICATION_OVERLAY），需要悬浮窗权限，只能在主线程使用。
 *
 * 窗口从不设成 GONE：Android 10 及以下 WMS 不给 GONE 的窗口布局，frame 是 0，
 * ViewRootImpl 按 frame 重新测量 wrap_content 的内容，内容会被量成 0×0，之后再也撑不开（#2466）。
 * - 刚挂上时窗口是 VISIBLE，但在第一次定位之前透明且不接收触摸，不会先闪现在左上角
 * - 隐藏时退场动画放完再设成 INVISIBLE：仍然参与布局，但没有 surface，也不接收触摸和焦点
 * - 内容一直留在组合里，显示和隐藏只用 graphicsLayer 做动画，面板里输入到一半的文字不会丢
 *
 * 生命周期：显示时 RESUMED，隐藏时 STARTED，[dispose] 后 DESTROYED。
 *
 * 逻辑移植自上游 ui 模块的 `me.rerere.ui.overlay.OverlayWindow`
 * （dd4325200 + f635764d4），放在 app 模块内并补充权限撤销/窗口被系统移除时的降级处理。
 */
class OverlayWindow(
    context: Context,
    private val placement: OverlayPlacement,
    private val animation: OverlayAnimation = OverlayAnimation.Fade,
    focusable: Boolean = false,
    private val onBackPressed: (() -> Boolean)? = null,
    content: @Composable () -> Unit,
) {
    private val context = context.applicationContext
    private val wm = this.context.getSystemService(WindowManager::class.java)
    private val density = this.context.resources.displayMetrics.density
    private val owner = OverlayOwner()
    private val root = OverlayRootView(this.context)

    private val params = WindowManager.LayoutParams().apply {
        type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        format = PixelFormat.TRANSLUCENT
        width = if (placement is OverlayPlacement.Top) WindowManager.LayoutParams.MATCH_PARENT else WindowManager.LayoutParams.WRAP_CONTENT
        height = WindowManager.LayoutParams.WRAP_CONTENT
        flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        if (!focusable) flags = flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
        // 坐标统一按屏幕算：R 起不让系统按系统栏缩小父 frame，R 以下靠 FLAG_LAYOUT_IN_SCREEN
        gravity = Gravity.TOP or Gravity.LEFT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) fitInsetsTypes = 0
    }

    private var attached = false
    private var disposed = false

    private var positioned = false

    private var targetVisible by mutableStateOf(false)

    private var dock = (placement as? OverlayPlacement.EdgeDocked)?.initial
    private var dragging = false
    private var settleAnimator: ValueAnimator? = null

    var alpha: Float = 1f
        set(value) {
            field = value
            commitParams()
        }

    var touchable: Boolean = true
        set(value) {
            field = value
            commitParams()
        }

    val isShowing: Boolean get() = targetVisible

    init {
        root.setViewTreeLifecycleOwner(owner)
        root.setViewTreeViewModelStoreOwner(owner)
        root.setViewTreeSavedStateRegistryOwner(owner)
        root.addView(
            ComposeView(this.context).apply {
                setContent { AnimatedContent(content) }
            }
        )
        root.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) place()
        }
    }

    fun show() {
        if (disposed) return
        if (!canDrawOverlays(context)) {
            Log.w(TAG, "show ignored: overlay permission is not granted")
            return
        }
        if (!attached) {
            placeWithoutSize()
            commitParams(update = false)
            try {
                wm.addView(root, params)
                attached = true
            } catch (e: WindowManager.BadTokenException) {
                Log.e(TAG, "addView failed", e)
                return
            } catch (e: SecurityException) {
                Log.e(TAG, "addView failed", e)
                return
            } catch (e: RuntimeException) {
                // InvalidDisplayException and vendor WindowManager failures should
                // degrade to "no overlay" instead of crashing the calling screen.
                Log.e(TAG, "addView failed", e)
                return
            }
        }
        root.visibility = View.VISIBLE
        owner.moveTo(Lifecycle.State.RESUMED)
        targetVisible = true
    }

    fun hide() {
        if (disposed || !attached) return
        owner.moveTo(Lifecycle.State.STARTED)
        targetVisible = false
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        settleAnimator?.cancel()
        settleAnimator = null
        dragging = false
        targetVisible = false
        if (attached) {
            try {
                wm.removeViewImmediate(root)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "removeView failed", e)
            } catch (e: SecurityException) {
                // Permission was revoked before cleanup; the system already removed the window.
                Log.w(TAG, "removeView failed", e)
            } catch (e: RuntimeException) {
                Log.w(TAG, "removeView failed", e)
            }
            attached = false
        }
        owner.destroy()
    }

    @Composable
    private fun AnimatedContent(content: @Composable () -> Unit) {
        val progress = remember { Animatable(0f) }
        LaunchedEffect(Unit) {
            snapshotFlow { targetVisible }.collectLatest { visible ->
                if (visible) {
                    progress.animateTo(1f, tween(SHOW_DURATION_MILLIS))
                } else {
                    progress.animateTo(0f, tween(HIDE_DURATION_MILLIS))
                    onHidden()
                }
            }
        }
        Box(
            modifier = Modifier.graphicsLayer {
                alpha = progress.value
                if (animation == OverlayAnimation.Scale) {
                    val scale = 0.6f + 0.4f * progress.value
                    scaleX = scale
                    scaleY = scale
                }
            }
        ) {
            content()
        }
    }

    private fun onHidden() {
        if (!disposed && attached && !targetVisible) root.visibility = View.INVISIBLE
    }

    private fun placeWithoutSize() {
        when (placement) {
            is OverlayPlacement.Top -> {
                params.x = 0
                params.y = overlaySafeArea(context).top + px(placement.offset)
                positioned = true
            }

            is OverlayPlacement.EdgeDocked -> Unit
        }
    }

    private fun place() {
        if (disposed || dragging || settleAnimator != null) return
        when (placement) {
            is OverlayPlacement.Top -> {
                placeWithoutSize()
                commitParams()
            }

            is OverlayPlacement.EdgeDocked -> {
                val w = root.width
                val h = root.height
                if (w <= 0 || h <= 0) return
                val dock = dock ?: return
                val safe = overlaySafeArea(context)
                val margin = px(placement.margin)
                params.x = dockedX(dock.edge, margin, safe.left, safe.right, w)
                params.y = dockedY(dock.verticalBias, safe.top, safe.bottom, h)
                positioned = true
                commitParams()
            }
        }
    }

    private fun commitParams(update: Boolean = true) {
        params.alpha = overlayWindowAlpha(positioned, alpha)
        params.flags = if (overlayWindowTouchable(positioned, touchable)) {
            params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        } else {
            params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        if (update && attached) {
            try {
                wm.updateViewLayout(root, params)
            } catch (e: SecurityException) {
                // Overlay permission was revoked while the window was attached.
                Log.w(TAG, "updateViewLayout failed", e)
            } catch (e: RuntimeException) {
                // View may already have been detached by the system.
                Log.w(TAG, "updateViewLayout failed", e)
            }
        }
    }

    private fun px(dp: Dp): Int = (dp.value * density).roundToInt()

    private val touchSlop = ViewConfiguration.get(this.context).scaledTouchSlop
    private var downRawX = 0f
    private var downRawY = 0f
    private var downX = 0
    private var downY = 0

    // 读安全区在 R 起要向 WMS 跨进程取 insets，拖动期间只在按下时读一次
    private var dragSafeArea = Rect()

    /** 返回 true 表示由窗口自己处理这次触摸（已经开始拖动） */
    private fun handleDrag(ev: MotionEvent): Boolean {
        val placement = placement as? OverlayPlacement.EdgeDocked ?: return false
        if (!positioned) return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                settleAnimator?.cancel()
                settleAnimator = null
                downRawX = ev.rawX
                downRawY = ev.rawY
                downX = params.x
                downY = params.y
                dragSafeArea = overlaySafeArea(context)
                dragging = false
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = ev.rawX - downRawX
                val dy = ev.rawY - downRawY
                if (!dragging && hypot(dx, dy) > touchSlop) dragging = true
                if (dragging) {
                    val safe = dragSafeArea
                    params.x = dragWindowX(downX, dx, root.width, safe.left, safe.right)
                    params.y = dragWindowY(downY, dy, root.height, safe.top, safe.bottom)
                    commitParams()
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragging) {
                    dragging = false
                    settle(placement)
                    return true
                }
            }
        }
        return dragging
    }

    private fun settle(placement: OverlayPlacement.EdgeDocked) {
        val safe = dragSafeArea
        val w = root.width
        val h = root.height
        val newDock = resolveDock(
            x = params.x,
            y = params.y,
            windowWidth = w,
            windowHeight = h,
            safeLeft = safe.left,
            safeTop = safe.top,
            safeRight = safe.right,
            safeBottom = safe.bottom,
        )
        val margin = px(placement.margin)
        val targetX = dockedX(newDock.edge, margin, safe.left, safe.right, w)
        val startX = params.x
        dock = newDock
        if (abs(targetX - startX) <= 1) {
            params.x = targetX
            commitParams()
            placement.onDockChanged(newDock)
            return
        }
        settleAnimator = ValueAnimator.ofInt(startX, targetX).apply {
            duration = SETTLE_DURATION_MILLIS
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                if (disposed) return@addUpdateListener
                params.x = it.animatedValue as Int
                commitParams()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: android.animation.Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: android.animation.Animator) {
                    settleAnimator = null
                    if (!cancelled && !disposed) placement.onDockChanged(newDock)
                }
            })
            start()
        }
    }

    @SuppressLint("ViewConstructor")
    private inner class OverlayRootView(context: Context) : FrameLayout(context) {
        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean = handleDrag(ev)

        // 内容没接住的 DOWN（比如落在透明边距上）会直接到这里，接住它才能收到后续的 MOVE
        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(ev: MotionEvent): Boolean {
            if (placement !is OverlayPlacement.EdgeDocked) return super.onTouchEvent(ev)
            handleDrag(ev)
            return true
        }

        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
                if (onBackPressed?.invoke() == true) return true
            }
            return super.dispatchKeyEvent(event)
        }

        override fun onConfigurationChanged(newConfig: Configuration) {
            super.onConfigurationChanged(newConfig)
            // 旋转后安全区变了，按保存的贴边位置重新摆
            post { place() }
        }

        override fun onDetachedFromWindow() {
            super.onDetachedFromWindow()
            if (!disposed) {
                // The system can remove the overlay (e.g. permission revoked) without
                // dispose() being called. Mark it detached so a later show() can re-add it.
                attached = false
                dragging = false
                settleAnimator?.cancel()
                settleAnimator = null
            }
        }
    }
}

/** 悬浮窗自己的 Lifecycle / ViewModelStore / SavedState owner，跟窗口同生共死 */
private class OverlayOwner : LifecycleOwner, ViewModelStoreOwner, SavedStateRegistryOwner {
    private val registry = LifecycleRegistry(this)
    private val savedStateController = SavedStateRegistryController.create(this)
    private val store = ViewModelStore()

    override val lifecycle: Lifecycle get() = registry
    override val viewModelStore: ViewModelStore get() = store
    override val savedStateRegistry: SavedStateRegistry get() = savedStateController.savedStateRegistry

    init {
        savedStateController.performAttach()
        savedStateController.performRestore(null)
        registry.currentState = Lifecycle.State.CREATED
    }

    fun moveTo(state: Lifecycle.State) {
        if (registry.currentState == Lifecycle.State.DESTROYED) return
        registry.currentState = state
    }

    fun destroy() {
        if (registry.currentState == Lifecycle.State.DESTROYED) return
        registry.currentState = Lifecycle.State.DESTROYED
        store.clear()
    }
}
