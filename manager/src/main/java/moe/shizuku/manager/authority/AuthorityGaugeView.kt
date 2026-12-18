package moe.shizuku.manager.authority

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import moe.shizuku.manager.utils.ThemeColors
import kotlin.math.cos
import kotlin.math.sin

/**
 * Sleek floating Material 3 Telemetry Arc Gauge for Shizuku Xtra Authority.
 * Designed to sit directly on the clean surface background (above the detail card):
 * - Precision outer micro-tick ring
 * - Thick rounded M3 track + glowing gradient active arc
 * - Floating radial indicator dot with surface halo cutout (no clunky needle)
 * - Crisp large score + tinted rounded Material pill badge for the current tier
 * - Smooth orbital scanning shimmer & breathing aura on every app boot
 */
class AuthorityGaugeView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val startAngle = 145f
    private val sweepTotal = 250f

    private var displayedScore = 0f
    private var targetScore = 0
    private var lowFloor = 12
    private var shellCeiling = 78
    private var absoluteCeiling = 100

    private var isScanning = false
    private var scanPhase = 0f
    private var pulsePhase = 0f
    private var scanStageLabel = "Probing authority…"
    private var tierSubtitle = "Initializing…"

    private val arcRect = RectF()
    private val auraRect = RectF()
    private val pillRect = RectF()

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val knobOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val knobInnerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val thresholdDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val pillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val scoreTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
    }

    private val captionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.MONOSPACE
    }

    private val pillTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }

    private val endLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.MONOSPACE
    }

    private var surfaceBgColor = Color.BLACK
    private var primaryColor = Color.parseColor("#B4A7FF")
    private var trackColor = Color.parseColor("#2A2A34")
    private var textPrimaryColor = Color.WHITE
    private var textSecondaryColor = Color.GRAY

    private var scoreAnimator: ValueAnimator? = null
    private var scanAnimator: ValueAnimator? = null
    private var pulseAnimator: ValueAnimator? = null

    private val scanStages = listOf(
        "PROBING UID & SELINUX",
        "AUDITING PERMISSIONS",
        "CHECKING DEVICE POLICY",
        "MEASURING CEILING"
    )

    init {
        refreshThemeColors()
    }

    fun refreshThemeColors() {
        val isNight = ThemeColors.isNightMode(context)
        primaryColor = ThemeColors.resolveAttr(
            context,
            androidx.appcompat.R.attr.colorPrimary,
            if (isNight) Color.parseColor("#C5B4FF") else Color.parseColor("#5B4BB7")
        )
        surfaceBgColor = ThemeColors.resolveAttr(
            context,
            android.R.attr.colorBackground,
            if (isNight) Color.parseColor("#121216") else Color.parseColor("#F7F7FA")
        )
        trackColor = ThemeColors.resolveAttr(
            context,
            com.google.android.material.R.attr.colorSurfaceContainerHighest,
            if (isNight) Color.parseColor("#262630") else Color.parseColor("#DFE0EB")
        )
        textPrimaryColor = ThemeColors.resolveAttr(
            context,
            android.R.attr.textColorPrimary,
            if (isNight) Color.WHITE else Color.parseColor("#181820")
        )
        textSecondaryColor = ThemeColors.resolveAttr(
            context,
            android.R.attr.textColorSecondary,
            if (isNight) Color.parseColor("#A8A6B8") else Color.parseColor("#5C5F72")
        )

        trackPaint.color = trackColor
        scoreTextPaint.color = textPrimaryColor
        captionPaint.color = textSecondaryColor
        endLabelPaint.color = textSecondaryColor
        knobInnerPaint.color = surfaceBgColor
    }

    fun startLiveScan(customLabel: String? = null) {
        refreshThemeColors()
        isScanning = true
        if (customLabel != null) {
            scanStageLabel = customLabel.uppercase()
        }
        scoreAnimator?.cancel()

        scanAnimator?.cancel()
        scanAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1400L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                scanPhase = anim.animatedValue as Float
                if (customLabel == null) {
                    val idx = ((System.currentTimeMillis() / 480L) % scanStages.size).toInt()
                    scanStageLabel = scanStages[idx]
                }
                invalidate()
            }
            start()
        }

        pulseAnimator?.cancel()
        pulseAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1200L
            repeatCount = ValueAnimator.INFINITE
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                pulsePhase = anim.animatedValue as Float
                invalidate()
            }
            start()
        }
        invalidate()
    }

    fun setAuthorityData(
        score: Int,
        lowFloorScore: Int,
        shellMaxCeiling: Int,
        absoluteMaxCeiling: Int,
        tierTitle: String,
        animate: Boolean = true
    ) {
        refreshThemeColors()
        isScanning = false
        scanAnimator?.cancel()
        pulseAnimator?.cancel()

        this.targetScore = score.coerceIn(0, absoluteMaxCeiling)
        this.lowFloor = lowFloorScore
        this.shellCeiling = shellMaxCeiling
        this.absoluteCeiling = absoluteMaxCeiling.coerceAtLeast(100)
        this.tierSubtitle = tierTitle

        scoreAnimator?.cancel()
        if (animate) {
            scoreAnimator = ValueAnimator.ofFloat(displayedScore, targetScore.toFloat()).apply {
                duration = 850L
                interpolator = DecelerateInterpolator(1.8f)
                addUpdateListener { anim ->
                    displayedScore = anim.animatedValue as Float
                    invalidate()
                }
                start()
            }
        } else {
            displayedScore = targetScore.toFloat()
            invalidate()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredW = dp(312f).toInt()
        val desiredH = dp(256f).toInt()
        setMeasuredDimension(
            resolveSize(desiredW, widthMeasureSpec),
            resolveSize(desiredH, heightMeasureSpec)
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width == 0 || height == 0) return

        val strokeW = dp(13.5f)
        val cx = width / 2f
        val availH = (height - paddingTop - paddingBottom).toFloat().coerceAtLeast(dp(160f))
        val availW = (width - paddingLeft - paddingRight).toFloat().coerceAtLeast(dp(180f))
        val cy = paddingTop + availH * 0.57f
        val outerExtent = kotlin.math.max(strokeW * 1.25f + dp(4f), dp(24f))
        val topMargin = dp(8f)
        val maxRadiusTop = cy - paddingTop - outerExtent - topMargin
        val maxRadiusWidth = availW / 2f - outerExtent - dp(8f)
        val maxRadiusBottom = (paddingTop + availH - cy - dp(24f)) / 0.68f
        val radius = minOf(maxRadiusWidth, maxRadiusTop, maxRadiusBottom, dp(102f)).coerceAtLeast(dp(56f))

        arcRect.set(cx - radius, cy - radius, cx + radius, cy + radius)
        trackPaint.strokeWidth = strokeW
        progressPaint.strokeWidth = strokeW
        glowPaint.strokeWidth = strokeW + dp(10f)

        val activeFraction = if (isScanning) -1f else (displayedScore / absoluteCeiling.toFloat()).coerceIn(0f, 1f)
        val activeColor = if (isScanning) primaryColor else scoreColor(displayedScore.toInt())

        // 1. Precision outer micro-ticks (36 clean ticks)
        val tickCount = 36
        val tickR1 = radius + strokeW * 0.85f
        val tickR2 = radius + strokeW * 1.18f
        tickPaint.strokeWidth = dp(1.8f)
        for (i in 0..tickCount) {
            val f = i.toFloat() / tickCount
            val angle = startAngle + sweepTotal * f
            val rad = Math.toRadians(angle.toDouble())
            val cosA = cos(rad).toFloat()
            val sinA = sin(rad).toFloat()

            val lit = if (isScanning) {
                val pingPong = if (scanPhase <= 0.5f) scanPhase * 2f else (1f - scanPhase) * 2f
                kotlin.math.abs(f - pingPong) < 0.14f
            } else {
                f <= activeFraction
            }
            tickPaint.color = if (lit) activeColor else textSecondaryColor
            tickPaint.alpha = if (lit) 220 else 55
            val extra = if (i % 6 == 0) dp(2.5f) else 0f
            canvas.drawLine(
                cx + tickR1 * cosA,
                cy + tickR1 * sinA,
                cx + (tickR2 + extra) * cosA,
                cy + (tickR2 + extra) * sinA,
                tickPaint
            )
        }

        // 2. Clean rounded track
        canvas.drawArc(arcRect, startAngle, sweepTotal, false, trackPaint)

        // 3. Subtle threshold dots (Shell Ceiling & Low Floor) right inside the track
        drawThresholdDot(canvas, cx, cy, radius, lowFloor, 110)
        drawThresholdDot(canvas, cx, cy, radius, shellCeiling, 165)

        if (isScanning) {
            // Soft breathing outer aura ring
            val auraExpand = dp(4f) + pulsePhase * dp(16f)
            auraRect.set(
                arcRect.left - auraExpand,
                arcRect.top - auraExpand,
                arcRect.right + auraExpand,
                arcRect.bottom + auraExpand
            )
            glowPaint.strokeWidth = dp(3f)
            glowPaint.color = primaryColor
            glowPaint.alpha = ((1f - pulsePhase) * 120f).toInt().coerceIn(0, 255)
            canvas.drawArc(auraRect, startAngle, sweepTotal, false, glowPaint)

            // Smooth sweeping orbital scanner arc
            val beamSpan = 62f
            val pingPong = if (scanPhase <= 0.5f) scanPhase * 2f else (1f - scanPhase) * 2f
            val beamStart = startAngle + pingPong * (sweepTotal - beamSpan)

            glowPaint.strokeWidth = strokeW + dp(10f)
            glowPaint.color = primaryColor
            glowPaint.alpha = 48
            canvas.drawArc(arcRect, beamStart, beamSpan, false, glowPaint)

            progressPaint.shader = null
            progressPaint.color = primaryColor
            progressPaint.alpha = 245
            canvas.drawArc(arcRect, beamStart, beamSpan, false, progressPaint)

            // Glowing leading orb at beam center
            drawIndicatorKnob(canvas, cx, cy, radius, beamStart + beamSpan / 2f, primaryColor)

            // Center scanning typography
            scoreTextPaint.textSize = sp(24f)
            scoreTextPaint.color = textPrimaryColor
            canvas.drawText("SCANNING", cx, cy - dp(4f), scoreTextPaint)

            captionPaint.textSize = sp(10.5f)
            canvas.drawText("LIVE BOOT TELEMETRY", cx, cy + dp(14f), captionPaint)

            drawTierPill(canvas, cx, cy + dp(40f), scanStageLabel, primaryColor)
        } else {
            val sweep = sweepTotal * activeFraction

            if (sweep > 0.5f) {
                // Soft ambient glow halo behind the active sweep
                glowPaint.strokeWidth = strokeW + dp(10f)
                glowPaint.color = activeColor
                glowPaint.alpha = if (ThemeColors.isNightMode(context)) 46 else 32
                canvas.drawArc(arcRect, startAngle, sweep, false, glowPaint)

                // Smooth tonal gradient across the active arc
                val startTone = ThemeColors.info(context)
                val midTone = activeColor
                val grad = SweepGradient(
                    cx,
                    cy,
                    intArrayOf(startTone, midTone, activeColor),
                    floatArrayOf(0f, 0.55f, 1f)
                )
                val matrix = Matrix()
                matrix.setRotate(startAngle - 10f, cx, cy)
                grad.setLocalMatrix(matrix)
                progressPaint.shader = grad
                progressPaint.alpha = 255
                canvas.drawArc(arcRect, startAngle, sweep, false, progressPaint)
            }

            // Crisp floating radial dot indicator on tip of arc
            drawIndicatorKnob(canvas, cx, cy, radius, startAngle + sweep, activeColor)

            // Large bold score
            scoreTextPaint.textSize = sp(46f)
            scoreTextPaint.color = textPrimaryColor
            canvas.drawText("${displayedScore.toInt()}", cx, cy + dp(2f), scoreTextPaint)

            captionPaint.textSize = sp(11f)
            canvas.drawText("OUT OF $absoluteCeiling", cx, cy + dp(20f), captionPaint)

            // Sleek tinted pill badge for tier name
            val shortTier = if (tierSubtitle.length > 26) tierSubtitle.take(25) + "…" else tierSubtitle
            drawTierPill(canvas, cx, cy + dp(46f), shortTier, activeColor)
        }

        // Minimalist endpoint scale captions ("0" and "100") tucked cleanly beneath arc ends
        endLabelPaint.textSize = sp(10.5f)
        endLabelPaint.alpha = 170
        drawEndpointLabel(canvas, cx, cy, radius + dp(2f), startAngle + 6f, "0")
        drawEndpointLabel(canvas, cx, cy, radius + dp(2f), startAngle + sweepTotal - 6f, "$absoluteCeiling")
    }

    private fun drawThresholdDot(canvas: Canvas, cx: Float, cy: Float, radius: Float, value: Int, alpha: Int) {
        val frac = (value.toFloat() / absoluteCeiling.toFloat()).coerceIn(0f, 1f)
        val rad = Math.toRadians((startAngle + sweepTotal * frac).toDouble())
        val x = cx + radius * cos(rad).toFloat()
        val y = cy + radius * sin(rad).toFloat()
        thresholdDotPaint.color = textPrimaryColor
        thresholdDotPaint.alpha = alpha
        canvas.drawCircle(x, y, dp(2.4f), thresholdDotPaint)
    }

    private fun drawIndicatorKnob(canvas: Canvas, cx: Float, cy: Float, radius: Float, angleDeg: Float, color: Int) {
        val rad = Math.toRadians(angleDeg.toDouble())
        val x = cx + radius * cos(rad).toFloat()
        val y = cy + radius * sin(rad).toFloat()
        knobInnerPaint.color = surfaceBgColor
        knobOuterPaint.color = color
        canvas.drawCircle(x, y, dp(9.5f), knobInnerPaint)
        canvas.drawCircle(x, y, dp(6.5f), knobOuterPaint)
    }

    private fun drawTierPill(canvas: Canvas, cx: Float, cy: Float, text: String, accentColor: Int) {
        pillTextPaint.textSize = sp(11.5f)
        val textW = pillTextPaint.measureText(text)
        val padH = dp(14f)
        val pillH = dp(26f)
        pillRect.set(cx - textW / 2f - padH, cy - pillH / 2f, cx + textW / 2f + padH, cy + pillH / 2f)

        pillBgPaint.color = accentColor
        pillBgPaint.alpha = if (ThemeColors.isNightMode(context)) 46 else 30
        canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, pillBgPaint)

        pillTextPaint.color = accentColor
        val fm = pillTextPaint.fontMetrics
        val baseline = cy - (fm.ascent + fm.descent) / 2f
        canvas.drawText(text, cx, baseline, pillTextPaint)
    }

    private fun drawEndpointLabel(canvas: Canvas, cx: Float, cy: Float, radius: Float, angleDeg: Float, label: String) {
        val rad = Math.toRadians(angleDeg.toDouble())
        val x = cx + radius * cos(rad).toFloat()
        val y = cy + radius * sin(rad).toFloat() + dp(18f)
        canvas.drawText(label, x, y, endLabelPaint)
    }

    private fun scoreColor(score: Int): Int = when {
        score >= 85 -> ThemeColors.accent(context)
        score >= 65 -> ThemeColors.success(context)
        score >= 35 -> ThemeColors.warning(context)
        else -> ThemeColors.danger(context)
    }

    override fun onDetachedFromWindow() {
        scoreAnimator?.cancel()
        scanAnimator?.cancel()
        pulseAnimator?.cancel()
        super.onDetachedFromWindow()
    }

    private fun dp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    private fun sp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)
}
