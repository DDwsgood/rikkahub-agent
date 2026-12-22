package me.rerere.rikkahub.service

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import me.rerere.rikkahub.R

/**
 * Pure reference-counting state for [AgentOverlay]. Legacy callers use acquire/release
 * (one reference per generation flow); newer callers can key references by a token
 * (conversation id) so repeated show calls for the same owner are idempotent.
 * The overlay is hidden only when the last active reference is released.
 */
internal class OverlayRefCounter {
    private var legacyActive = 0
    private val tokens = mutableSetOf<String>()

    @Synchronized
    fun acquire(): Boolean {
        legacyActive++
        return true
    }

    @Synchronized
    fun acquire(token: String): Boolean = tokens.add(token)

    /** Returns true only when a legacy reference was actually released and nothing remains. */
    @Synchronized
    fun release(): Boolean {
        if (legacyActive <= 0) return false
        legacyActive--
        return isEmptyLocked()
    }

    /** Returns true only when [token] was actually held and its release emptied the counter. */
    @Synchronized
    fun release(token: String): Boolean {
        if (!tokens.remove(token)) return false
        return isEmptyLocked()
    }

    @Synchronized
    fun isEmpty(): Boolean = isEmptyLocked()

    private fun isEmptyLocked(): Boolean = legacyActive == 0 && tokens.isEmpty()

    @Synchronized
    internal fun activeCountForTest(): Int = legacyActive + tokens.size
}

/**
 * Compact working-status icon anchored to the right edge at 25% of the screen height
 * while one or more agent generation turns are active. Uses TYPE_APPLICATION_OVERLAY with
 * FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE so tapping it performs no action and never
 * intercepts user gestures. No-ops silently if SYSTEM_ALERT_WINDOW is not granted.
 */
object AgentOverlay {
    private const val TAG = "AgentOverlay"
    private const val VERTICAL_POSITION_FRACTION = 0.25f
    private const val BADGE_SIZE_DP = 32f
    private const val ICON_SIZE_DP = 18f
    private const val RIGHT_MARGIN_DP = 6f

    @Volatile private var view: View? = null
    @Volatile private var pulseAnimator: ObjectAnimator? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val refCounter = OverlayRefCounter()

    fun canShow(context: Context): Boolean = Settings.canDrawOverlays(context)

    fun show(context: Context, text: String = "The agent is working") {
        val app = context.applicationContext
        if (!canShow(app)) {
            Log.d(TAG, "show: SYSTEM_ALERT_WINDOW not granted, no-op")
            return
        }
        mainHandler.post {
            refCounter.acquire()
            showInternal(app, text)
        }
    }

    /** Token-keyed show; repeated calls for the same token do not add extra references. */
    fun showWithToken(context: Context, token: String, text: String = "The agent is working") {
        val app = context.applicationContext
        if (!canShow(app)) {
            Log.d(TAG, "showWithToken: SYSTEM_ALERT_WINDOW not granted, no-op")
            return
        }
        mainHandler.post {
            refCounter.acquire(token)
            showInternal(app, text)
        }
    }

    fun hide(context: Context) {
        val app = context.applicationContext
        mainHandler.post {
            if (refCounter.release()) {
                hideInternal(app)
            }
        }
    }

    fun hideWithToken(context: Context, token: String) {
        val app = context.applicationContext
        mainHandler.post {
            if (refCounter.release(token)) {
                hideInternal(app)
            }
        }
    }

    @SuppressLint("RtlHardcoded")
    private fun showInternal(app: Context, text: String) {
        val existing = view
        if (existing != null) {
            existing.contentDescription = text
            return
        }
        val wm = app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val density = app.resources.displayMetrics.density
        val badgeSizePx = (BADGE_SIZE_DP * density).toInt()
        val iconSizePx = (ICON_SIZE_DP * density).toInt()
        val rightMarginPx = (RIGHT_MARGIN_DP * density).toInt()

        val iconView = ImageView(app).apply {
            setImageResource(R.drawable.small_icon)
            setColorFilter(Color.WHITE)
            scaleType = ImageView.ScaleType.FIT_CENTER
            isClickable = false
            isFocusable = false
        }
        val container = FrameLayout(app).apply {
            contentDescription = text
            isClickable = false
            isFocusable = false
            isLongClickable = false
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xCC202020.toInt())
                setStroke((1 * density).toInt().coerceAtLeast(1), 0x44FFFFFF)
            }
            addView(
                iconView,
                FrameLayout.LayoutParams(iconSizePx, iconSizePx, Gravity.CENTER),
            )
        }

        val screenHeightPx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            wm.currentWindowMetrics.bounds.height()
        } else {
            @Suppress("DEPRECATION")
            app.resources.displayMetrics.heightPixels
        }

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val params = WindowManager.LayoutParams(
            badgeSizePx,
            badgeSizePx,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            android.graphics.PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.RIGHT
            x = rightMarginPx
            y = (screenHeightPx * VERTICAL_POSITION_FRACTION - badgeSizePx / 2f).toInt().coerceAtLeast(0)
        }
        try {
            wm.addView(container, params)
            view = container
            pulseAnimator = ObjectAnimator.ofFloat(iconView, View.ALPHA, 1f, 0.45f).apply {
                duration = 900L
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                start()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "addView failed", t)
        }
    }

    private fun hideInternal(app: Context) {
        pulseAnimator?.cancel()
        pulseAnimator = null
        val v = view ?: return
        view = null
        val wm = app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        try {
            wm.removeViewImmediate(v)
        } catch (t: Throwable) {
            Log.w(TAG, "removeView failed", t)
        }
    }
}
