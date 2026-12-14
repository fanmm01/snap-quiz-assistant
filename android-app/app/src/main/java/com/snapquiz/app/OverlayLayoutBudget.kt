package com.snapquiz.app

import kotlin.math.min

/**
 * Pure, unit-testable viewport height budget and coordinate clamping helpers
 * for the floating overlay card, error/stream previews, and history detail modal.
 */
object OverlayLayoutBudget {

    data class ClampedPosition(
        val x: Int,
        val y: Int,
        val changed: Boolean
    )

    const val DEFAULT_STREAM_PREVIEW_MAX_CHARS = 4000
    const val LONG_ANSWER_CHAR_THRESHOLD = 120
    const val LONG_ANSWER_NEWLINE_THRESHOLD = 4

    fun defaultTopSafeMarginPx(screenWidthPx: Int, screenHeightPx: Int, density: Float): Int {
        val isLandscape = screenWidthPx > screenHeightPx
        return ((if (isLandscape) 12f else 36f) * density).toInt().coerceAtLeast(0)
    }

    fun defaultBottomSafeMarginPx(screenWidthPx: Int, screenHeightPx: Int, density: Float): Int {
        val isLandscape = screenWidthPx > screenHeightPx
        return ((if (isLandscape) 14f else 40f) * density).toInt().coerceAtLeast(0)
    }

    fun computeCardWidthPx(screenWidthPx: Int, density: Float): Int {
        val target = (326f * density).toInt()
        val maxAllowed = (screenWidthPx * 0.92f).toInt()
        return min(target, maxAllowed).coerceAtLeast(1)
    }

    fun computeResultBodyMaxHeightPx(
        screenWidthPx: Int,
        screenHeightPx: Int,
        density: Float,
        isExpandedMode: Boolean,
        isModelPickerVisible: Boolean,
        isTextFollowupVisible: Boolean,
        topSafeMarginPx: Int = defaultTopSafeMarginPx(screenWidthPx, screenHeightPx, density),
        bottomSafeMarginPx: Int = defaultBottomSafeMarginPx(screenWidthPx, screenHeightPx, density)
    ): Int {
        val isLandscape = screenWidthPx > screenHeightPx
        val usableHeight = (screenHeightPx - topSafeMarginPx - bottomSafeMarginPx)
            .coerceAtLeast((180f * density).toInt())

        // Fixed chrome: card padding (24) + headerBar (36) + meta bar (28) +
        // bridge status (28) + follow-up row (41) + primary action row (47) + buffer (12)
        val baseChromeDp = 216f
        val modelPickerDp = if (isModelPickerVisible) 76f else 0f
        val followupBoxDp = if (isTextFollowupVisible) 136f else 0f
        val fixedChromePx = ((baseChromeDp + modelPickerDp + followupBoxDp) * density).toInt()

        val imeReservePx = if (isTextFollowupVisible) {
            (screenHeightPx * (if (isLandscape) 0.44f else 0.36f)).toInt()
        } else {
            0
        }

        val minFloorPx = ((if (isTextFollowupVisible) 72f else 96f) * density).toInt()
        val availablePx = (usableHeight - imeReservePx - fixedChromePx).coerceAtLeast(minFloorPx)

        if (isTextFollowupVisible) {
            val imeCapPx = (screenHeightPx * 0.28f).toInt().coerceAtLeast(minFloorPx)
            return min(availablePx, imeCapPx).coerceAtLeast(minFloorPx)
        }

        val ratio = when {
            isExpandedMode && isLandscape -> 0.62f
            isExpandedMode -> 0.68f
            isLandscape -> 0.44f
            else -> 0.46f
        }
        val targetRatioPx = (screenHeightPx * ratio).toInt().coerceAtLeast(minFloorPx)
        return min(availablePx, targetRatioPx).coerceAtLeast(minFloorPx)
    }

