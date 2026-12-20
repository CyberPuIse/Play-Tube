package com.play.tube.ui.common

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import androidx.core.graphics.ColorUtils
import com.play.tube.R
import com.play.tube.util.AppPrefs
import com.play.tube.util.Themes
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

/**
 * Header of the developer page: a glowing disc with the developer's initial,
 * soft rings that pulse outward like a heartbeat, and small hearts that drift
 * upward. Tapping anywhere releases a burst of hearts. Draws only simple
 * shapes, so it stays smooth on old phones; with animations turned off it
 * shows a single still frame.
 */
class DevHeroView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    private class Heart(
        var x: Float, var y: Float, val vx: Float, val vy: Float,
        val size: Float, val phase: Float, val color: Int, val life: Float
    ) { var age = 0f }

    private val d = resources.displayMetrics.density
    private val accent = Themes.accentColor(context)
    private val pink = 0xFFFF6B9A.toInt()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val hearts = ArrayList<Heart>()
    private val animate = AppPrefs.animations
    private val photo: android.graphics.Bitmap? =
        runCatching { android.graphics.BitmapFactory.decodeResource(resources, R.drawable.dev_photo) }.getOrNull()
    private val photoRect = android.graphics.RectF()
    private var bounceAt = -10f
    private val born = android.os.SystemClock.uptimeMillis()
    private var last = 0L
    private var time = 0f
    private var spawnTimer = 0f

    init {
        isClickable = true

    }

    private fun randomX() = width * (0.12f + 0.76f * Random.nextFloat())

    private fun spawn(x: Float, y: Float, burst: Boolean = false) {
        val colors = intArrayOf(accent, pink, 0xFFFFFFFF.toInt())
        hearts.add(
            Heart(
                x, y,
                vx = if (burst) (Random.nextFloat() - 0.5f) * 90 * d else 0f,
                vy = -(if (burst) 70f + Random.nextFloat() * 70f else 26f + Random.nextFloat() * 22f) * d,
                size = (4f + Random.nextFloat() * 5f) * d,
                phase = Random.nextFloat() * 6.28f,
                color = colors[Random.nextInt(colors.size)],
                life = if (burst) 1.8f else 4.5f + Random.nextFloat() * 2f
            )
        )
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            bounceAt = time
            repeat(12) { spawn(width / 2f, height * 0.5f, burst = true) }
            invalidate()
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        val now = android.os.SystemClock.uptimeMillis()
        val dt = if (last == 0L || !animate) 0f else ((now - last) / 1000f).coerceAtMost(0.05f)
        last = now
        time += dt

        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w / 2f
        val cy = h * 0.5f

        // Warm glow behind everything.
        paint.style = Paint.Style.FILL
        paint.shader = RadialGradient(
            cx, cy, w * 0.5f,
            intArrayOf(ColorUtils.setAlphaComponent(accent, 90), ColorUtils.setAlphaComponent(pink, 28), 0),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP
        )
        val gp = 1f + 0.08f * sin(time * 2f * PI.toFloat() / 3f)
        canvas.save(); canvas.scale(gp, gp, cx, cy)
        canvas.drawCircle(cx, cy, w * 0.5f, paint)
        canvas.restore()
        paint.shader = null

        // Two soft rings spreading out slowly behind the photo.
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2f * d
        for (i in 0 until 2) {
            val t = ((time / 3f) + i * 0.5f) % 1f
            paint.color = ColorUtils.setAlphaComponent(accent, ((1f - t) * 140).toInt())
            canvas.drawCircle(cx, cy, 88 * d * (0.95f + t * 0.5f), paint)
        }

        // The photo pops in (with a little overshoot), then floats up and down.
        val age = if (animate) (android.os.SystemClock.uptimeMillis() - born) / 1000f else 1f
        val popT = (age / 0.7f).coerceIn(0f, 1f)
        val back = popT - 1f
        val pop = if (popT >= 1f) 1f else (back * back * (3.2f * back + 2.2f) + 1f)
        val bob = if (animate) -8f * d * (0.5f - 0.5f * kotlin.math.cos(time * 2f * PI.toFloat() / 3.6f)) else 0f
        // Tap: quick jump with a squash on landing.
        val bt = (time - bounceAt) / 0.52f
        var jump = 0f; var sx = 1f; var sy = 1f
        if (bt in 0f..1f) {
            jump = -22f * d * sin(bt * PI.toFloat())
            sx = 1f + 0.05f * sin(bt * PI.toFloat() * 2f)
            sy = 1f - 0.05f * sin(bt * PI.toFloat() * 2f)
        }
        photo?.let { bmp ->
            val r = 88 * d * pop
            canvas.save()
            canvas.translate(0f, bob + jump)
            canvas.scale(sx, sy, cx, cy)
            photoRect.set(cx - r, cy - r, cx + r, cy + r)
            paint.style = Paint.Style.FILL
            paint.color = 0xFFFFFFFF.toInt()
            paint.isFilterBitmap = true
            if (r > 1f) canvas.drawBitmap(bmp, null, photoRect, paint)
            canvas.restore()
        }

        // Hearts: a trickle drifting up while the page is open.
        val it = hearts.iterator()
        while (it.hasNext()) {
            val ht = it.next()
            ht.age += dt
            ht.x += ht.vx * dt
            ht.y += ht.vy * dt
            val p = (ht.age / ht.life).coerceIn(0f, 1f)
            if (animate && (p >= 1f || ht.y < -10 * d)) { it.remove(); continue }
            val sway = sin(ht.phase + ht.age * 2.2f) * 10 * d
            val alpha = (if (p < 0.15f) p / 0.15f else 1f - (p - 0.15f) / 0.85f).coerceIn(0f, 1f)
            paint.color = ColorUtils.setAlphaComponent(ht.color, (alpha * 200).toInt())
            heart(ht.x + sway, ht.y, ht.size)
            canvas.drawPath(path, paint)
        }

        if (animate) postInvalidateOnAnimation()
    }

    override fun onDetachedFromWindow() {
        last = 0L
        super.onDetachedFromWindow()
    }

    private fun heart(cx: Float, cy: Float, s: Float) {
        path.reset()
        path.moveTo(cx, cy + s * 0.9f)
        path.cubicTo(cx - s * 1.9f, cy - s * 0.1f, cx - s * 0.9f, cy - s * 1.5f, cx, cy - s * 0.55f)
        path.cubicTo(cx + s * 0.9f, cy - s * 1.5f, cx + s * 1.9f, cy - s * 0.1f, cx, cy + s * 0.9f)
        path.close()
    }
}
