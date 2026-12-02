package io.github.akane599.umbra

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.provider.Settings
import android.util.Log
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager

/**
 * Full-screen touch shield shown while the panel is off. Keeps pocket/accidental touches from
 * reaching the app underneath, optionally turns the panel back on with a double tap when
 * [onDoubleTap] is set, and in [blackout] (Stealth) mode paints pure 0-nit AMOLED black at
 * minimum brightness even above the lock screen so zero frames ever flash on wake.
 */
class TouchShield(
    private val context: Context,
    private val blackout: Boolean = false,
    private val onDoubleTap: (() -> Unit)? = null,
) {

    private val wm = context.getSystemService(WindowManager::class.java)
    private var view: View? = null

    val isShowing get() = view != null

    @Suppress("DEPRECATION")
    @SuppressLint("ClickableViewAccessibility")
    fun show(): Boolean {
        if (view != null) return true
        if (!Settings.canDrawOverlays(context)) return false

        val detector = onDoubleTap?.let { callback ->
            GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent) = true
                override fun onDoubleTap(e: MotionEvent): Boolean {
                    callback()
                    return true
                }
            })
        }
        val v = View(context).apply {
            setBackgroundColor(if (blackout) Color.BLACK else 0)
            setOnTouchListener { _, ev ->
                detector?.onTouchEvent(ev)
                true
            }
        }
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        if (blackout) {
            flags = flags or WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags,
            if (blackout) PixelFormat.OPAQUE else PixelFormat.TRANSLUCENT,
        ).apply {
            title = if (blackout) "Umbra stealth blackout" else "Umbra touch shield"
            if (blackout) screenBrightness = 0.0f
            // No FLAG_ALT_FOCUSABLE_IM here (unlike the lock): with FLAG_NOT_FOCUSABLE it would make this window
            // the keyboard's layering target and lift an open keyboard above the shield.
            coverWholeDisplay()
        }
        return try {
            wm.addView(v, lp)
            view = v
            true
        } catch (t: Throwable) {
            Log.w("TouchShield", "failed to add overlay", t)
            false
        }
    }

    fun hide() {
        val v = view ?: return
        view = null
        try {
            wm.removeViewImmediate(v)
        } catch (_: Throwable) {
        }
    }
}
