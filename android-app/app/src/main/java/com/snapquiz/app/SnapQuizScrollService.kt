package com.snapquiz.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.graphics.Path
import android.os.Build
import android.provider.Settings
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent

/**
 * Privacy-minimal AccessibilityService used ONLY to dispatch smooth vertical
 * scroll gestures when the user explicitly triggers "滚屏截全图".
 *
 * canRetrieveWindowContent is strictly false: this service never reads
 * window hierarchies, text fields, or passwords.
 */
class SnapQuizScrollService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Intentionally no-op: never inspects accessibility events or screen content.
    }

    override fun onInterrupt() {
        // No-op
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    private fun resolveScreenSize(): Pair<Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            bounds.width().coerceAtLeast(1) to bounds.height().coerceAtLeast(1)
        } else {
            val dm = resources.displayMetrics
            dm.widthPixels.coerceAtLeast(1) to dm.heightPixels.coerceAtLeast(1)
        }
    }

    /**
     * Performs a smooth controlled upward swipe (scrolls page content down ~fraction of screen height)
     * with a gentle ending hold to minimize fling momentum overshoot.
     */
    fun performScrollDown(fraction: Float = 0.50f, onComplete: (Boolean) -> Unit) {
        val (widthPx, heightPx) = resolveScreenSize()
        val f = fraction.coerceIn(0.20f, 0.65f)
        val x = widthPx * 0.50f
        val startY = heightPx * (0.50f + f * 0.48f)
        val endY = heightPx * (0.50f - f * 0.52f)
        dispatchControlledSwipe(x, startY, endY, -2f, 420L, onComplete)
    }

    /**
     * Performs a smooth controlled downward swipe (scrolls page content back UP toward top)
     * with a gentle ending hold to minimize fling momentum overshoot.
     */
    fun performScrollUp(fraction: Float = 0.50f, onComplete: (Boolean) -> Unit) {
        val (widthPx, heightPx) = resolveScreenSize()
        val f = fraction.coerceIn(0.20f, 0.65f)
        val x = widthPx * 0.50f
        val startY = heightPx * (0.50f - f * 0.48f)
        val endY = heightPx * (0.50f + f * 0.52f)
        dispatchControlledSwipe(x, startY, endY, +2f, 420L, onComplete)
    }

    private fun dispatchControlledSwipe(
        x: Float,
        startY: Float,
        endY: Float,
        anchorDelta: Float,
        durationMs: Long,
        onComplete: (Boolean) -> Unit
    ) {
        val path = Path().apply {
            moveTo(x, startY)
            lineTo(x, endY)
            // Tiny trailing anchor keeps final velocity near zero to avoid inertial overshoot
            lineTo(x, (endY + anchorDelta).coerceAtLeast(1f))
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()

        val dispatched = try {
            dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        onComplete(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        onComplete(false)
                    }
                },
                null
            )
        } catch (_: Throwable) {
            false
        }

        if (!dispatched) {
            onComplete(false)
        }
    }

    /**
     * Dispatches a crisp 65ms single tap at physical screen pixel coordinates (x, y).
     */
    fun performTap(x: Float, y: Float, onComplete: (Boolean) -> Unit) {
        val safeX = x.coerceAtLeast(1f)
        val safeY = y.coerceAtLeast(1f)
        val path = Path().apply {
            moveTo(safeX, safeY)
            lineTo(safeX + 0.5f, safeY + 0.5f)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 65L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()

        val dispatched = try {
            dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        onComplete(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        onComplete(false)
                    }
                },
                null
            )
        } catch (_: Throwable) {
            false
        }

        if (!dispatched) {
            onComplete(false)
        }
    }

    companion object {
        @Volatile
        var instance: SnapQuizScrollService? = null
            private set

        fun isReady(context: Context): Boolean {
            if (instance != null) return true
            return isEnabledInSettings(context)
        }

        fun isEnabledInSettings(context: Context): Boolean {
            val enabled = try {
                Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                )
            } catch (_: Throwable) {
                null
            } ?: return false

            val expected = ComponentName(context, SnapQuizScrollService::class.java).flattenToString()
            val expectedShort = "${context.packageName}/.${SnapQuizScrollService::class.java.simpleName}"
            return enabled.split(':').any {
                it.equals(expected, ignoreCase = true) || it.equals(expectedShort, ignoreCase = true)
            }
        }
    }
}
