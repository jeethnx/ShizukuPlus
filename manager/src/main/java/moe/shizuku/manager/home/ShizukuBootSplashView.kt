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
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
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
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * Animated Shizuku Xtra boot splash overlay matching the Shizuku cat, hexagon,
 * and theme-matched circle layers anchored into the bottom-left corner:
 *
 * 1. Large theme-colored circle pops up first from the bottom-left corner (0, h).
 * 2. Lighter theme hexagon pops up next inside the circle.
 * 3. 750ms (3/4 s) later, the pure-white Shizuku cat emerges from the same corner.
 * 4. Cat blinks twice and meows.
 * 5. The original ultra-chunky white "+" (armHalf=25dp, stroke=26dp) launches out from
 *    the cat and spins into an "X" (45 deg); matching ultra-chunky "t" and "r" drop out
 *    of it, and matching ultra-chunky "a" bounces all the way to the right screen edge
 *    and rebounds back into place next to "tr" to spell pure-white "Xtra".
 * 6. Cat tracks the animation, blinks at "Xtra", looks back forward, blinks twice,
 *    holds a brief pause, and smoothly fades into Home.
 */
@SuppressLint("ViewConstructor")
class ShizukuBootSplashView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    companion object {
        private var hasPlayedInProcess = false

        // Official Shizuku hexagon (exact 108-space coordinates from official launcher icon) & cat body geometry.
        // Right lower cheek extends as one unbroken circular arc (r=27.67) past the screen bottom
        // (ORIGIN_V=88.8 -> 101.5) so where the cat meets the bottom edge is seamlessly curved.
        private const val HEXAGON_PATH_DATA =
            "M66.69,36.25 L44.56,36.25 L33.50,56.00 L44.56,75.75 L66.69,75.75 L77.75,56.00 Z"
        private const val CAT_BODY_PATH_DATA =
            "M64,57.5 a26.52,26.52 0,0 0,-4 -1,25.47 25.47,0 0,0 -9,0.5 25.48,25.48 0,0 0,-9 -5,24.92 24.92,0 0,0 -5,-1 24.8,24.8 0,0 0,-9.5 -10.5 A20.55,20.55 0,0 0,21 51 a26,26 0,0 0,-11 8 L0,68 L0,108 L40.05,108 L40.05,101.5 A27.67,27.67 0,0 0,59 70 a30.15,30.15 0,0 0,4 -8 A37.08,37.08 0,0 0,64 57.5 Z"

        // Screen bottom-left corner (0, height) maps to (ORIGIN_U, ORIGIN_V) in 108-space.
        private const val ORIGIN_U = 14.5f
        private const val ORIGIN_V = 88.8f
        private const val SPAN_U = 78.0f

        // Larger symmetrical theme circle framing both the cat and hexagon
        private const val CIRCLE_CX_U = 45.2f
        private const val CIRCLE_CY_V = 60.8f
        private const val CIRCLE_R_U = 50.5f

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

        // Default Shizuku Indigo palette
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

        // Original chunky "+" launches out from the cat and spins into an "X" (0 -> 360 -> 405 deg)
        private const val X_START = 2330f
        private const val X_END = 2900f

        // Matching chunky "t" drops out of the "X", followed by "r" cascading into place
        private const val T_START = 2880f
        private const val T_END = 3280f

        private const val R_START = 3100f
        private const val R_END = 3460f

        // Matching chunky "a" bounces to the right screen edge and rebounds back into place
        private const val A_LAUNCH_START = 3340f
        private const val A_WALL_HIT = 3760f
        private const val A_SETTLE_END = 4240f

        private const val LOOK_START = 2820f
        private const val LOOK_END = 3120f

        private const val BLINK3_START = 4300f
        private const val BLINK3_END = 4480f

        // Look back forward clearly, blink twice, hold pause, then reveal Home
        private const val LOOK_BACK_START = 4580f
        private const val LOOK_BACK_END = 4860f

        private const val BLINK4_START = 4980f
        private const val BLINK4_END = 5160f

        private const val BLINK5_START = 5260f
        private const val BLINK5_END = 5440f

