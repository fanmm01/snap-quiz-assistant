package com.snapquiz.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import kotlin.math.abs

/**
 * Compact 96x160 area-averaged grayscale fingerprint covering the quiz content region
 * (x: 4%..96%, y: 7%..89%), avoiding top system status bar and bottom gesture bar while
 * capturing question indices, stems, option badges, and option texts cleanly.
 */
data class PageFingerprint(
    val width: Int,
    val height: Int,
    val luma: ByteArray
)

data class FrameDiff(
    val meanAbsDiff: Double,
    val changedPixelRatio: Double,
    val changedPixelCount: Int,
    val significantBlockCount: Int,
    val maxBlockMeanDiff: Double
)

object PageChangeDetector {

    const val GRID_W = 96
    const val GRID_H = 160
    const val BLOCK_SIZE = 16
    const val BLOCK_COLS = GRID_W / BLOCK_SIZE   // 6
    const val BLOCK_ROWS = GRID_H / BLOCK_SIZE   // 10 (60 local 16x16 blocks)

    private const val PIXEL_DIFF_THRESHOLD = 12
    private const val BLOCK_CHANGED_MIN_PIXELS = 10
    private const val BLOCK_MEAN_THRESHOLD = 2.5

    private val LEADING_INDEX_RE = Regex(
        "^(?:[【\\[(（][^】\\])）]{1,8}[】\\])）]\\s*)*(?:第\\s*\\d+\\s*题|\\d{1,3}\\s*(?:/\\s*\\d{1,3})?\\s*[.、:：)）\\s])\\s*"
    )
    private val NON_CONTENT_RE = Regex("[^\\p{IsHan}a-zA-Z0-9]+")

    fun extractFingerprint(src: Bitmap): PageFingerprint {
        val w = src.width.coerceAtLeast(1)
        val h = src.height.coerceAtLeast(1)
        val x0 = (w * 0.04f).toInt().coerceIn(0, (w - 1).coerceAtLeast(0))
        val y0 = (h * 0.07f).toInt().coerceIn(0, (h - 1).coerceAtLeast(0))
        val cropW = ((w * 0.96f).toInt() - x0).coerceIn(1, (w - x0).coerceAtLeast(1))
        val cropH = ((h * 0.89f).toInt() - y0).coerceIn(1, (h - y0).coerceAtLeast(1))

        val scaled = Bitmap.createBitmap(GRID_W, GRID_H, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(scaled)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
            canvas.drawBitmap(
                src,
                Rect(x0, y0, x0 + cropW, y0 + cropH),
                Rect(0, 0, GRID_W, GRID_H),
                paint
            )
            val pixels = IntArray(GRID_W * GRID_H)
            scaled.getPixels(pixels, 0, GRID_W, 0, 0, GRID_W, GRID_H)
            val luma = ByteArray(pixels.size)
            for (i in pixels.indices) {
                val c = pixels[i]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                luma[i] = ((r * 30 + g * 59 + b * 11) / 100).toByte()
            }
            return PageFingerprint(GRID_W, GRID_H, luma)
        } finally {
            scaled.recycle()
        }
    }

    fun computeDiff(
        prev: PageFingerprint,
        curr: PageFingerprint,
        startBlockRow: Int = 0,
        endBlockRow: Int = BLOCK_ROWS
    ): FrameDiff {
        if (prev.width != curr.width || prev.height != curr.height ||
            prev.luma.size != curr.luma.size || prev.luma.isEmpty()
        ) {
            return FrameDiff(255.0, 1.0, prev.luma.size, BLOCK_COLS * BLOCK_ROWS, 255.0)
        }
        val w = prev.width
        val rows = (prev.height / BLOCK_SIZE).coerceAtLeast(1)
        val cols = (w / BLOCK_SIZE).coerceAtLeast(1)
        val rStart = startBlockRow.coerceIn(0, rows - 1)
        val rEnd = endBlockRow.coerceIn(rStart + 1, rows)

        var totalAbsDiff = 0L
        var totalPixels = 0
        var totalChangedPixels = 0
        var significantBlocks = 0
        var maxBlockMean = 0.0

        val prevBytes = prev.luma
        val currBytes = curr.luma

        for (br in rStart until rEnd) {
            val yStart = br * BLOCK_SIZE
            val yEnd = yStart + BLOCK_SIZE
            for (bc in 0 until cols) {
                val xStart = bc * BLOCK_SIZE
                val xEnd = xStart + BLOCK_SIZE
                var blockSum = 0L
                var blockChanged = 0
                for (y in yStart until yEnd) {
                    val rowOff = y * w
                    for (x in xStart until xEnd) {
                        val idx = rowOff + x
                        val a = prevBytes[idx].toInt() and 0xFF
                        val b = currBytes[idx].toInt() and 0xFF
                        val d = abs(a - b)
                        blockSum += d
                        if (d >= PIXEL_DIFF_THRESHOLD) {
                            blockChanged += 1
                        }
                    }
                }
                val blockPixels = BLOCK_SIZE * BLOCK_SIZE
                val blockMean = blockSum.toDouble() / blockPixels.toDouble()
                if (blockMean > maxBlockMean) {
                    maxBlockMean = blockMean
                }
                if (blockChanged >= BLOCK_CHANGED_MIN_PIXELS || blockMean >= BLOCK_MEAN_THRESHOLD) {
                    significantBlocks += 1
                }
                totalAbsDiff += blockSum
                totalChangedPixels += blockChanged
                totalPixels += blockPixels
            }
        }

        val denom = totalPixels.coerceAtLeast(1).toDouble()
        return FrameDiff(
            meanAbsDiff = totalAbsDiff.toDouble() / denom,
            changedPixelRatio = totalChangedPixels.toDouble() / denom,
            changedPixelCount = totalChangedPixels,
            significantBlockCount = significantBlocks,
            maxBlockMeanDiff = maxBlockMean
        )
    }

