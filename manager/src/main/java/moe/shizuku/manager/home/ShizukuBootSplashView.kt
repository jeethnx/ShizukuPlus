package moe.shizuku.manager.home

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Bundle
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import androidx.core.graphics.PathParser
import androidx.core.graphics.toColorInt
import androidx.core.graphics.withClip
import androidx.core.graphics.withSave
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import moe.shizuku.manager.app.ThemeHelper
import moe.shizuku.manager.utils.ThemeColors
import kotlin.math.atan2
import kotlin.math.min
import kotlin.math.sin

/**
 * Animated Shizuku+ boot splash overlay matching the Shizuku cat, hexagon,
 * and royal-blue circle layers anchored into the bottom-left corner of the screen:
 *
 * 1. Large blue circle pops up first from the bottom-left corner (0, h).
 * 2. Light periwinkle hexagon pops up next inside the circle.
 * 3. 750ms (3/4 s) later, the white Shizuku cat emerges from the same corner.
 * 4. Cat blinks twice.
 * 5. Cat meows (simple open mouth hole matching its eyes) as a bold, ultra-chunky
 *    capsule-edged white "+" spins out from the cat into place beside it.
 * 6. Cat looks at the "+", blinks, looks back forward, blinks again, then fades into Home.
 */
@SuppressLint("ViewConstructor")
class ShizukuBootSplashView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    companion object {
        private var hasPlayedInProcess = false

        // Official Shizuku hexagon & cat body geometry in 108x108 icon space
        // (derived from manager/src/main/res/drawable/ic_monochrome.xml).
        private const val HEXAGON_PATH_DATA =
            "M63.8,37.0 L43.2,37.0 L32.9,54.85 L43.2,72.7 L63.8,72.7 L74.1,54.85 Z"
        private const val CAT_BODY_PATH_DATA =
            "M64,57.5 a26.52,26.52 0,0 0,-4 -1,25.47 25.47,0 0,0 -9,0.5 25.48,25.48 0,0 0,-9 -5,24.92 24.92,0 0,0 -5,-1 24.8,24.8 0,0 0,-9.5 -10.5 A20.55,20.55 0,0 0,21 51 a26,26 0,0 0,-11 8 L0,68 L0,108 L54,108 L58,84 a27.67,27.67 0,0 0,1 -14,30.15 30.15,0 0,0 4,-8 A37.08,37.08 0,0 0,64 57.5 Z"

        // Screen bottom-left corner (0, height) maps to (ORIGIN_U, ORIGIN_V) in 108-space.
        private const val ORIGIN_U = 14.5f
        private const val ORIGIN_V = 88.8f
        private const val SPAN_U = 78.0f

        // Larger blue circle placed symmetrically around both the cat and hexagon
        // with balanced spacing all around the outer edges.
        private const val CIRCLE_CX_U = 45.2f
        private const val CIRCLE_CY_V = 60.8f
        private const val CIRCLE_R_U = 44.5f

        private const val LEFT_EYE_X = 28.25f
        private const val LEFT_EYE_Y = 61.75f
        private const val RIGHT_EYE_X = 46.75f
        private const val RIGHT_EYE_Y = 70.50f
        private const val EYE_RADIUS = 2.48f

        // Mouth center directly below midpoint of the two tilted eyes
        private const val MOUTH_U = (LEFT_EYE_X + RIGHT_EYE_X) * 0.5f - 0.427f * 5.6f
        private const val MOUTH_V = (LEFT_EYE_Y + RIGHT_EYE_Y) * 0.5f + 0.904f * 5.6f

        private val HEAD_TILT_DEG = Math.toDegrees(
            atan2((RIGHT_EYE_Y - LEFT_EYE_Y).toDouble(), (RIGHT_EYE_X - LEFT_EYE_X).toDouble())
        ).toFloat()

        // Default Shizuku Indigo palette (used when "shizuku" theme is active)
        private val DEFAULT_COLOR_CIRCLE = "#4354C4".toColorInt()
        private val DEFAULT_COLOR_HEXAGON = "#7886DD".toColorInt()
        private const val COLOR_CAT = Color.WHITE

        // Timeline (milliseconds)
        private const val CIRCLE_START = 0f
        private const val CIRCLE_END = 360f

