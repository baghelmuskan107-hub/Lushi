package com.lushi.app

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import java.util.Random
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

class LiveBackgroundView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private class Star(
        var x: Float,
        var y: Float,
        var z: Float,
        val size: Float,
        val color: Int
    )

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val purple = Paint(Paint.ANTI_ALIAS_FLAG)
    private val teal = Paint(Paint.ANTI_ALIAS_FLAG)
    private val horizon = Paint(Paint.ANTI_ALIAS_FLAG)
    private val density = resources.displayMetrics.density
    private val random = Random(7)
    private val stars = ArrayList<Star>()
    private val palette = intArrayOf(
        0xFFCFA6FF.toInt(),
        0xFFB86BFF.toInt(),
        0xFFFFFFFF.toInt(),
        0xFFF0D7FF.toInt(),
        0xFFA66BFF.toInt()
    )

    private var backgroundShader: Shader? = null
    private var wallpaper: Bitmap? = null
    private var phase = 0f
    private var energy = 0f
    private var tiltX = 0f
    private var tiltY = 0f
    private var animator: ValueAnimator? = null
    private var sensorManager: SensorManager? = null
    private var sensorListener: SensorEventListener? = null

    @Volatile
    private var targetAmplitude = 0f

    @Volatile
    private var baseline = 0f

    init {
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1000
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                phase += 0.016f
                val target = maxOf(targetAmplitude, baseline)
                energy += (target - energy) * 0.08f
                if (targetAmplitude > 0f) targetAmplitude *= 0.94f
                val speed = 0.0035f + energy * 0.011f
                for (star in stars) {
                    star.z -= speed * (1.8f - star.z) * 0.6f
                    if (star.z < 0.25f) {
                        star.z = 1.6f
                        star.x = random.nextFloat() * 2.6f - 1.3f
                        star.y = random.nextFloat() * 2.6f - 1.3f
                    }
                }
                invalidate()
            }
            start()
        }
    }

    fun setAmplitude(value: Float) {
        targetAmplitude = value.coerceIn(0f, 1f)
    }

    fun setBaseline(value: Float) {
        baseline = value.coerceIn(0f, 1f)
    }

    fun setWallpaper(bitmap: Bitmap?) {
        wallpaper = bitmap
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        backgroundShader = LinearGradient(
            0f, 0f, 0f, h.toFloat(),
            intArrayOf(0xFF03010A.toInt(), 0xFF10051F.toInt(), 0xFF1A0828.toInt(), 0xFF260B38.toInt()),
            floatArrayOf(0f, 0.38f, 0.72f, 1f),
            Shader.TileMode.CLAMP
        )
        val maxRadius = maxOf(w, h).toFloat()
        purple.shader = RadialGradient(
            0f, 0f, maxRadius * 0.55f,
            intArrayOf(0x99D946FF.toInt(), 0x66A82CFF, 0x22C34BFF, 0x00000000),
            floatArrayOf(0f, 0.38f, 0.72f, 1f),
            Shader.TileMode.CLAMP
        )
        teal.shader = RadialGradient(
            0f, 0f, maxRadius * 0.45f,
            intArrayOf(0x77FF4FA3, 0x33D946FF, 0x00000000),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
        horizon.shader = RadialGradient(
            0f, 0f, maxRadius * 0.5f,
            intArrayOf(0x55D946FF, 0x22FF4FA3, 0x00000000),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
        if (stars.isEmpty()) {
            repeat(110) {
                stars.add(
                    Star(
                        random.nextFloat() * 2.6f - 1.3f,
                        random.nextFloat() * 2.6f - 1.3f,
                        0.25f + random.nextFloat() * 1.35f,
                        0.5f + random.nextFloat() * 1.3f,
                        palette[random.nextInt(palette.size)]
                    )
                )
            }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (animator?.isStarted != true) animator?.start()
        registerSensor()
    }

    override fun onDetachedFromWindow() {
        unregisterSensor()
        animator?.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val cx = w / 2f
        val cy = h / 2f
        val t = phase
        val bmp = wallpaper

        if (bmp != null) {
            drawWallpaper(canvas, bmp, w, h, t)
        } else {
            paint.shader = backgroundShader
            paint.alpha = 255
            canvas.drawRect(0f, 0f, w, h, paint)
            paint.shader = null

            canvas.save()
            canvas.translate(
                cx + cos(t * 0.31f) * w * 0.20f,
                h * 0.30f + sin(t * 0.23f) * h * 0.10f
            )
            purple.alpha = (150 + energy * 80f).toInt().coerceIn(0, 255)
            canvas.drawCircle(0f, 0f, maxOf(w, h) * 0.55f, purple)
            canvas.restore()

            canvas.save()
            canvas.translate(
                cx + cos(t * 0.24f + 2.1f) * w * 0.24f,
                h * 0.52f + sin(t * 0.30f + 1.3f) * h * 0.14f
            )
            teal.alpha = (130 + energy * 90f).toInt().coerceIn(0, 255)
            canvas.drawCircle(0f, 0f, maxOf(w, h) * 0.45f, teal)
            canvas.restore()

            canvas.save()
            canvas.translate(cx, h * 0.40f + sin(t * 0.2f) * h * 0.03f)
            horizon.alpha = (90 + energy * 100f).toInt().coerceIn(0, 255)
            canvas.drawCircle(0f, 0f, maxOf(w, h) * 0.5f, horizon)
            canvas.restore()
        }

        val starAlpha = if (bmp != null) 0.55f else 1f
        val scale = min(w, h) * 0.9f
        val shiftX = tiltX * 0.55f
        val shiftY = tiltY * 0.55f
        paint.style = Paint.Style.FILL
        paint.isFilterBitmap = true
        for (star in stars) {
            val persp = 1f / star.z
            val depthFactor = (1.8f - star.z)
            val px = cx + (star.x + shiftX * depthFactor) * scale * persp * 0.5f
            val py = cy + (star.y + shiftY * depthFactor) * scale * persp * 0.5f
            if (px < -60f || px > w + 60f || py < -60f || py > h + 60f) continue
            val depth = (depthFactor / 1.55f).coerceIn(0f, 1f)
            val radius = (0.5f + depth * 2.3f) * density * star.size
            val alpha = ((55f + depth * 185f) * starAlpha).toInt().coerceIn(0, 255)
            paint.color = withAlpha(star.color, alpha / 255f)
            canvas.drawCircle(px, py, radius, paint)
            if (radius > 2.2f * density) {
                paint.color = withAlpha(star.color, (alpha / 255f) * 0.20f)
                canvas.drawCircle(px, py, radius * 2.6f, paint)
            }
        }
    }

    private fun drawWallpaper(canvas: Canvas, bmp: Bitmap, w: Float, h: Float, t: Float) {
        val bw = bmp.width.toFloat()
        val bh = bmp.height.toFloat()
        if (bw <= 0f || bh <= 0f) return
        val cover = maxOf(w / bw, h / bh)
        val zoom = cover * (1.07f + energy * 0.06f + 0.02f * sin(t * 0.5f))
        val dw = bw * zoom
        val dh = bh * zoom
        val panX = tiltX * w * 0.035f + cos(t * 0.23f) * w * 0.008f
        val panY = tiltY * h * 0.035f + sin(t * 0.19f) * h * 0.008f
        val dst = RectF(
            (w - dw) / 2f + panX,
            (h - dh) / 2f + panY,
            (w + dw) / 2f + panX,
            (h + dh) / 2f + panY
        )
        paint.shader = null
        paint.alpha = 255
        paint.isFilterBitmap = true
        canvas.drawBitmap(bmp, null, dst, paint)

        paint.shader = LinearGradient(
            0f, 0f, 0f, h,
            intArrayOf(0x18FFFFFF, 0x10FFFFFF, 0x18EAF2FF.toInt()),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP
        )
        paint.alpha = 255
        canvas.drawRect(0f, 0f, w, h, paint)
        paint.shader = null
    }

    private fun registerSensor() {
        if (sensorListener != null) return
        try {
            val manager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return
            val sensor = manager.getDefaultSensor(Sensor.TYPE_GRAVITY)
                ?: manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
                ?: return
            sensorManager = manager
            sensorListener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    val ax = (event.values[0] / 9.81f).coerceIn(-1f, 1f)
                    val ay = (event.values[2] / 9.81f).coerceIn(-1f, 1f)
                    tiltX += (ax * 0.5f - tiltX) * 0.08f
                    tiltY += (ay * 0.5f - tiltY) * 0.08f
                }

                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
                }
            }
            manager.registerListener(sensorListener, sensor, SensorManager.SENSOR_DELAY_GAME)
        } catch (_: Throwable) {
        }
    }

    private fun unregisterSensor() {
        try {
            sensorManager?.unregisterListener(sensorListener)
        } catch (_: Throwable) {
        }
        sensorManager = null
        sensorListener = null
    }

    private fun withAlpha(color: Int, alpha: Float): Int {
        val a = (alpha.coerceIn(0f, 1f) * 255f).toInt()
        return (color and 0x00FFFFFF) or (a shl 24)
    }
}