        // Deliberate 520ms pause after the final forward blink before launching into Home
        private const val FADE_OUT_START = 5960f
        private const val FADE_OUT_END = 6320f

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
    private val letterOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val letterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val letterFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }

    private val hexagonPath: Path = PathParser.createPathFromPathData(HEXAGON_PATH_DATA)
    private val catPath: Path = PathParser.createPathFromPathData(CAT_BODY_PATH_DATA)
    private val circleClipPath = Path()
    private val glyphPath = Path()
    private val aOuterPath = Path()
    private val aStemPath = Path()
    private val aHolePath = Path()
    private val ovalRect = RectF()

    private val overshootCircle = OvershootInterpolator(1.12f)
    private val overshootHex = OvershootInterpolator(1.22f)
    private val overshootCat = OvershootInterpolator(1.06f)
    private val overshootLetter = OvershootInterpolator(1.24f)
    private val decelerate = DecelerateInterpolator()

    private var insetTop = 0
    private var insetRight = 0
    private var elapsedMs = 0f
    private var timelineAnimator: ValueAnimator? = null
    private var dismissAnimator: ValueAnimator? = null
    private var isDismissing = false

    private val meowLock = Any()
    private var meowTrack: AudioTrack? = null
    @Volatile
    private var hasPlayedMeowSound = false
    @Volatile
    private var isDetachedOrDisposed = false

    init {
        isClickable = true
        isFocusable = true

        // Pre-build the ultra-chunky filled geometric lowercase "a" matching the 26dp X weight
        buildChunkyAGlyphPath()

        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            val sys = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            insetTop = sys.top
            insetRight = sys.right
            insets
        }
        ViewCompat.requestApplyInsets(this)
    }

    private fun buildChunkyAGlyphPath() {
        aOuterPath.reset()
        aStemPath.reset()
        aHolePath.reset()

        // Pillowy rounded bowl + matching 21dp pill right stem (total height ~51dp, baseline +30.5dp)
        ovalRect.set(-dp(24f), -dp(19.5f), dp(19f), dp(30.5f))
        aOuterPath.addOval(ovalRect, Path.Direction.CW)

        ovalRect.set(dp(4f), -dp(19.5f), dp(25f), dp(30.5f))
        aStemPath.addRoundRect(ovalRect, dp(10.5f), dp(10.5f), Path.Direction.CW)
        aOuterPath.op(aStemPath, Path.Op.UNION)

        // Crisp open center counter hole so the ultra-chunky "a" stays unmistakably legible
        ovalRect.set(-dp(9.5f), -dp(2.5f), dp(4.5f), dp(14.5f))
        aHolePath.addOval(ovalRect, Path.Direction.CW)
        aOuterPath.op(aHolePath, Path.Op.DIFFERENCE)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        ViewCompat.requestApplyInsets(this)
    }

    override fun onDetachedFromWindow() {
        isDetachedOrDisposed = true
        timelineAnimator?.cancel()
        timelineAnimator = null
        dismissAnimator?.cancel()
        dismissAnimator = null
        releaseMeowTrack()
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
        isDetachedOrDisposed = false
        hasPlayedMeowSound = false
        alpha = 1f
        elapsedMs = 0f
        prepareMeowSoundAsync()

        val startTime = SystemClock.uptimeMillis()
        timelineAnimator = ValueAnimator.ofFloat(0f, FADE_OUT_END).apply {
            duration = FADE_OUT_END.toLong()
            interpolator = LinearInterpolator()
            addUpdateListener {
                elapsedMs = (SystemClock.uptimeMillis() - startTime).toFloat()
                    .coerceAtMost(FADE_OUT_END)
                if (!hasPlayedMeowSound && elapsedMs >= MEOW_START) {
                    hasPlayedMeowSound = true
                    playMeowSoundIfReady()
                }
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

    private fun prepareMeowSoundAsync() {
        releaseMeowTrack()
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (am != null && am.ringerMode != AudioManager.RINGER_MODE_NORMAL) return

        Thread({
            if (isDetachedOrDisposed) return@Thread
            try {
                // Exact moui feline trill-meow ("mrr-ow~") from MiVoice (MiSound.MEOW)
                val sampleRate = 22050
                val totalSamples = (0.68f * sampleRate).toInt()
                val out = FloatArray(totalSamples)
                val oSize = (0.60f * sampleRate).toInt()
                var ph = 0.0
                for (i in 0 until oSize) {
                    val t = i.toFloat() / oSize
                    val arch = sin(PI * t).toFloat().coerceAtLeast(0f)
                    val trill = if (t < 0.28f) sin(2 * PI * 28f * i / sampleRate).toFloat() * 45f else 0f
                    val f = 680f + 420f * sin(PI * t.pow(0.75f)).toFloat() - 180f * t + trill
                    ph += 2 * PI * f / sampleRate
                    out[i] = ((sin(ph) + 0.35 * sin(2 * ph) + 0.14 * sin(3 * ph)) * arch.pow(0.65f) * 0.46f).toFloat()
                }
                val pcm = ShortArray(out.size)
                for (i in out.indices) {
                    pcm[i] = (out[i].coerceIn(-1f, 1f) * 30000f).toInt().toShort()
                }

                if (isDetachedOrDisposed) return@Thread

                val track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(pcm.size * 2)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()
                if (isDetachedOrDisposed) {
                    runCatching { track.release() }
                    return@Thread
                }

                track.write(pcm, 0, pcm.size)
                track.setVolume(0.75f)

                synchronized(meowLock) {
                    if (isDetachedOrDisposed || track.state != AudioTrack.STATE_INITIALIZED) {
                        runCatching { track.release() }
                    } else {
                        meowTrack?.let { old ->
                            runCatching {
                                if (old.state == AudioTrack.STATE_INITIALIZED && old.playState == AudioTrack.PLAYSTATE_PLAYING) {
                                    old.stop()
                                }
                            }
                            runCatching { old.release() }
                        }
                        meowTrack = track
                    }
                }
            } catch (_: Throwable) {
                // Gracefully skip audio on devices without audio output
            }
        }, "shizuku-meow-synth").start()
    }

    private fun playMeowSoundIfReady() {
        synchronized(meowLock) {
            if (isDetachedOrDisposed) return
            val track = meowTrack ?: return
            runCatching {
                if (track.state == AudioTrack.STATE_INITIALIZED) {
                    track.play()
                }
            }
        }
    }

    private fun releaseMeowTrack() {
        val track = synchronized(meowLock) {
            meowTrack.also { meowTrack = null }
        }
        if (track != null) {
            runCatching {
                if (track.state == AudioTrack.STATE_INITIALIZED && track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.stop()
                }
            }
            runCatching { track.release() }
        }
    }

    private fun dismissQuickly() {
        if (isDismissing) return
        isDismissing = true
        isDetachedOrDisposed = true
        timelineAnimator?.cancel()
        dismissAnimator?.cancel()
        releaseMeowTrack()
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

    private fun bounceOut(t: Float): Float {
        return when {
            t < 1f / 2.75f -> 7.5625f * t * t
            t < 2f / 2.75f -> {
                val u = t - 1.5f / 2.75f
                7.5625f * u * u + 0.75f
            }
            t < 2.5f / 2.75f -> {
                val u = t - 2.25f / 2.75f
                7.5625f * u * u + 0.9375f
            }
            else -> {
                val u = t - 2.625f / 2.75f
                7.5625f * u * u + 0.984375f
            }
        }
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

        // 1. Large theme circle pops up first from the bottom-left corner (0, h)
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

        // Subtle rightward eye tracking while "a" bounces to the right screen edge and returns
        val aOutP = progress(A_LAUNCH_START, A_WALL_HIT)
        val aBackP = progress(A_WALL_HIT, A_SETTLE_END)
        val aEdgeGlance = when {
            aOutP > 0f && aOutP < 1f -> sin(aOutP * (Math.PI * 0.5)).toFloat()
            aBackP > 0f && aBackP < 1f -> (1f - decelerate.getInterpolation(aBackP))
            else -> 0f
        }

        // 3. 3/4 second (750ms) later, the pure-white Shizuku cat emerges from the bottom-left corner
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
            val lookToWord = decelerate.getInterpolation(progress(LOOK_START, LOOK_END))
            val lookBack = decelerate.getInterpolation(progress(LOOK_BACK_START, LOOK_BACK_END))
            val lookEase = (lookToWord - lookBack).coerceIn(0f, 1f)

            val headBobY = -1.5f * meowWave
            val headTilt = -1.6f * meowWave + (1.8f + 0.8f * aEdgeGlance) * lookEase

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

                // Subtle edge shadow for clean depth against the circle & hexagon
                catShadowPaint.alpha = (38f * catAlpha).toInt()
                canvas.withSave {
                    canvas.translate(0.9f, 0.7f)
                    canvas.drawPath(catPath, catShadowPaint)
                }

                // Pure white cat body anchored seamlessly into bottom-left corner
                catPaint.alpha = (255f * catAlpha).toInt()
                canvas.drawPath(catPath, catPaint)

                // Blink scale across blinks 1, 2, post-Xtra blink 3, and forward blinks 4 & 5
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

                // Cat looks up-right toward "Xtra" and tracks "a" bouncing off the right edge
                val eyeLookDx = (1.65f + 0.95f * aEdgeGlance) * lookEase
                val eyeLookDy = (-1.85f - 0.15f * aEdgeGlance) * lookEase

                faceDetailPaint.alpha = (255f * catAlpha).toInt()
                drawCatEye(canvas, LEFT_EYE_X + eyeLookDx, LEFT_EYE_Y + eyeLookDy, eyeScaleY)
                drawCatEye(canvas, RIGHT_EYE_X + eyeLookDx, RIGHT_EYE_Y + eyeLookDy, eyeScaleY)

                // Simple open mouth hole matching the eye color (disappears cleanly after meow)
                if (meowWave > 0.02f) {
                    drawMeowMouthHole(canvas, meowWave, catAlpha)
                }
            }
        }

        // 4. Full-size ultra-chunky "Xtra" wordmark preserving the EXACT original "+" size & thickness
        //    (armHalfBase = 25dp, strokeBase = 26dp) with matching ultra-chunky t, r, a positioned
        //    cleanly just above the blue circle so all 4 full-size letters + right-edge bounce runway fit!
        val armHalfBase = dp(25f)
        val strokeBase = dp(26f)

        val wordY = (finalCircleCy - finalCircleR - dp(46f))
            .coerceAtLeast(insetTop + dp(48f))
        // Reserve ~56dp right-edge bounce runway past "a" so "a" visibly flies to the right bezel and rebounds
        val maxXCenter = w - insetRight - dp(238f)
        val xCenterX = maxXCenter.coerceIn(dp(44f), (finalCircleCx + finalCircleR * 0.42f).coerceAtLeast(dp(44f)))
        val tCenterX = xCenterX + dp(60f)
        val rCenterX = xCenterX + dp(111f)
        val aCenterX = xCenterX + dp(164f)

        val mouthScreenX = toScreenX(MOUTH_U)
        val mouthScreenY = toScreenY(MOUTH_V)

        // 4a. Original ultra-chunky white "+" launches from the cat and spins into an "X" (0 -> 360 -> 405 deg)
        val xRaw = progress(X_START, X_END)
        if (xRaw > 0f) {
            val moveT = decelerate.getInterpolation(xRaw)
            val scaleT = overshootLetter.getInterpolation(xRaw)
            val xAlpha = (xRaw * 3.0f).coerceIn(0f, 1f) * overallAlpha

            val arcLift = -dp(34f) * sin(moveT * Math.PI).toFloat()
            val curX = mouthScreenX + (xCenterX - mouthScreenX) * moveT
            val curY = mouthScreenY + (wordY - mouthScreenY) * moveT + arcLift
            val curScale = (0.14f + 0.86f * scaleT).coerceAtLeast(0.05f)

            // Phase 1 (0..0.68): full 360° spin as "+"; Phase 2 (0.68..1.0): crisp +45° twist into "X"
            val spinAngle = if (xRaw < 0.68f) {
                val p1 = xRaw / 0.68f
                360f * decelerate.getInterpolation(p1)
            } else {
                val p2 = ((xRaw - 0.68f) / 0.32f).coerceIn(0f, 1f)
                360f + 45f * overshootLetter.getInterpolation(p2)
            }

            drawXGlyph(canvas, curX, curY, armHalfBase * curScale, strokeBase * curScale, spinAngle, xAlpha)
        }

        // 4b. Matching ultra-chunky "t" drops out of the "X" and bounces into place beside it
        val tRaw = progress(T_START, T_END)
        if (tRaw > 0f) {
            val tAlpha = (tRaw * 3.4f).coerceIn(0f, 1f) * overallAlpha
            val slideX = decelerate.getInterpolation(tRaw)
            val dropBounce = bounceOut(tRaw)

            val curX = xCenterX + (tCenterX - xCenterX) * slideX
            val startY = wordY - dp(42f)
            val curY = startY + (wordY - startY) * dropBounce

            val impactWave = if (tRaw in 0.32f..0.52f) sin(((tRaw - 0.32f) / 0.20f) * Math.PI).toFloat() else 0f
            val sx = (0.45f + 0.55f * slideX) * (1f + 0.14f * impactWave)
            val sy = (0.45f + 0.55f * slideX) * (1f - 0.14f * impactWave)

            drawTGlyph(canvas, curX, curY, sx, sy, tAlpha)
        }

        // 4c. Matching ultra-chunky "r" cascades smoothly right out beside "t"
        val rRaw = progress(R_START, R_END)
        if (rRaw > 0f) {
            val rAlpha = (rRaw * 3.4f).coerceIn(0f, 1f) * overallAlpha
            val slideX = decelerate.getInterpolation(rRaw)
            val dropBounce = bounceOut(rRaw)

            val curX = tCenterX + (rCenterX - tCenterX) * slideX
            val startY = wordY - dp(36f)
            val curY = startY + (wordY - startY) * dropBounce

            val scalePop = (0.50f + 0.50f * slideX)
            drawRGlyph(canvas, curX, curY, scalePop, scalePop, rAlpha)
        }

        // 4d. Matching ultra-chunky "a" zips to the right edge of the screen, smacks & rebounds,
        //     and bounces cleanly back into place beside "tr"
        if (elapsedMs > A_LAUNCH_START) {
            val aAlpha = progress(A_LAUNCH_START, A_LAUNCH_START + 130f).coerceIn(0f, 1f) * overallAlpha
            val wallHitX = (w - insetRight - dp(26f)).coerceAtLeast(aCenterX + dp(28f))

            val curX: Float
            val curY: Float
            val scaleX: Float
            val scaleY: Float
            val rotDeg: Float

            if (elapsedMs <= A_WALL_HIT) {
                val p = progress(A_LAUNCH_START, A_WALL_HIT)
                val easedX = p * (2f - p)
                curX = tCenterX + (wallHitX - tCenterX) * easedX
                val hopY = -dp(40f) * sin(p * Math.PI).toFloat()
                curY = wordY + hopY
                rotDeg = 18f * sin(p * Math.PI).toFloat()

                val nearWall = ((p - 0.84f) / 0.16f).coerceIn(0f, 1f)
                scaleX = (0.55f + 0.45f * (p * 2.5f).coerceAtMost(1f)) * (1f - 0.26f * nearWall)
                scaleY = (0.55f + 0.45f * (p * 2.5f).coerceAtMost(1f)) * (1f + 0.24f * nearWall)
            } else {
                val p = progress(A_WALL_HIT, A_SETTLE_END)
                val reboundX = decelerate.getInterpolation(p)
                curX = wallHitX + (aCenterX - wallHitX) * reboundX

                val bounceArc = if (p < 0.72f) {
                    val b1 = p / 0.72f
                    -dp(44f) * sin(b1 * Math.PI).toFloat()
                } else {
                    val b2 = (p - 0.72f) / 0.28f
                    -dp(14f) * sin(b2 * Math.PI).toFloat()
                }
                curY = wordY + bounceArc

                val wallRelease = (1f - (p / 0.22f).coerceIn(0f, 1f))
                val landSquash = if (p in 0.68f..0.82f) {
                    sin(((p - 0.68f) / 0.14f) * Math.PI).toFloat()
                } else {
                    0f
                }
                scaleX = 1f - 0.24f * wallRelease + 0.14f * landSquash
                scaleY = 1f + 0.22f * wallRelease - 0.14f * landSquash
                rotDeg = -14f * sin(p * Math.PI).toFloat() * (1f - p)
            }

            drawAGlyph(canvas, curX, curY, scaleX, scaleY, rotDeg, aAlpha)
        }
    }

    private fun drawStrokedGlyph(
        strokeWidth: Float,
        alphaFactor: Float,
        drawBlock: (Paint) -> Unit
    ) {
        letterOutlinePaint.strokeWidth = strokeWidth + dp(4f)
        letterOutlinePaint.alpha = (235f * alphaFactor).toInt().coerceIn(0, 255)
        drawBlock(letterOutlinePaint)
        letterPaint.strokeWidth = strokeWidth
        letterPaint.alpha = (255f * alphaFactor).toInt().coerceIn(0, 255)
        drawBlock(letterPaint)
    }

    private fun drawXGlyph(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        armHalf: Float,
        strokeWidth: Float,
        rotationDeg: Float,
        alphaFactor: Float
    ) {
        canvas.withSave {
            canvas.translate(cx, cy)
            canvas.rotate(rotationDeg)
            drawStrokedGlyph(strokeWidth, alphaFactor) { paint ->
                canvas.drawLine(-armHalf, 0f, armHalf, 0f, paint)
                canvas.drawLine(0f, -armHalf, 0f, armHalf, paint)
            }
        }
    }

    private fun drawTGlyph(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        scaleX: Float,
        scaleY: Float,
        alphaFactor: Float
    ) {
        val stemStroke = dp(22f)
        val barStroke = dp(18f)
        canvas.withSave {
            canvas.translate(cx, cy)
            canvas.scale(scaleX, scaleY)

            glyphPath.reset()
            // Full 61dp outer height (-30.5dp..+30.5dp) matching X's exact height & ultra-chunky weight
            glyphPath.moveTo(-dp(2f), -dp(19.5f))
            glyphPath.lineTo(-dp(2f), dp(11.5f))
            glyphPath.quadTo(-dp(2f), dp(19.5f), dp(9.5f), dp(19.5f))

            // Pass 1: Draw ALL black outlines first so the crossbar outline never cuts into the white stem
            letterOutlinePaint.alpha = (235f * alphaFactor).toInt().coerceIn(0, 255)
            letterOutlinePaint.strokeWidth = stemStroke + dp(4f)
            canvas.drawPath(glyphPath, letterOutlinePaint)
            letterOutlinePaint.strokeWidth = barStroke + dp(4f)
            canvas.drawLine(-dp(13.5f), -dp(8.5f), dp(12.5f), -dp(8.5f), letterOutlinePaint)

            // Pass 2: Draw unified pure-white stem + crossbar on top
            letterPaint.alpha = (255f * alphaFactor).toInt().coerceIn(0, 255)
            letterPaint.strokeWidth = stemStroke
            canvas.drawPath(glyphPath, letterPaint)
            letterPaint.strokeWidth = barStroke
            canvas.drawLine(-dp(13.5f), -dp(8.5f), dp(12.5f), -dp(8.5f), letterPaint)
        }
    }

    private fun drawRGlyph(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        scaleX: Float,
        scaleY: Float,
        alphaFactor: Float
    ) {
        val stemStroke = dp(22f)
        val archStroke = dp(19f)
        canvas.withSave {
            canvas.translate(cx, cy)
            canvas.scale(scaleX, scaleY)

            glyphPath.reset()
            glyphPath.moveTo(-dp(8.5f), dp(2f))
            glyphPath.cubicTo(-dp(8.5f), -dp(10.5f), dp(3f), -dp(12.5f), dp(12f), -dp(9f))

            // Pass 1: Draw ALL black outlines first so the arch outline never cuts into the white stem
            letterOutlinePaint.alpha = (235f * alphaFactor).toInt().coerceIn(0, 255)
            letterOutlinePaint.strokeWidth = stemStroke + dp(4f)
            canvas.drawLine(-dp(8.5f), -dp(8.5f), -dp(8.5f), dp(19.5f), letterOutlinePaint)
            letterOutlinePaint.strokeWidth = archStroke + dp(4f)
            canvas.drawPath(glyphPath, letterOutlinePaint)

            // Pass 2: Draw unified pure-white stem + arch on top
            letterPaint.alpha = (255f * alphaFactor).toInt().coerceIn(0, 255)
            letterPaint.strokeWidth = stemStroke
            canvas.drawLine(-dp(8.5f), -dp(8.5f), -dp(8.5f), dp(19.5f), letterPaint)
            letterPaint.strokeWidth = archStroke
            canvas.drawPath(glyphPath, letterPaint)
        }
    }

    private fun drawAGlyph(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        scaleX: Float,
        scaleY: Float,
        rotationDeg: Float,
        alphaFactor: Float
    ) {
        canvas.withSave {
            canvas.translate(cx, cy)
            canvas.rotate(rotationDeg)
            canvas.scale(scaleX, scaleY)

            letterOutlinePaint.strokeWidth = dp(4f)
            letterOutlinePaint.alpha = (235f * alphaFactor).toInt().coerceIn(0, 255)
            canvas.drawPath(aOuterPath, letterOutlinePaint)
            letterFillPaint.alpha = (255f * alphaFactor).toInt().coerceIn(0, 255)
            canvas.drawPath(aOuterPath, letterFillPaint)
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
