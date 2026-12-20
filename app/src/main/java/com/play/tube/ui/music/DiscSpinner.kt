package com.play.tube.ui.music

import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.min

/**
 * Gives the CD weight. It follows a finger turning it, keeps spinning when
 * let go and slows down like a heavy wheel; while playing it settles at a
 * slow idle speed. Hand-spins make freewheel clicks (see [SpinSound]).
 * A short tap (no turning) calls [onTap].
 */
class DiscSpinner(
    private val view: View,
    private val sound: () -> SpinSound?,
    private val soundEnabled: () -> Boolean,
    private val onTap: () -> Unit
) : View.OnTouchListener {

    private var angle = 0f
    private var omega = 0f              // degrees / second
    private var baseTarget = 0f
    private var dragging = false
    private var lastAngle = 0f
    private var lastTime = 0L
    private var smooth = 0f
    private var downX = 0f
    private var downY = 0f
    private var moved = false
    private var tickAcc = 0f
    private var running = false

    private var lastNanos = 0L
    private var smoothDt = 0.0167f

    private val frame = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            // Vsync-exact time keeps the motion even; a light average hides scheduler jitter.
            var raw = if (lastNanos == 0L) 0.0167f else (frameTimeNanos - lastNanos) / 1_000_000_000f
            lastNanos = frameTimeNanos
            raw = raw.coerceIn(0.001f, 0.1f)
            smoothDt += (raw - smoothDt) * 0.5f
            step(smoothDt)
            if (dragging || baseTarget != 0f || omega != 0f) Choreographer.getInstance().postFrameCallback(this)
            else { running = false; lastNanos = 0L }
        }
    }

    // Clicks are played from a helper thread so the sound engine can never stall a frame.
    private val clickThread = HandlerThread("disc-click").apply { start() }
    private val clickHandler = Handler(clickThread.looper)

    /** Idle speed while music plays (0 = rest). */
    fun setBaseSpeed(degPerSec: Float) {
        baseTarget = degPerSec
        ensureRunning()
    }

    fun stop() {
        Choreographer.getInstance().removeFrameCallback(frame)
        running = false
        lastNanos = 0L
    }

    fun resume() = ensureRunning()

    private fun ensureRunning() {
        if (running) return
        if (!dragging && baseTarget == 0f && omega == 0f) return
        running = true
        lastNanos = 0L
        Choreographer.getInstance().postFrameCallback(frame)
    }

    private fun step(dt: Float) {
        if (!dragging) {
            // Heavy wheel: smooth exponential pull toward the idle speed (or rest).
            omega += (baseTarget - omega) * (1f - exp(-WHEEL_PULL * dt))
            if (baseTarget == 0f && abs(omega) < 0.5f) omega = 0f
            val d = omega * dt
            angle += d
            tickAcc += d
            if (angle > 3600f || angle < -3600f) angle %= 360f
        }
        // Clicks fade out with the speed instead of cutting off at a threshold.
        val excess = if (dragging) abs(omega) else abs(omega - baseTarget)
        if (excess > CLICK_MIN_SPEED && soundEnabled()) {
            var c = 0
            while (abs(tickAcc) >= CLICK_STEP_DEG && c < 3) {
                val fwd = tickAcc > 0
                tickAcc -= if (fwd) CLICK_STEP_DEG else -CLICK_STEP_DEG
                c++
                val vol = (0.12f + excess / 1800f).coerceAtMost(0.5f) * 1.7f
                clickHandler.post { sound()?.click(vol, fwd) }
            }
            if (c == 3) tickAcc = 0f
        } else {
            // Keep the remainder small so the next spin starts cleanly.
            tickAcc %= CLICK_STEP_DEG
        }
        val r = angle % 360f
        view.rotation = if (r < 0f) r + 360f else r
    }

    // ----- touch -----

    private fun centerOnScreen(): FloatArray {
        // The disc rotates about its centre, so use the (unrotated) layout box.
        val parent = view.parent as? View
        val loc = IntArray(2)
        parent?.getLocationOnScreen(loc)
        return floatArrayOf(
            loc[0] + view.left + view.translationX + view.width / 2f,
            loc[1] + view.top + view.translationY + view.height / 2f
        )
    }

    private fun angleOf(e: MotionEvent): Float {
        val c = centerOnScreen()
        return Math.toDegrees(atan2((e.rawY - c[1]).toDouble(), (e.rawX - c[0]).toDouble())).toFloat()
    }

    /** True when a raw screen point is on the round disc (not just its square box). */
    fun contains(rawX: Float, rawY: Float): Boolean {
        val c = centerOnScreen()
        return hypot(rawX - c[0], rawY - c[1]) <= min(view.width, view.height) / 2f
    }

    override fun onTouch(v: View, e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!contains(e.rawX, e.rawY)) return false
                v.parent?.requestDisallowInterceptTouchEvent(true)
                dragging = true
                moved = false
                downX = e.rawX; downY = e.rawY
                lastAngle = angleOf(e)
                lastTime = SystemClock.uptimeMillis()
                smooth = 0f
                omega = 0f
                ensureRunning()
                return true
            }
            MotionEvent.ACTION_MOVE -> if (dragging) {
                val a = angleOf(e)
                var d = a - lastAngle
                if (d > 180f) d -= 360f
                if (d < -180f) d += 360f
                val now = SystemClock.uptimeMillis()
                val dt = ((now - lastTime) / 1000f).coerceAtLeast(0.004f)
                angle += d
                tickAcc += d
                smooth = smooth * 0.55f + (d / dt) * 0.45f
                omega = smooth
                lastAngle = a
                lastTime = now
                if (hypot(e.rawX - downX, e.rawY - downY) > TAP_SLOP_PX) moved = true
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (dragging) {
                dragging = false
                // Stopped before releasing: no fling.
                if (SystemClock.uptimeMillis() - lastTime > 90) smooth = 0f
                omega = smooth.coerceIn(-MAX_FLING, MAX_FLING)
                if (e.actionMasked == MotionEvent.ACTION_UP && !moved) onTap()
                ensureRunning()
                return true
            }
        }
        return false
    }

    private companion object {
        const val WHEEL_PULL = 0.5f          // 1/s: how slowly the wheel settles
        const val CLICK_MIN_SPEED = 40f
        const val CLICK_STEP_DEG = 13f
        const val MAX_FLING = 2600f
        const val TAP_SLOP_PX = 18f
    }
}
