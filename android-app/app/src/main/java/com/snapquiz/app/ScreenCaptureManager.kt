package com.snapquiz.app

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

data class CapturedFrame(
    val jpegBytes: ByteArray,
    val centerSignature: ByteArray,
    val jpegWidth: Int = 0,
    val jpegHeight: Int = 0
)

/**
 * Maintains a SINGLE long-lived MediaProjection + VirtualDisplay + ImageReader session.
 * Complies with Android 14/15/16 single-use MediaProjection token requirements:
 * - Registers MediaProjection.Callback BEFORE createVirtualDisplay().
 * - Never calls getMediaProjection() or createVirtualDisplay() twice per grant.
 * - Handles resize via virtualDisplay.resize() + swapping ImageReader surface.
 */
class ScreenCaptureManager(
    private val context: Context,
    private val onSessionStopped: () -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val captureThread = HandlerThread("SnapQuizCapture").apply { start() }
    private val captureHandler = Handler(captureThread.looper)

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var width: Int = 1080
    private var height: Int = 1920
    private var densityDpi: Int = 320

    private val lock = Any()
    private var inCleanWindow = false
    private var cleanWindowBitmap: Bitmap? = null
    private var fallbackBitmap: Bitmap? = null
    @Volatile
    private var active = false

    val isActive: Boolean
        get() = active && mediaProjection != null && virtualDisplay != null

    val displayWidth: Int
        get() = width

    val displayHeight: Int
        get() = height

    fun start(resultCode: Int, data: Intent): Boolean {
        stop()

        val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = mgr.getMediaProjection(resultCode, data) ?: return false
        mediaProjection = projection

        resolveDisplayMetrics()

        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                active = false
                releaseResources()
                mainHandler.post { onSessionStopped() }
            }

            override fun onCapturedContentResize(newWidth: Int, newHeight: Int) {
                if (newWidth <= 0 || newHeight <= 0) return
                captureHandler.post {
                    resizeSurface(newWidth, newHeight)
                }
            }
        }, captureHandler)

        val reader = createReader(width, height)
        imageReader = reader
        virtualDisplay = projection.createVirtualDisplay(
            "SnapQuizDisplay",
            width,
            height,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            captureHandler
        )
        active = true
        return true
    }

    /**
     * Call immediately BEFORE hiding the floating overlay so subsequent compositor frames
     * (without the overlay) are captured into [cleanWindowBitmap].
     */
    fun beginCleanCaptureWindow() {
        synchronized(lock) {
            cleanWindowBitmap?.recycle()
            cleanWindowBitmap = null
            inCleanWindow = true
        }
    }

    /**
     * Collects the cleanest post-hide frame and encodes it as a resized JPEG (<= 1600px max edge).
     * Must be called after waiting ~160ms with the overlay invisible.
     */
    fun finishCaptureAsJpeg(
        maxEdgePx: Int = 1600,
        jpegQuality: Int = 85,
        onResult: (ByteArray?) -> Unit
    ) {
        finishCaptureFrame(maxEdgePx, jpegQuality) { frame ->
            onResult(frame?.jpegBytes)
        }
    }

    /**
     * Collects the cleanest post-hide frame along with a compact 32x32 center-strip luma
     * signature for bottom-of-page duplicate detection during scrolling capture.
     */
    fun finishCaptureFrame(
        maxEdgePx: Int = 1600,
        jpegQuality: Int = 82,
        onResult: (CapturedFrame?) -> Unit
    ) {
        captureHandler.post {
            val picked = takeCapturedOrWait(extraWaitMs = 300L)
            if (picked == null) {
                mainHandler.post { onResult(null) }
                return@post
            }
            val frame = try {
                val sig = computeCenterSignature(picked)
                val (jpeg, jw, jh) = encodeScaledJpegWithDims(picked, maxEdgePx, jpegQuality)
                CapturedFrame(jpegBytes = jpeg, centerSignature = sig, jpegWidth = jw, jpegHeight = jh)
            } catch (_: Throwable) {
                null
            } finally {
                picked.recycle()
            }
            mainHandler.post { onResult(frame) }
        }
    }

    /**
     * Samples a 32x32 grayscale grid from the middle region (x: 15%-85%, y: 28%-72%),
     * avoiding top status-bar clocks and bottom sticky navigation bars.
     */
    private fun computeCenterSignature(src: Bitmap): ByteArray {
        val grid = 32
        val out = ByteArray(grid * grid)
        val w = src.width
        val h = src.height
        val x0 = (w * 0.15f).toInt().coerceIn(0, (w - 1).coerceAtLeast(0))
        val x1 = (w * 0.85f).toInt().coerceIn(x0 + 1, w)
        val y0 = (h * 0.28f).toInt().coerceIn(0, (h - 1).coerceAtLeast(0))
        val y1 = (h * 0.72f).toInt().coerceIn(y0 + 1, h)
        val spanX = (x1 - x0).coerceAtLeast(1)
        val spanY = (y1 - y0).coerceAtLeast(1)

        var idx = 0
        for (gy in 0 until grid) {
            val py = (y0 + (gy * spanY) / grid).coerceIn(0, h - 1)
            for (gx in 0 until grid) {
                val px = (x0 + (gx * spanX) / grid).coerceIn(0, w - 1)
                val c = src.getPixel(px, py)
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val luma = (r * 30 + g * 59 + b * 11) / 100
                out[idx++] = luma.toByte()
            }
        }
        return out
    }

    private fun takeCapturedOrWait(extraWaitMs: Long): Bitmap? {
        val deadline = System.currentTimeMillis() + extraWaitMs
        while (true) {
            synchronized(lock) {
                val bmp = cleanWindowBitmap
                if (bmp != null && !bmp.isRecycled) {
                    cleanWindowBitmap = null
                    inCleanWindow = false
                    return bmp
                }
            }
            if (System.currentTimeMillis() >= deadline) break
            try {
                Thread.sleep(25L)
            } catch (_: InterruptedException) {
                break
            }
        }
        synchronized(lock) {
            inCleanWindow = false
            val fb = fallbackBitmap
            if (fb != null && !fb.isRecycled) {
                return fb.copy(Bitmap.Config.ARGB_8888, false)
            }
            return null
        }
    }

    private fun createReader(w: Int, h: Int): ImageReader {
        return ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2).apply {
            setOnImageAvailableListener({ reader ->
                val img = try {
                    reader.acquireLatestImage()
                } catch (_: Throwable) {
                    null
                } ?: return@setOnImageAvailableListener

                try {
                    val bmp = imageToBitmap(img) ?: return@setOnImageAvailableListener
                    synchronized(lock) {
                        if (inCleanWindow) {
                            cleanWindowBitmap?.recycle()
                            cleanWindowBitmap = bmp
                        } else {
                            // Keep one fallback frame in case single-app capture is completely static
                            fallbackBitmap?.recycle()
                            fallbackBitmap = bmp
                        }
                    }
                } finally {
                    try {
                        img.close()
                    } catch (_: Throwable) {
                    }
                }
            }, captureHandler)
        }
    }

    private fun resizeSurface(newW: Int, newH: Int) {
        if (!active || virtualDisplay == null) return
        if (newW == width && newH == height) return
        width = newW
        height = newH
        val oldReader = imageReader
        val newReader = createReader(width, height)
        imageReader = newReader
        try {
            virtualDisplay?.resize(width, height, densityDpi)
            virtualDisplay?.surface = newReader.surface
        } catch (_: Throwable) {
        }
        try {
            oldReader?.close()
        } catch (_: Throwable) {
        }
    }

    private fun resolveDisplayMetrics() {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        densityDpi = context.resources.displayMetrics.densityDpi
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            width = bounds.width().coerceAtLeast(1)
            height = bounds.height().coerceAtLeast(1)
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            width = dm.widthPixels.coerceAtLeast(1)
            height = dm.heightPixels.coerceAtLeast(1)
            densityDpi = dm.densityDpi
        }
    }

    private fun imageToBitmap(image: Image): Bitmap? {
        val plane = image.planes.firstOrNull() ?: return null
        val buffer = plane.buffer ?: return null
        val imgW = image.width
        val imgH = image.height
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        if (pixelStride <= 0 || imgW <= 0 || imgH <= 0) return null

        val rowPadding = rowStride - pixelStride * imgW
        val paddedW = imgW + rowPadding / pixelStride
        val rawBmp = Bitmap.createBitmap(paddedW, imgH, Bitmap.Config.ARGB_8888)
        rawBmp.copyPixelsFromBuffer(buffer)
        return if (paddedW == imgW) {
            rawBmp
        } else {
            val cropped = Bitmap.createBitmap(rawBmp, 0, 0, imgW, imgH)
            rawBmp.recycle()
            cropped
        }
    }

    private fun encodeScaledJpegWithDims(src: Bitmap, maxEdgePx: Int, quality: Int): Triple<ByteArray, Int, Int> {
        val maxDim = max(src.width, src.height)
        val targetBmp = if (maxDim > maxEdgePx) {
            val ratio = maxEdgePx.toFloat() / maxDim.toFloat()
            val nw = (src.width * ratio).roundToInt().coerceAtLeast(1)
            val nh = (src.height * ratio).roundToInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(src, nw, nh, true)
        } else {
            src
        }
        val outW = targetBmp.width
        val outH = targetBmp.height
        val baos = ByteArrayOutputStream(128 * 1024)
        targetBmp.compress(Bitmap.CompressFormat.JPEG, quality, baos)
        if (targetBmp !== src) {
            targetBmp.recycle()
        }
        return Triple(baos.toByteArray(), outW, outH)
    }

    private fun releaseResources() {
        synchronized(lock) {
            inCleanWindow = false
            cleanWindowBitmap?.recycle()
            cleanWindowBitmap = null
            fallbackBitmap?.recycle()
            fallbackBitmap = null
        }
        try {
            virtualDisplay?.release()
        } catch (_: Throwable) {
        }
        virtualDisplay = null
        try {
            imageReader?.close()
        } catch (_: Throwable) {
        }
        imageReader = null
    }

    fun stop() {
        active = false
        val proj = mediaProjection
        mediaProjection = null
        releaseResources()
        try {
            proj?.stop()
        } catch (_: Throwable) {
        }
    }

    fun destroy() {
        stop()
        captureThread.quitSafely()
    }

    companion object {
        /**
         * Returns true when the center region of two consecutive frames is practically identical,
         * indicating that the scrollable container has reached the bottom (or is non-scrollable).
         */
        fun isDuplicateFrame(prevSig: ByteArray, currSig: ByteArray): Boolean {
            if (prevSig.isEmpty() || prevSig.size != currSig.size) return false
            var sumDiff = 0L
            for (i in prevSig.indices) {
                val a = prevSig[i].toInt() and 0xFF
                val b = currSig[i].toInt() and 0xFF
                sumDiff += abs(a - b)
            }
            val meanAbsDiff = sumDiff.toDouble() / prevSig.size.toDouble()
            return meanAbsDiff < 3.5
        }
    }
}
