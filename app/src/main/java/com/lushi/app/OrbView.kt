package com.lushi.app

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

class OrbView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    enum class OrbState { IDLE, CONNECTING, LISTENING, SPEAKING, ERROR }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val density = resources.displayMetrics.density
    private val color = IntArray(2) { paletteFor(OrbState.IDLE)[it] }

    private var phase = 0f
    private var amplitude = 0f
    private var state = OrbState.IDLE
    private var animator: ValueAnimator? = null

    @Volatile
    private var targetAmplitude = 0f

    init {
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1000
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                phase = (phase + 0.02f) % 1000f
                val goal = maxOf(targetAmplitude, baselineFor(state))
                amplitude += (goal - amplitude) * 0.14f
                if (targetAmplitude > 0f) targetAmplitude *= 0.93f
                val target = paletteFor(state)
                color[0] = lerpColor(color[0], target[0], 0.06f)
                color[1] = lerpColor(color[1], target[1], 0.06f)
                invalidate()
            }
            start()
        }
    }

    fun setAmplitude(value: Float) {
        targetAmplitude = value.coerceIn(0f, 1f)
    }

    fun setOrbState(newState: OrbState) {
        if (state == newState) return
        state = newState
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (animator?.isStarted != true) animator?.start()
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val cx = w / 2f
        val cy = h / 2f
        val base = min(w, h) * 0.245f
        val breath = 1f + 0.045f * sin(phase)
        val pulse = base * breath * (1f + 0.30f * amplitude)
        val pink = 0xFFFF79C8.toInt()
        val gold = 0xFFFFD27A.toInt()
        val dark = 0xFF090D1C.toInt()

        // Soft pink-violet outer aura.
        paint.style = Paint.Style.FILL
        paint.shader = RadialGradient(
            cx, cy, pulse * 2.25f,
            intArrayOf(
                withAlpha(pink, 0.34f + amplitude * 0.12f),
                withAlpha(0xFF9B72E8.toInt(), 0.16f),
                Color.TRANSPARENT
            ),
            floatArrayOf(0.42f, 0.72f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, pulse * 2.25f, paint)

        // Glowing outer ring.
        paint.shader = null
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 3.2f * density
        paint.color = withAlpha(pink, 0.58f + amplitude * 0.22f)
        canvas.drawCircle(cx, cy, pulse * 1.28f, paint)

        paint.strokeWidth = 1.2f * density
        paint.color = withAlpha(0xFFFFC4E8.toInt(), 0.55f)
        canvas.drawCircle(cx, cy, pulse * 1.38f, paint)

        // Dark central sphere with subtle state-tinted edge.
        paint.style = Paint.Style.FILL
        paint.shader = RadialGradient(
            cx - pulse * 0.28f, cy - pulse * 0.34f, pulse * 1.45f,
            intArrayOf(
                0xFF273047.toInt(),
                dark,
                0xFF02040B.toInt()
            ),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, pulse, paint)

        // Fine luminous rim.
        paint.shader = null
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.5f * density
        paint.color = withAlpha(color[0], 0.72f)
        canvas.drawCircle(cx, cy, pulse, paint)

        // Neural network nodes and connecting golden filaments.
        val nodes = 13
        val nodeAngles = FloatArray(nodes) { i ->
            (i.toFloat() / nodes) * (Math.PI.toFloat() * 2f) + phase * 0.13f
        }
        val nodeRadii = FloatArray(nodes) { i ->
            pulse * (0.30f + 0.43f * (0.5f + 0.5f * sin(i * 2.17f)))
        }

        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 0.8f * density
        for (i in 0 until nodes) {
            val next = (i + 1) % nodes
            val x1 = cx + cos(nodeAngles[i]) * nodeRadii[i]
            val y1 = cy + sin(nodeAngles[i]) * nodeRadii[i]
            val x2 = cx + cos(nodeAngles[next]) * nodeRadii[next]
            val y2 = cy + sin(nodeAngles[next]) * nodeRadii[next]
            paint.color = withAlpha(gold, 0.24f + amplitude * 0.20f)
            canvas.drawLine(x1, y1, x2, y2, paint)

            if (i % 3 == 0) {
                paint.color = withAlpha(color[0], 0.20f)
                canvas.drawLine(cx, cy, x1, y1, paint)
            }
        }

        paint.style = Paint.Style.FILL
        for (i in 0 until nodes) {
            val x = cx + cos(nodeAngles[i]) * nodeRadii[i]
            val y = cy + sin(nodeAngles[i]) * nodeRadii[i]
            val radius = (1.8f + (i % 3) * 0.65f) * density

            paint.color = withAlpha(gold, 0.22f)
            canvas.drawCircle(x, y, radius * 2.8f, paint)
            paint.color = withAlpha(gold, 0.72f + amplitude * 0.20f)
            canvas.drawCircle(x, y, radius, paint)
        }

        // A few orbiting sparks around the sphere.
        val sparkAngle = phase * 0.75f
        val sparkRadius = pulse * 1.48f
        val sx = cx + cos(sparkAngle) * sparkRadius
        val sy = cy + sin(sparkAngle) * sparkRadius * 0.72f
        paint.color = withAlpha(pink, 0.35f)
        canvas.drawCircle(sx, sy, 5f * density, paint)
        paint.color = Color.WHITE
        canvas.drawCircle(sx, sy, 1.8f * density, paint)

        paint.shader = null
        paint.style = Paint.Style.FILL
    }

    private fun baselineFor(s: OrbState): Float = when (s) {
        OrbState.IDLE -> 0.03f
        OrbState.CONNECTING -> 0.08f
        OrbState.LISTENING -> 0.10f
        OrbState.SPEAKING -> 0.32f
        OrbState.ERROR -> 0.04f
    }

    private fun paletteFor(s: OrbState): IntArray = when (s) {
        OrbState.IDLE -> intArrayOf(0xFF75A9F5.toInt(), 0xFF3978C9.toInt())
        OrbState.CONNECTING -> intArrayOf(0xFFFFC66D.toInt(), 0xFFB87926.toInt())
        OrbState.LISTENING -> intArrayOf(0xFF63CFE0.toInt(), 0xFF287F9A.toInt())
        OrbState.SPEAKING -> intArrayOf(0xFFB69AF5.toInt(), 0xFF7954C7.toInt())
        OrbState.ERROR -> intArrayOf(0xFFFF858F.toInt(), 0xFFB84D61.toInt())
    }

    private fun withAlpha(color: Int, alpha: Float): Int {
        val a = (alpha.coerceIn(0f, 1f) * 255f).toInt()
        return (color and 0x00FFFFFF) or (a shl 24)
    }

    private fun lerpColor(from: Int, to: Int, t: Float): Int {
        val r = (Color.red(from) + (Color.red(to) - Color.red(from)) * t).toInt()
        val g = (Color.green(from) + (Color.green(to) - Color.green(from)) * t).toInt()
        val b = (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * t).toInt()
        return Color.argb(255, r, g, b)
    }
}
