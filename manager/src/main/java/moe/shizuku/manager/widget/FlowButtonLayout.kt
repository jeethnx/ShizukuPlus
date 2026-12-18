package moe.shizuku.manager.widget

import android.content.Context
import android.util.AttributeSet
import android.view.ViewGroup
import androidx.core.view.isGone
import kotlin.math.max

/**
 * Lightweight wrapping horizontal button row for Material 3 cards.
 * Keeps inline action buttons on a single line when space allows and wraps cleanly onto a
 * second row on narrower columns (e.g. Pixel 11 Pro Fold 2-column unfolded grid or compact
 * cover display) so buttons are never clipped or squeezed into tall multi-line columns.
 */
class FlowButtonLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : ViewGroup(context, attrs, defStyleAttr) {

    private val hGapPx: Int = (8f * resources.displayMetrics.density).toInt()
    private val vGapPx: Int = (6f * resources.displayMetrics.density).toInt()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val widthMode = MeasureSpec.getMode(widthMeasureSpec)
        val maxWidth = if (widthMode == MeasureSpec.UNSPECIFIED) {
            Int.MAX_VALUE
        } else {
            MeasureSpec.getSize(widthMeasureSpec)
        }
        val availWidth = (maxWidth - paddingLeft - paddingRight).coerceAtLeast(0)

        var lineWidth = 0
        var lineHeight = 0
        var totalHeight = paddingTop + paddingBottom
        var maxLineWidth = 0
        var hasVisibleChild = false

        val childWidthSpec = if (widthMode == MeasureSpec.UNSPECIFIED) {
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        } else {
            MeasureSpec.makeMeasureSpec(availWidth, MeasureSpec.AT_MOST)
        }
        val childHeightSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)

        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.isGone) continue
            measureChild(child, childWidthSpec, childHeightSpec)
            val cw = child.measuredWidth
            val ch = child.measuredHeight

            if (!hasVisibleChild) {
                hasVisibleChild = true
                lineWidth = cw
                lineHeight = ch
            } else if (lineWidth + hGapPx + cw <= availWidth) {
                lineWidth += hGapPx + cw
                lineHeight = max(lineHeight, ch)
            } else {
                maxLineWidth = max(maxLineWidth, lineWidth)
                totalHeight += lineHeight + vGapPx
                lineWidth = cw
                lineHeight = ch
            }
        }

        if (hasVisibleChild) {
            maxLineWidth = max(maxLineWidth, lineWidth)
            totalHeight += lineHeight
        }

        val desiredWidth = (maxLineWidth + paddingLeft + paddingRight).coerceAtLeast(suggestedMinimumWidth)
        val desiredHeight = totalHeight.coerceAtLeast(suggestedMinimumHeight)
        setMeasuredDimension(
            resolveSize(desiredWidth, widthMeasureSpec),
            resolveSize(desiredHeight, heightMeasureSpec)
        )
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val isRtl = layoutDirection == LAYOUT_DIRECTION_RTL
        val width = r - l
        val contentLeft = paddingLeft
        val contentRight = width - paddingRight
        val availWidth = (contentRight - contentLeft).coerceAtLeast(0)

        var curX = 0
        var curY = paddingTop
        var lineHeight = 0
        var isFirstInLine = true

        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.isGone) continue
            val cw = child.measuredWidth
            val ch = child.measuredHeight

            if (!isFirstInLine && curX + hGapPx + cw > availWidth) {
                curX = 0
                curY += lineHeight + vGapPx
                lineHeight = 0
                isFirstInLine = true
            }

            if (!isFirstInLine) {
                curX += hGapPx
            }

            val childLeft = if (isRtl) contentRight - curX - cw else contentLeft + curX
            val childRight = childLeft + cw
            child.layout(childLeft, curY, childRight, curY + ch)

            curX += cw
            lineHeight = max(lineHeight, ch)
            isFirstInLine = false
        }
    }
}
