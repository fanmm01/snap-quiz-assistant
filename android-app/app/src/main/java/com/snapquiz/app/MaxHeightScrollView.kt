package com.snapquiz.app

import android.content.Context
import android.util.AttributeSet
import android.widget.ScrollView

class MaxHeightScrollView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : ScrollView(context, attrs, defStyleAttr) {

    var maxHeightPx: Int = (220 * context.resources.displayMetrics.density).toInt()
        set(value) {
            val safe = value.coerceAtLeast(1)
            if (field != safe) {
                field = safe
                requestLayout()
            }
        }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val parentMode = MeasureSpec.getMode(heightMeasureSpec)
        val parentSize = MeasureSpec.getSize(heightMeasureSpec)
        val effectiveMax = if (parentMode != MeasureSpec.UNSPECIFIED && parentSize > 0) {
            minOf(maxHeightPx, parentSize)
        } else {
            maxHeightPx
        }
        val capped = MeasureSpec.makeMeasureSpec(effectiveMax, MeasureSpec.AT_MOST)
        super.onMeasure(widthMeasureSpec, capped)
    }
}