    /**
     * Strict static-screen check for Full-Auto page-turn verification.
     * Returns true ONLY when virtually the entire quiz viewport (x: 4%..96%, y: 7%..89%)
     * is unchanged (allowing at most minor single-corner timer jitter).
     */
    fun isSameQuizPage(diff: FrameDiff): Boolean {
        return diff.meanAbsDiff < 1.2 &&
            diff.changedPixelRatio < 0.0025 &&
            diff.significantBlockCount <= 1 &&
            diff.maxBlockMeanDiff < 6.0
    }

    /**
     * Middle-band bottom-of-page check for automated scrolling capture
     * (block rows 1..9 -> ~15%..81% vertical span, skipping sticky top/bottom bars).
     */
    fun isScrollAtBottom(prev: PageFingerprint, curr: PageFingerprint): Boolean {
        val diff = computeDiff(prev, curr, startBlockRow = 1, endBlockRow = BLOCK_ROWS - 1)
        return diff.meanAbsDiff < 1.5 &&
            diff.changedPixelRatio < 0.004 &&
            diff.significantBlockCount <= 2 &&
            diff.maxBlockMeanDiff < 8.0
    }

    /**
     * Normalizes a recognized question stem by removing leading numbering, brackets,
     * whitespace, and punctuation for lightweight semantic duplicate detection.
     */
    fun normalizeQuestion(raw: String): String {
        val stripped = LEADING_INDEX_RE.replace(raw.trim(), "")
        return NON_CONTENT_RE.replace(stripped, "").lowercase()
    }

    /**
     * Secondary anti-loop guard: catches the case where clicking an option highlighted
     * the card (so visual pixel diff changed slightly) yet clicking Next failed to advance
     * and the AI recognized the exact same question again.
     */
    fun isLikelySameQuestion(
        prevNormalizedQuestion: String,
        currRawQuestion: String,
        visualDiff: FrameDiff?
    ): Boolean {
        if (prevNormalizedQuestion.length < 12) return false
        val currNorm = normalizeQuestion(currRawQuestion)
        if (currNorm.length < 12) return false
        // If a large photo/diagram changed (>28% of viewport or high luminance shift), do not treat as stuck
        if (visualDiff != null && (visualDiff.changedPixelRatio >= 0.28 || visualDiff.meanAbsDiff >= 15.0)) {
            return false
        }
        if (currNorm == prevNormalizedQuestion) return true
        return bigramDice(prevNormalizedQuestion, currNorm) >= 0.92
    }

    fun bigramDice(a: String, b: String): Double {
        if (a.length < 2 || b.length < 2) return if (a == b) 1.0 else 0.0
        val countsA = HashMap<String, Int>(a.length)
        for (i in 0 until a.length - 1) {
            val g = a.substring(i, i + 2)
            countsA[g] = (countsA[g] ?: 0) + 1
        }
        var overlap = 0
        for (i in 0 until b.length - 1) {
            val g = b.substring(i, i + 2)
            val rem = countsA[g] ?: 0
            if (rem > 0) {
                overlap += 1
                countsA[g] = rem - 1
            }
        }
        return (2.0 * overlap.toDouble()) / ((a.length - 1) + (b.length - 1)).toDouble()
    }
}
