package moe.shizuku.manager.home

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import androidx.core.graphics.ColorUtils
import kotlin.math.max

/**
 * Compact live line graph for the Experimental Tools toolbar Internet Speed HUD.
 * Plots real-time download (RX) and upload (TX) throughput curves with subtle fill.
 */
class NetSpeedGraphView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val maxSamples = 32
    private val rxHistory = ArrayDeque<Float>(maxSamples)
    private val txHistory = ArrayDeque<Float>(maxSamples)

    private var rxColor = Color.WHITE
    private var txColor = ColorUtils.setAlphaComponent(Color.WHITE, 145)

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f
        color = ColorUtils.setAlphaComponent(Color.WHITE, 32)
    }

    private val rxLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val txLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val rxFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val rxPath = Path()
    private val rxFillPath = Path()
    private val txPath = Path()

    init {
        val dp = resources.displayMetrics.density
        rxLinePaint.strokeWidth = 1.9f * dp
        txLinePaint.strokeWidth = 1.25f * dp
        repeat(maxSamples) {
            rxHistory.addLast(0f)
            txHistory.addLast(0f)
        }
        applyColors(Color.WHITE, ColorUtils.setAlphaComponent(Color.WHITE, 145))
    }

    fun applyColors(downloadColor: Int, uploadColor: Int) {
        rxColor = downloadColor
        txColor = uploadColor
        rxLinePaint.color = rxColor
        txLinePaint.color = txColor
        dotPaint.color = rxColor
        gridPaint.color = ColorUtils.setAlphaComponent(rxColor, 34)
        updateGradient(height)
        invalidate()
    }

    fun pushSample(rxBytesPerSec: Float, txBytesPerSec: Float) {
        if (rxHistory.size >= maxSamples) rxHistory.removeFirst()
        if (txHistory.size >= maxSamples) txHistory.removeFirst()
        rxHistory.addLast(rxBytesPerSec.coerceAtLeast(0f))
        txHistory.addLast(txBytesPerSec.coerceAtLeast(0f))
        invalidate()
    }

    fun clearSamples() {
        rxHistory.clear()
        txHistory.clear()
        repeat(maxSamples) {
            rxHistory.addLast(0f)
            txHistory.addLast(0f)
        }
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateGradient(h)
    }

    private fun updateGradient(h: Int) {
        if (h <= 0) return
        rxFillPaint.shader = LinearGradient(
            0f,
            0f,
            0f,
            h.toFloat(),
            ColorUtils.setAlphaComponent(rxColor, 68),
            ColorUtils.setAlphaComponent(rxColor, 0),
            Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 4f || h <= 4f) return

        val dp = resources.displayMetrics.density
        val padTop = 2.5f * dp
        val padBottom = 2f * dp
        val usableH = (h - padTop - padBottom).coerceAtLeast(2f)

        // Subtle baseline
        canvas.drawLine(0f, h - padBottom, w, h - padBottom, gridPaint)

        val peak = max(
            max(rxHistory.maxOrNull() ?: 0f, txHistory.maxOrNull() ?: 0f),
            16_384f // 16 KB/s floor so idle stays clean & flat near bottom
        )

        val count = rxHistory.size
        if (count < 2) return
        val stepX = w / (count - 1).toFloat()

        // Upload curve (TX)
        txPath.reset()
        var idx = 0
        for (v in txHistory) {
            val x = idx * stepX
            val y = padTop + usableH * (1f - (v / peak).coerceIn(0f, 1f))
            if (idx == 0) txPath.moveTo(x, y) else txPath.lineTo(x, y)
            idx++
        }
        canvas.drawPath(txPath, txLinePaint)

        // Download curve (RX) + area gradient
        rxPath.reset()
        rxFillPath.reset()
        var lastX = 0f
        var lastY = h - padBottom
        idx = 0
        for (v in rxHistory) {
            val x = idx * stepX
            val y = padTop + usableH * (1f - (v / peak).coerceIn(0f, 1f))
            if (idx == 0) {
                rxPath.moveTo(x, y)
                rxFillPath.moveTo(x, h - padBottom)
                rxFillPath.lineTo(x, y)
            } else {
                rxPath.lineTo(x, y)
                rxFillPath.lineTo(x, y)
            }
            lastX = x
            lastY = y
            idx++
        }
        rxFillPath.lineTo(lastX, h - padBottom)
        rxFillPath.close()

        canvas.drawPath(rxFillPath, rxFillPaint)
        canvas.drawPath(rxPath, rxLinePaint)
        canvas.drawCircle(lastX - 1.5f * dp, lastY, 2.2f * dp, dotPaint)
    }
}