    fun computeStreamPreviewMaxHeightPx(
        screenWidthPx: Int,
        screenHeightPx: Int,
        density: Float,
        isModelPickerVisible: Boolean,
        topSafeMarginPx: Int = defaultTopSafeMarginPx(screenWidthPx, screenHeightPx, density),
        bottomSafeMarginPx: Int = defaultBottomSafeMarginPx(screenWidthPx, screenHeightPx, density)
    ): Int {
        val usableHeight = (screenHeightPx - topSafeMarginPx - bottomSafeMarginPx)
            .coerceAtLeast((180f * density).toInt())
        val fixedChromePx = (((if (isModelPickerVisible) 226f else 150f)) * density).toInt()
        val minFloorPx = (80f * density).toInt()
        val availablePx = (usableHeight - fixedChromePx).coerceAtLeast(minFloorPx)
        val targetRatioPx = (screenHeightPx * 0.36f).toInt().coerceAtLeast(minFloorPx)
        return min(availablePx, targetRatioPx).coerceAtLeast(minFloorPx)
    }

    fun computeErrorMaxHeightPx(
        screenWidthPx: Int,
        screenHeightPx: Int,
        density: Float,
        isModelPickerVisible: Boolean,
        topSafeMarginPx: Int = defaultTopSafeMarginPx(screenWidthPx, screenHeightPx, density),
        bottomSafeMarginPx: Int = defaultBottomSafeMarginPx(screenWidthPx, screenHeightPx, density)
    ): Int {
        val usableHeight = (screenHeightPx - topSafeMarginPx - bottomSafeMarginPx)
            .coerceAtLeast((180f * density).toInt())
        val fixedChromePx = (((if (isModelPickerVisible) 224f else 148f)) * density).toInt()
        val minFloorPx = (84f * density).toInt()
        val availablePx = (usableHeight - fixedChromePx).coerceAtLeast(minFloorPx)
        val targetRatioPx = (screenHeightPx * 0.42f).toInt().coerceAtLeast(minFloorPx)
        return min(availablePx, targetRatioPx).coerceAtLeast(minFloorPx)
    }

    fun computeHistoryDetailMaxHeightPx(screenHeightPx: Int, density: Float): Int {
        val minFloorPx = (180f * density).toInt()
        return (screenHeightPx * 0.58f).toInt().coerceAtLeast(minFloorPx)
    }

    fun clampOverlayPosition(
        currentX: Int,
        currentY: Int,
        viewWidth: Int,
        viewHeight: Int,
        screenWidth: Int,
        screenHeight: Int,
        topSafePx: Int,
        bottomSafePx: Int
    ): ClampedPosition {
        val safeW = viewWidth.coerceAtLeast(0)
        val safeH = viewHeight.coerceAtLeast(0)
        val maxX = (screenWidth - safeW).coerceAtLeast(0)
        val minY = topSafePx.coerceIn(0, (screenHeight - safeH).coerceAtLeast(0))
        val maxY = (screenHeight - bottomSafePx - safeH).coerceAtLeast(minY)
        val nextX = currentX.coerceIn(0, maxX)
        val nextY = currentY.coerceIn(minY, maxY)
        return ClampedPosition(
            x = nextX,
            y = nextY,
            changed = (nextX != currentX || nextY != currentY)
        )
    }

    fun isLongAnswer(answer: String): Boolean {
        val trimmed = answer.trim()
        if (trimmed.length >= LONG_ANSWER_CHAR_THRESHOLD) return true
        var newlines = 0
        for (ch in trimmed) {
            if (ch == '\n') {
                newlines++
                if (newlines >= LONG_ANSWER_NEWLINE_THRESHOLD) return true
            }
        }
        return false
    }

    fun formatStreamPreviewTail(
        fullText: String,
        maxChars: Int = DEFAULT_STREAM_PREVIEW_MAX_CHARS
    ): String {
        val limit = maxChars.coerceAtLeast(256)
        if (fullText.length <= limit) return fullText
        var start = fullText.length - limit
        val newlineIdx = fullText.indexOf('\n', start)
        if (newlineIdx in start..(start + 120) && newlineIdx + 1 < fullText.length) {
            start = newlineIdx + 1
        }
        return "…（实时预览仅显示末尾内容，完成后自动展示全文）\n" + fullText.substring(start)
    }
}
