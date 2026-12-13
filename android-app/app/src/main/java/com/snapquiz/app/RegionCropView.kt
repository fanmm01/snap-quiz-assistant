package com.snapquiz.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Full-screen interactive region cropper drawn over a frozen screenshot bitmap.
 * Supports:
 * - Dragging outside the current selection (or on an empty canvas) to draw a brand new crop box;
 * - Dragging any of the 4 corners or 4 edges to resize cleanly;
 * - Dragging inside the box to reposition without changing size;
 * - Exporting normalized [0f..1f] coordinates so cropping is 100% immune to cutouts/nav bars.
 */
class RegionCropView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private enum class DragMode {
        NONE,
        DRAW_NEW,
        MOVE,
        LEFT,
        TOP,
        RIGHT,
        BOTTOM,
        TOP_LEFT,
        TOP_RIGHT,
        BOTTOM_LEFT,
        BOTTOM_RIGHT
    }

    private val density = resources.displayMetrics.density
    private val handleHitPx = 28f * density
    private val minBoxPx = 48f * density
    private val cornerLenPx = 18f * density
    private val edgeBarHalfPx = 12f * density

    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val scrimPaint = Paint().apply {
        color = 0x94000000.toInt()
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF38BDF8.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x55E0F2FE
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 3.5f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val edgeBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF7DD3FC.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCC0F172A.toInt()
        style = Paint.Style.FILL
    }
    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFF8FAFC.toInt()
        textSize = 11.5f * density
        isFakeBoldText = true
    }

    private var previewBitmap: Bitmap? = null
    private val dstFullRect = RectF()
    private val cropRect = RectF()
    private val startRect = RectF()
    private val badgeRect = RectF()
    private var hasSelection = false
    private var pendingNormRect: RectF? = null

    private var dragMode = DragMode.NONE
    private var downX = 0f
    private var downY = 0f
    private var hadSelectionBeforeDraw = false

    var onSelectionChanged: ((Boolean) -> Unit)? = null

    fun setPreviewBitmap(bitmap: Bitmap?) {
        previewBitmap = bitmap
        invalidate()
    }

    fun setNormalizedRect(normRect: RectF?) {
        if (normRect == null) {
            pendingNormRect = null
            hasSelection = false
            cropRect.setEmpty()
            onSelectionChanged?.invoke(false)
            invalidate()
            return
        }
        val clamped = RectF(
            normRect.left.coerceIn(0f, 1f),
            normRect.top.coerceIn(0f, 1f),
            normRect.right.coerceIn(0f, 1f),
            normRect.bottom.coerceIn(0f, 1f)
        )
        if (clamped.width() < 0.03f || clamped.height() < 0.03f) {
            pendingNormRect = null
            hasSelection = false
            cropRect.setEmpty()
            onSelectionChanged?.invoke(false)
            invalidate()
            return
        }
        if (width > 0 && height > 0) {
            applyNormalizedToView(clamped)
            pendingNormRect = null
        } else {
            pendingNormRect = clamped
            hasSelection = true
            onSelectionChanged?.invoke(true)
        }
        invalidate()
    }

    fun selectFullScreen() {
        setNormalizedRect(RectF(0f, 0f, 1f, 1f))
    }

    fun clearSelection() {
        setNormalizedRect(null)
    }

    fun hasValidSelection(): Boolean = hasSelection

    fun getNormalizedRect(): RectF? {
        if (!hasSelection) return null
        pendingNormRect?.let { return RectF(it) }
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return null
        val l = (cropRect.left / w).coerceIn(0f, 1f)
        val t = (cropRect.top / h).coerceIn(0f, 1f)
        val r = (cropRect.right / w).coerceIn(l, 1f)
        val b = (cropRect.bottom / h).coerceIn(t, 1f)
        if (r - l < 0.02f || b - t < 0.02f) return null
        return RectF(l, t, r, b)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        dstFullRect.set(0f, 0f, w.toFloat(), h.toFloat())
        val pending = pendingNormRect
        if (pending != null && w > 0 && h > 0) {
            applyNormalizedToView(pending)
            pendingNormRect = null
        }
    }

    private fun applyNormalizedToView(norm: RectF) {
        val w = width.toFloat().coerceAtLeast(1f)
        val h = height.toFloat().coerceAtLeast(1f)
        cropRect.set(
            (norm.left * w).coerceIn(0f, w),
            (norm.top * h).coerceIn(0f, h),
            (norm.right * w).coerceIn(0f, w),
            (norm.bottom * h).coerceIn(0f, h)
        )
        enforceMinSize()
        hasSelection = true
        onSelectionChanged?.invoke(true)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        dstFullRect.set(0f, 0f, w, h)

        val bmp = previewBitmap
        if (bmp != null && !bmp.isRecycled) {
            canvas.drawBitmap(bmp, null, dstFullRect, bitmapPaint)
        }

        if (!hasSelection || cropRect.width() < 2f || cropRect.height() < 2f) {
            canvas.drawRect(0f, 0f, w, h, scrimPaint)
            return
        }

        // Four scrim strips surrounding the clear crop window
        canvas.drawRect(0f, 0f, w, cropRect.top, scrimPaint)
        canvas.drawRect(0f, cropRect.bottom, w, h, scrimPaint)
        canvas.drawRect(0f, cropRect.top, cropRect.left, cropRect.bottom, scrimPaint)
        canvas.drawRect(cropRect.right, cropRect.top, w, cropRect.bottom, scrimPaint)

        // Subtle 3x3 rule-of-thirds guides
        val thirdW = cropRect.width() / 3f
        val thirdH = cropRect.height() / 3f
        canvas.drawLine(cropRect.left + thirdW, cropRect.top, cropRect.left + thirdW, cropRect.bottom, gridPaint)
        canvas.drawLine(cropRect.left + thirdW * 2f, cropRect.top, cropRect.left + thirdW * 2f, cropRect.bottom, gridPaint)
        canvas.drawLine(cropRect.left, cropRect.top + thirdH, cropRect.right, cropRect.top + thirdH, gridPaint)
        canvas.drawLine(cropRect.left, cropRect.top + thirdH * 2f, cropRect.right, cropRect.top + thirdH * 2f, gridPaint)

        // Main sky-blue crop outline
        canvas.drawRect(cropRect, borderPaint)

        // 4 white L-shaped corner handles
        val cLen = min(cornerLenPx, min(cropRect.width(), cropRect.height()) * 0.35f)
        // Top-Left
        canvas.drawLine(cropRect.left, cropRect.top, cropRect.left + cLen, cropRect.top, cornerPaint)
        canvas.drawLine(cropRect.left, cropRect.top, cropRect.left, cropRect.top + cLen, cornerPaint)
        // Top-Right
        canvas.drawLine(cropRect.right - cLen, cropRect.top, cropRect.right, cropRect.top, cornerPaint)
        canvas.drawLine(cropRect.right, cropRect.top, cropRect.right, cropRect.top + cLen, cornerPaint)
        // Bottom-Left
        canvas.drawLine(cropRect.left, cropRect.bottom, cropRect.left + cLen, cropRect.bottom, cornerPaint)
        canvas.drawLine(cropRect.left, cropRect.bottom - cLen, cropRect.left, cropRect.bottom, cornerPaint)
        // Bottom-Right
        canvas.drawLine(cropRect.right - cLen, cropRect.bottom, cropRect.right, cropRect.bottom, cornerPaint)
        canvas.drawLine(cropRect.right, cropRect.bottom - cLen, cropRect.right, cropRect.bottom, cornerPaint)

        // 4 cyan edge midpoint bars
        val midX = cropRect.centerX()
        val midY = cropRect.centerY()
        val hBar = min(edgeBarHalfPx, cropRect.width() * 0.2f)
        val vBar = min(edgeBarHalfPx, cropRect.height() * 0.2f)
        if (cropRect.width() > cornerLenPx * 3f) {
            canvas.drawLine(midX - hBar, cropRect.top, midX + hBar, cropRect.top, edgeBarPaint)
            canvas.drawLine(midX - hBar, cropRect.bottom, midX + hBar, cropRect.bottom, edgeBarPaint)
        }
        if (cropRect.height() > cornerLenPx * 3f) {
            canvas.drawLine(cropRect.left, midY - vBar, cropRect.left, midY + vBar, edgeBarPaint)
            canvas.drawLine(cropRect.right, midY - vBar, cropRect.right, midY + vBar, edgeBarPaint)
        }

        // Live original-bitmap pixel size badge
        val srcW = if (bmp != null && !bmp.isRecycled) bmp.width else width
        val srcH = if (bmp != null && !bmp.isRecycled) bmp.height else height
        val pxW = ((cropRect.width() / w) * srcW).roundToInt().coerceAtLeast(1)
        val pxH = ((cropRect.height() / h) * srcH).roundToInt().coerceAtLeast(1)
        val label = "$pxW × $pxH"
        val textW = badgeTextPaint.measureText(label)
        val padH = 7f * density
        val badgeH = 22f * density
        val bx = cropRect.left.coerceIn(8f * density, (w - textW - padH * 2f - 8f * density).coerceAtLeast(8f * density))
        val aboveY = cropRect.top - badgeH - 6f * density
        val by = if (aboveY >= 56f * density) aboveY else (cropRect.top + 8f * density)
        badgeRect.set(bx, by, bx + textW + padH * 2f, by + badgeH)
        canvas.drawRoundRect(badgeRect, 6f * density, 6f * density, badgeBgPaint)
        val fm = badgeTextPaint.fontMetrics
        val baseline = badgeRect.centerY() - (fm.ascent + fm.descent) / 2f
        canvas.drawText(label, badgeRect.left + padH, baseline, badgeTextPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x.coerceIn(0f, w)
                downY = event.y.coerceIn(0f, h)
                startRect.set(cropRect)
                hadSelectionBeforeDraw = hasSelection
                dragMode = hitTest(downX, downY)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val x = event.x.coerceIn(0f, w)
                val y = event.y.coerceIn(0f, h)
                val dx = x - downX
                val dy = y - downY

                when (dragMode) {
                    DragMode.DRAW_NEW -> {
                        val l = min(downX, x)
                        val r = max(downX, x)
                        val t = min(downY, y)
                        val b = max(downY, y)
                        if (r - l >= 12f || b - t >= 12f) {
                            cropRect.set(l, t, r, b)
                            if (!hasSelection) {
                                hasSelection = true
                                onSelectionChanged?.invoke(true)
                            }
                            invalidate()
                        }
                    }
                    DragMode.MOVE -> {
                        val clampedDx = dx.coerceIn(-startRect.left, w - startRect.right)
                        val clampedDy = dy.coerceIn(-startRect.top, h - startRect.bottom)
                        cropRect.set(
                            startRect.left + clampedDx,
                            startRect.top + clampedDy,
                            startRect.right + clampedDx,
                            startRect.bottom + clampedDy
                        )
                        invalidate()
                    }
                    DragMode.LEFT -> {
                        cropRect.left = x.coerceIn(0f, cropRect.right - minBoxPx)
                        invalidate()
                    }
                    DragMode.RIGHT -> {
                        cropRect.right = x.coerceIn(cropRect.left + minBoxPx, w)
                        invalidate()
                    }
                    DragMode.TOP -> {
                        cropRect.top = y.coerceIn(0f, cropRect.bottom - minBoxPx)
                        invalidate()
                    }
                    DragMode.BOTTOM -> {
                        cropRect.bottom = y.coerceIn(cropRect.top + minBoxPx, h)
                        invalidate()
                    }
                    DragMode.TOP_LEFT -> {
                        cropRect.left = x.coerceIn(0f, cropRect.right - minBoxPx)
                        cropRect.top = y.coerceIn(0f, cropRect.bottom - minBoxPx)
                        invalidate()
                    }
                    DragMode.TOP_RIGHT -> {
                        cropRect.right = x.coerceIn(cropRect.left + minBoxPx, w)
                        cropRect.top = y.coerceIn(0f, cropRect.bottom - minBoxPx)
                        invalidate()
                    }
                    DragMode.BOTTOM_LEFT -> {
                        cropRect.left = x.coerceIn(0f, cropRect.right - minBoxPx)
                        cropRect.bottom = y.coerceIn(cropRect.top + minBoxPx, h)
                        invalidate()
                    }
                    DragMode.BOTTOM_RIGHT -> {
                        cropRect.right = x.coerceIn(cropRect.left + minBoxPx, w)
                        cropRect.bottom = y.coerceIn(cropRect.top + minBoxPx, h)
                        invalidate()
                    }
                    DragMode.NONE -> {}
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragMode == DragMode.DRAW_NEW) {
                    val movedDist = hypot((event.x - downX).toDouble(), (event.y - downY).toDouble())
                    if (movedDist < 12.0) {
                        // Accidental tap outside: keep prior valid selection if any
                        if (hadSelectionBeforeDraw && startRect.width() >= minBoxPx && startRect.height() >= minBoxPx) {
                            cropRect.set(startRect)
                            hasSelection = true
                        }
                    } else if (hasSelection) {
                        enforceMinSize()
                    }
                    onSelectionChanged?.invoke(hasSelection)
                    invalidate()
                }
                dragMode = DragMode.NONE
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun hitTest(x: Float, y: Float): DragMode {
        if (!hasSelection) return DragMode.DRAW_NEW
        val r = cropRect
        val hit = handleHitPx

        if (hypot((x - r.left).toDouble(), (y - r.top).toDouble()) <= hit) return DragMode.TOP_LEFT
        if (hypot((x - r.right).toDouble(), (y - r.top).toDouble()) <= hit) return DragMode.TOP_RIGHT
        if (hypot((x - r.left).toDouble(), (y - r.bottom).toDouble()) <= hit) return DragMode.BOTTOM_LEFT
        if (hypot((x - r.right).toDouble(), (y - r.bottom).toDouble()) <= hit) return DragMode.BOTTOM_RIGHT

        if (abs(x - r.left) <= hit && y in (r.top - hit)..(r.bottom + hit)) return DragMode.LEFT
        if (abs(x - r.right) <= hit && y in (r.top - hit)..(r.bottom + hit)) return DragMode.RIGHT
        if (abs(y - r.top) <= hit && x in (r.left - hit)..(r.right + hit)) return DragMode.TOP
        if (abs(y - r.bottom) <= hit && x in (r.left - hit)..(r.right + hit)) return DragMode.BOTTOM

        if (r.contains(x, y)) return DragMode.MOVE
        return DragMode.DRAW_NEW
    }

    private fun enforceMinSize() {
        val w = width.toFloat().coerceAtLeast(minBoxPx)
        val h = height.toFloat().coerceAtLeast(minBoxPx)
        if (cropRect.width() < minBoxPx) {
            val cx = cropRect.centerX()
            val half = minBoxPx / 2f
            val l = (cx - half).coerceIn(0f, (w - minBoxPx).coerceAtLeast(0f))
            cropRect.left = l
            cropRect.right = (l + minBoxPx).coerceAtMost(w)
        }
        if (cropRect.height() < minBoxPx) {
            val cy = cropRect.centerY()
            val half = minBoxPx / 2f
            val t = (cy - half).coerceIn(0f, (h - minBoxPx).coerceAtLeast(0f))
            cropRect.top = t
            cropRect.bottom = (t + minBoxPx).coerceAtMost(h)
        }
    }
}