        private const val HEX_START = 260f
        private const val HEX_END = 560f

        // Exact 3/4 second (750ms) after hexagon settles
        private const val CAT_START = 1310f
        private const val CAT_END = 1720f

        private const val BLINK1_START = 1780f
        private const val BLINK1_END = 1940f

        private const val BLINK2_START = 2040f
        private const val BLINK2_END = 2200f

        private const val MEOW_START = 2270f
        private const val MEOW_END = 2720f

        private const val PLUS_START = 2330f
        private const val PLUS_END = 2820f

        private const val LOOK_START = 2800f
        private const val LOOK_END = 3080f

        private const val BLINK3_START = 3160f
        private const val BLINK3_END = 3340f

        // Look back forward clearly, blink twice, hold pause, then reveal Home
        private const val LOOK_BACK_START = 3460f
        private const val LOOK_BACK_END = 3740f

        private const val BLINK4_START = 3880f
        private const val BLINK4_END = 4060f

        private const val BLINK5_START = 4160f
        private const val BLINK5_END = 4340f

        // Deliberate 540ms pause after the final forward blink before launching into Home
        private const val FADE_OUT_START = 4880f
        private const val FADE_OUT_END = 5240f

        fun attachOverlay(
            activity: Activity,
            intent: Intent? = null,
            savedInstanceState: Bundle? = null,
            forcePlay: Boolean = false
        ): ShizukuBootSplashView? {
            if (!forcePlay) {
                if ((savedInstanceState != null) || hasPlayedInProcess) return null
                val action = intent?.action
                if (action != null && action != Intent.ACTION_MAIN) return null
                hasPlayedInProcess = true
            }

            val hostRoot = activity.findViewById<ViewGroup>(android.R.id.content) ?: return null
            for (i in hostRoot.childCount - 1 downTo 0) {
                val child = hostRoot.getChildAt(i)
                if (child is ShizukuBootSplashView) {
                    hostRoot.removeViewAt(i)
                }
            }

            val splashView = ShizukuBootSplashView(activity).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                elevation = 100f
            }
            hostRoot.addView(splashView)
            splashView.start()
            return splashView
        }
    }

    private val density = resources.displayMetrics.density
    private fun dp(value: Float): Float = value * density

    private val isNight = ThemeColors.isNightMode(context)
    private val emblemColors = ThemeHelper.getBootEmblemColors(context)
    private val circleColor = emblemColors.getOrElse(0) { DEFAULT_COLOR_CIRCLE }
    private val hexagonColor = emblemColors.getOrElse(1) { DEFAULT_COLOR_HEXAGON }
    private val backdropColor = ThemeColors.resolveAttr(
        context,
        android.R.attr.colorBackground,
        if (isNight) Color.BLACK else "#FFFBFE".toColorInt()
    )

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = backdropColor
        style = Paint.Style.FILL
    }
    private val circlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = circleColor
        style = Paint.Style.FILL
    }
    private val hexagonPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = hexagonColor
        style = Paint.Style.FILL
    }
    private val catShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = "#26182055".toColorInt()
        style = Paint.Style.FILL
    }
    private val catPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = COLOR_CAT
        style = Paint.Style.FILL
    }
    private val faceDetailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = circleColor
        style = Paint.Style.FILL
    }
    private val plusOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = circleColor
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val plusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val hexagonPath: Path = PathParser.createPathFromPathData(HEXAGON_PATH_DATA)
    private val catPath: Path = PathParser.createPathFromPathData(CAT_BODY_PATH_DATA)
    private val circleClipPath = Path()
    private val ovalRect = RectF()

    private val overshootCircle = OvershootInterpolator(1.12f)
    private val overshootHex = OvershootInterpolator(1.22f)
    private val overshootCat = OvershootInterpolator(1.06f)
    private val overshootPlus = OvershootInterpolator(1.28f)
    private val decelerate = DecelerateInterpolator()

    private var insetRight = 0
    private var elapsedMs = 0f
    private var timelineAnimator: ValueAnimator? = null
    private var dismissAnimator: ValueAnimator? = null
    private var isDismissing = false

    init {
        isClickable = true
        isFocusable = true

        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            insetRight = sys.right
            insets
        }
        ViewCompat.requestApplyInsets(this)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        ViewCompat.requestApplyInsets(this)
    }

    override fun onDetachedFromWindow() {
        timelineAnimator?.cancel()
        timelineAnimator = null
        dismissAnimator?.cancel()
        dismissAnimator = null
        super.onDetachedFromWindow()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_UP && elapsedMs > 500f && !isDismissing) {
            dismissQuickly()
        }
        return true
    }

    fun start() {
        timelineAnimator?.cancel()
        isDismissing = false
        alpha = 1f
        elapsedMs = 0f

        val startTime = SystemClock.uptimeMillis()
        timelineAnimator = ValueAnimator.ofFloat(0f, FADE_OUT_END).apply {
            duration = FADE_OUT_END.toLong()
            interpolator = LinearInterpolator()
            addUpdateListener {
                elapsedMs = (SystemClock.uptimeMillis() - startTime).toFloat()
                    .coerceAtMost(FADE_OUT_END)
                invalidate()
            }
            addListener(
                object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        removeSelf()
                    }
                }
            )
            start()
        }
    }

    private fun dismissQuickly() {
        if (isDismissing) return
        isDismissing = true
        timelineAnimator?.cancel()
        dismissAnimator?.cancel()
        dismissAnimator = ValueAnimator.ofFloat(alpha, 0f).apply {
            duration = 200L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                alpha = it.animatedValue as Float
            }
            addListener(
                object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        removeSelf()
                    }
                }
            )
            start()
        }
    }

    private fun removeSelf() {
        (parent as? ViewGroup)?.removeView(this)
    }

    private fun progress(start: Float, end: Float): Float {
        if (elapsedMs <= start) return 0f
        if (elapsedMs >= end) return 1f
        return (elapsedMs - start) / (end - start)
    }

    private fun blinkEyeScaleY(start: Float, end: Float): Float {
        val p = progress(start, end)
        if (p <= 0f || p >= 1f) return 1f
        val closeAmt = sin(p * Math.PI).toFloat()
        return 1f - 0.92f * closeAmt
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val fadeProgress = progress(FADE_OUT_START, FADE_OUT_END)
        val overallAlpha = if (fadeProgress > 0f) {
            1f - decelerate.getInterpolation(fadeProgress)
        } else {
            1f
        }
        if (overallAlpha <= 0f) return

        // Solid backdrop
        bgPaint.alpha = (255f * overallAlpha).toInt()
        canvas.drawRect(0f, 0f, w, h, bgPaint)

        // Corner composition scale anchored directly to the true bottom-left corner (0, h)
        val cornerBlockWidth = (min(w, h) * 0.72f).coerceIn(dp(230f), dp(360f))
        val unitScale = cornerBlockWidth / SPAN_U

        fun toScreenX(u: Float): Float = (u - ORIGIN_U) * unitScale
        fun toScreenY(v: Float): Float = h + (v - ORIGIN_V) * unitScale

        val finalCircleCx = toScreenX(CIRCLE_CX_U)
        val finalCircleCy = toScreenY(CIRCLE_CY_V)
        val finalCircleR = CIRCLE_R_U * unitScale

        // 1. Large blue circle pops up first from the bottom-left corner (0, h)
        val circleRaw = progress(CIRCLE_START, CIRCLE_END)
        if (circleRaw > 0f) {
            val circleScale = (0.05f + 0.95f * overshootCircle.getInterpolation(circleRaw))
                .coerceAtLeast(0.01f)
            val circleAlpha = (circleRaw * 3f).coerceIn(0f, 1f) * overallAlpha

            canvas.withSave {
                canvas.translate(0f, h)
                canvas.scale(circleScale, circleScale)
                canvas.translate(0f, -h)

                circlePaint.alpha = (255f * circleAlpha).toInt()
                canvas.drawCircle(finalCircleCx, finalCircleCy, finalCircleR, circlePaint)

                // 2. Hexagon pops up next from the bottom-left corner inside the circle
                val hexRaw = progress(HEX_START, HEX_END)
                if (hexRaw > 0f) {
                    val hexEase = overshootHex.getInterpolation(hexRaw)
                    val hexSlideT = decelerate.getInterpolation(hexRaw)
                    val hexAlpha = (hexRaw * 2.4f).coerceIn(0f, 1f) * overallAlpha

                    circleClipPath.reset()
                    circleClipPath.addCircle(finalCircleCx, finalCircleCy, finalCircleR, Path.Direction.CW)

                    canvas.withClip(circleClipPath) {
                        canvas.withSave {
                            canvas.translate(0f, h)
                            canvas.scale(unitScale, unitScale)
                            canvas.translate(-ORIGIN_U, -ORIGIN_V)

                            val hexTx = -26f * (1f - hexSlideT)
                            val hexTy = 26f * (1f - hexSlideT)
                            val hexScale = 0.55f + 0.45f * hexEase
                            canvas.translate(hexTx, hexTy)
                            canvas.translate(ORIGIN_U, ORIGIN_V)
                            canvas.scale(hexScale, hexScale)
                            canvas.translate(-ORIGIN_U, -ORIGIN_V)

                            hexagonPaint.alpha = (255f * hexAlpha).toInt()
                            canvas.drawPath(hexagonPath, hexagonPaint)
                        }
                    }
                }
            }
        }

        // 3. 3/4 second (750ms) later, the white Shizuku cat emerges from the bottom-left corner
        val catRaw = progress(CAT_START, CAT_END)
        if (catRaw > 0f) {
            val catEase = overshootCat.getInterpolation(catRaw)
            val catSlideT = decelerate.getInterpolation(catRaw)
            val catAlpha = (catRaw * 2.8f).coerceIn(0f, 1f) * overallAlpha

            val meowRaw = progress(MEOW_START, MEOW_END)
            val meowWave = if (meowRaw > 0f && meowRaw < 1f) {
                sin(meowRaw * Math.PI).toFloat()
            } else {
                0f
            }
            val lookToPlus = decelerate.getInterpolation(progress(LOOK_START, LOOK_END))
            val lookBack = decelerate.getInterpolation(progress(LOOK_BACK_START, LOOK_BACK_END))
            val lookEase = (lookToPlus - lookBack).coerceIn(0f, 1f)

            val headBobY = -1.5f * meowWave
            val headTilt = -1.6f * meowWave + 2.0f * lookEase

            canvas.withSave {
                canvas.translate(0f, h)
                canvas.scale(unitScale, unitScale)
                canvas.translate(-ORIGIN_U, -ORIGIN_V)

                val catTx = -42f * (1f - catSlideT)
                val catTy = 42f * (1f - catSlideT)
                val catScale = 0.78f + 0.22f * catEase

                canvas.translate(catTx, catTy + headBobY)
                canvas.translate(ORIGIN_U, ORIGIN_V)
                canvas.scale(catScale, catScale)
                canvas.rotate(headTilt)
                canvas.translate(-ORIGIN_U, -ORIGIN_V)

                // Subtle edge shadow for clean depth against the blue circle & hexagon
                catShadowPaint.alpha = (38f * catAlpha).toInt()
                canvas.withSave {
                    canvas.translate(0.9f, 0.7f)
                    canvas.drawPath(catPath, catShadowPaint)
                }

                // Pure white cat body anchored seamlessly into bottom-left corner
                catPaint.alpha = (255f * catAlpha).toInt()
                canvas.drawPath(catPath, catPaint)

                // Blink scale across blinks 1, 2, post-look blink 3, and forward blinks 4 & 5
                val eyeScaleY = min(
                    min(
                        blinkEyeScaleY(BLINK1_START, BLINK1_END),
                        blinkEyeScaleY(BLINK2_START, BLINK2_END)
                    ),
                    min(
                        blinkEyeScaleY(BLINK3_START, BLINK3_END),
                        min(
                            blinkEyeScaleY(BLINK4_START, BLINK4_END),
                            blinkEyeScaleY(BLINK5_START, BLINK5_END)
                        )
                    )
                )

                // Cat looks toward the "+" sign after meowing
                val eyeLookDx = 1.95f * lookEase
                val eyeLookDy = -0.95f * lookEase

                faceDetailPaint.alpha = (255f * catAlpha).toInt()
                drawCatEye(canvas, LEFT_EYE_X + eyeLookDx, LEFT_EYE_Y + eyeLookDy, eyeScaleY)
                drawCatEye(canvas, RIGHT_EYE_X + eyeLookDx, RIGHT_EYE_Y + eyeLookDy, eyeScaleY)

                // Simple open mouth hole matching the eye color (disappears cleanly after meow)
                if (meowWave > 0.02f) {
                    drawMeowMouthHole(canvas, meowWave, catAlpha)
                }
            }
        }

        // 4. Bold, very chunky white capsule "+" spinning out from the cat into place beside the circle
        val plusRaw = progress(PLUS_START, PLUS_END)
        if (plusRaw > 0f) {
            val moveT = decelerate.getInterpolation(plusRaw)
            val scaleT = overshootPlus.getInterpolation(plusRaw)
            val plusAlpha = (plusRaw * 3.0f).coerceIn(0f, 1f) * overallAlpha

            val startX = toScreenX(MOUTH_U)
            val startY = toScreenY(MOUTH_V)

            val circleRightEdge = finalCircleCx + finalCircleR
            val armHalfBase = dp(25f)
            val strokeBase = dp(26f)
            val rightPadding = armHalfBase + strokeBase * 0.5f + dp(14f)

            val targetPlusX = (circleRightEdge + dp(54f))
                .coerceAtMost(w - insetRight - rightPadding)
            val targetPlusY = finalCircleCy - finalCircleR * 0.14f

            // Arc gently upward as it launches out from the cat's mouth and spins into place
            val arcLift = -dp(34f) * sin(moveT * Math.PI).toFloat()
            val curPlusX = startX + (targetPlusX - startX) * moveT
            val curPlusY = startY + (targetPlusY - startY) * moveT + arcLift

            val curScale = (0.14f + 0.86f * scaleT).coerceAtLeast(0.05f)
            val armHalf = armHalfBase * curScale
            val strokeThickness = strokeBase * curScale
            // Full 360-degree clockwise spin landing cleanly upright at 0 deg
            val spinAngle = -360f * (1f - moveT)

            canvas.withSave {
                canvas.translate(curPlusX, curPlusY)
                canvas.rotate(spinAngle)

                if (!isNight) {
                    plusOutlinePaint.strokeWidth = strokeThickness + dp(4f)
                    plusOutlinePaint.alpha = (230f * plusAlpha).toInt()
                    canvas.drawLine(-armHalf, 0f, armHalf, 0f, plusOutlinePaint)
                    canvas.drawLine(0f, -armHalf, 0f, armHalf, plusOutlinePaint)
                }

                plusPaint.strokeWidth = strokeThickness
                plusPaint.alpha = (255f * plusAlpha).toInt()
                canvas.drawLine(-armHalf, 0f, armHalf, 0f, plusPaint)
                canvas.drawLine(0f, -armHalf, 0f, armHalf, plusPaint)
            }
        }
    }

    private fun drawCatEye(canvas: Canvas, cx: Float, cy: Float, scaleY: Float) {
        val rx = if (scaleY < 0.99f) EYE_RADIUS * (1f + 0.14f * (1f - scaleY)) else EYE_RADIUS
        val ry = (EYE_RADIUS * scaleY).coerceAtLeast(0.28f)
        canvas.withSave {
            canvas.translate(cx, cy)
            canvas.rotate(HEAD_TILT_DEG)
            ovalRect.left = -rx
            ovalRect.top = -ry
            ovalRect.right = rx
            ovalRect.bottom = ry
            canvas.drawOval(ovalRect, faceDetailPaint)
        }
    }

    private fun drawMeowMouthHole(canvas: Canvas, openAmount: Float, alphaFactor: Float) {
        val rx = 2.45f * openAmount
        val ry = 3.05f * openAmount
        faceDetailPaint.alpha = (255f * alphaFactor * openAmount.coerceAtLeast(0.25f)).toInt()
        canvas.withSave {
            canvas.translate(MOUTH_U, MOUTH_V)
            canvas.rotate(HEAD_TILT_DEG)
            ovalRect.left = -rx
            ovalRect.top = -ry
            ovalRect.right = rx
            ovalRect.bottom = ry
            canvas.drawOval(ovalRect, faceDetailPaint)
        }
    }
}
