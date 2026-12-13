package com.snapquiz.app

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.RectF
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
import kotlin.math.max
import kotlin.math.roundToInt

data class CapturedFrame(
    val jpegBytes: ByteArray,
    val fingerprint: PageFingerprint,
    val jpegWidth: Int = 0,
    val jpegHeight: Int = 0
)

/**
 * Maintains a SINGLE long-lived MediaProjection + VirtualDisplay + ImageReader session.
 *
 * Threading design (v1.4.1):
 * - [captureThread] / [captureHandler]: dedicated EXCLUSIVELY to ImageReader frame ingestion
 *   and MediaProjection callbacks. Never sleeps or performs heavy JPEG encoding.
 * - [encodeThread] / [encodeHandler]: waits for fresh post-hide frames via monotonic
 *   [latestFrameSeq], computes [PageFingerprint], and encodes resized JPEGs without ever
 *   starving [ImageReader.OnImageAvailableListener].
 */
class ScreenCaptureManager(
    private val context: Context,
    private val onSessionStopped: () -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val captureThread = HandlerThread("SnapQuizCapture").apply { start() }
    private val captureHandler = Handler(captureThread.looper)
    private val encodeThread = HandlerThread("SnapQuizEncode").apply { start() }
    private val encodeHandler = Handler(encodeThread.looper)

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var width: Int = 1080
    private var height: Int = 1920
    private var densityDpi: Int = 320

    private val lock = Any()
    private var latestBitmap: Bitmap? = null
    private var latestFrameSeq: Long = 0L
    private var cleanWindowStartSeq: Long = 0L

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
     * Call immediately BEFORE hiding the floating overlay so [takeCapturedOrWait]
     * waits for a compositor frame with [latestFrameSeq] strictly newer than before hiding.
     */
    fun beginCleanCaptureWindow() {
        synchronized(lock) {
            cleanWindowStartSeq = latestFrameSeq
        }
    }

    /**
     * Collects the cleanest post-hide frame and encodes it as a resized JPEG (<= 1600px max edge).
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
     * Collects the cleanest post-hide frame along with a 96x160 area-averaged [PageFingerprint]
     * for accurate page-turn and bottom-of-page detection.
     */
    fun finishCaptureFrame(
        maxEdgePx: Int = 1600,
        jpegQuality: Int = 82,
        onResult: (CapturedFrame?) -> Unit
    ) {
        encodeHandler.post {
            val picked = takeCapturedOrWait(extraWaitMs = 350L)
            if (picked == null) {
                mainHandler.post { onResult(null) }
                return@post
            }
            val frame = try {
                val fp = PageChangeDetector.extractFingerprint(picked)
                val (jpeg, jw, jh) = encodeScaledJpegWithDims(picked, maxEdgePx, jpegQuality)
                CapturedFrame(jpegBytes = jpeg, fingerprint = fp, jpegWidth = jw, jpegHeight = jh)
            } catch (_: Throwable) {
                null
            } finally {
                picked.recycle()
            }
            mainHandler.post { onResult(frame) }
        }
    }

    /**
     * Lightweight post-hide capture extracting ONLY a 96x160 [PageFingerprint] (no JPEG encoding),
     * used for fast vertical scroll calibration in Full-Auto multi-page mode.
     */
    fun finishCaptureFingerprint(onResult: (PageFingerprint?) -> Unit) {
        encodeHandler.post {
            val picked = takeCapturedOrWait(extraWaitMs = 350L)
            if (picked == null) {
                mainHandler.post { onResult(null) }
                return@post
            }
            val fp = try {
                PageChangeDetector.extractFingerprint(picked)
            } catch (_: Throwable) {
                null
            } finally {
                picked.recycle()
            }
            mainHandler.post { onResult(fp) }
        }
    }

    /**
     * Collects the cleanest post-hide frame as an unscaled full-resolution Bitmap
     * for interactive region cropping. Caller owns recycling the returned Bitmap.
     */
    fun finishCaptureBitmap(onResult: (Bitmap?) -> Unit) {
        encodeHandler.post {
            val picked = takeCapturedOrWait(extraWaitMs = 350L)
            mainHandler.post { onResult(picked) }
        }
    }

    /**
     * Crops [src] using normalized coordinates [0f..1f] on the background encode thread
     * and encodes a crisp scaled JPEG (<= maxEdgePx, default quality 88).
     */
    fun cropAndEncodeBitmap(
        src: Bitmap,
        normRect: RectF,
        maxEdgePx: Int = 1600,
        jpegQuality: Int = 88,
        onResult: (Triple<ByteArray, Int, Int>?) -> Unit
    ) {
        encodeHandler.post {
            val out = try {
                if (src.isRecycled || src.width <= 0 || src.height <= 0) {
                    null
                } else {
                    val bw = src.width
                    val bh = src.height
                    val leftN = normRect.left.coerceIn(0f, 1f)
                    val topN = normRect.top.coerceIn(0f, 1f)
                    val rightN = normRect.right.coerceIn(leftN, 1f)
                    val bottomN = normRect.bottom.coerceIn(topN, 1f)

                    val minCropW = 32.coerceAtMost(bw)
                    val minCropH = 32.coerceAtMost(bh)
                    val x0 = (leftN * bw).roundToInt().coerceIn(0, (bw - minCropW).coerceAtLeast(0))
                    val y0 = (topN * bh).roundToInt().coerceIn(0, (bh - minCropH).coerceAtLeast(0))
                    val x1 = (rightN * bw).roundToInt().coerceIn(x0 + minCropW, bw)
                    val y1 = (bottomN * bh).roundToInt().coerceIn(y0 + minCropH, bh)
                    val cw = (x1 - x0).coerceIn(1, bw - x0)
                    val ch = (y1 - y0).coerceIn(1, bh - y0)

                    val cropped = if (x0 == 0 && y0 == 0 && cw == bw && ch == bh) {
                        src
                    } else {
                        Bitmap.createBitmap(src, x0, y0, cw, ch)
                    }
                    try {
                        encodeScaledJpegWithDims(cropped, maxEdgePx, jpegQuality)
                    } finally {
                        if (cropped !== src) {
                            cropped.recycle()
                        }
                    }
                }
            } catch (_: Throwable) {
                null
            }
            mainHandler.post { onResult(out) }
        }
    }

    private fun takeCapturedOrWait(extraWaitMs: Long): Bitmap? {
        val deadline = System.currentTimeMillis() + extraWaitMs
        while (true) {
            synchronized(lock) {
                val bmp = latestBitmap
                if (bmp != null && !bmp.isRecycled && latestFrameSeq > cleanWindowStartSeq) {
                    return bmp.copy(Bitmap.Config.ARGB_8888, false)
                }
            }
            if (System.currentTimeMillis() >= deadline) break
            try {
                Thread.sleep(20L)
            } catch (_: InterruptedException) {
                break
            }
        }
        // Static screen fallback (e.g. Android 14+ single-app capture where hiding our overlay
        // does not emit a new frame from the projected app): still guaranteed to be the latest frame.
        synchronized(lock) {
            val bmp = latestBitmap
            return if (bmp != null && !bmp.isRecycled) {
                bmp.copy(Bitmap.Config.ARGB_8888, false)
            } else {
                null
            }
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
                        latestBitmap?.recycle()
                        latestBitmap = bmp
                        latestFrameSeq += 1L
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
            latestBitmap?.recycle()
            latestBitmap = null
            latestFrameSeq = 0L
            cleanWindowStartSeq = 0L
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
        encodeThread.quitSafely()
        captureThread.quitSafely()
    }
}
