package com.play.tube.ui.common

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Path
import android.view.View
import android.view.ViewGroup
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import com.play.tube.R
import com.play.tube.util.AppPrefs
import com.play.tube.util.Haptics

/**
 * "Download started": a small badge flies from the middle of the screen to the Library
 * tab and the tab icon bounces. Does nothing on screens without the bottom bar.
 */
object FlyToLibrary {
    fun play(context: Context) {
        if (!AppPrefs.animations) return
        var c: Context? = context
        var activity: Activity? = null
        while (c is ContextWrapper) { if (c is Activity) { activity = c; break }; c = c.baseContext }
        val act = activity ?: return
        if (act.isFinishing || act.isDestroyed) return
        val target = act.findViewById<View>(R.id.navLibrary) ?: return
        val root = act.findViewById<ViewGroup>(android.R.id.content) ?: return
        val d = act.resources.displayMetrics.density
        val size = (46 * d).toInt()

        val dot = ImageView(act).apply {
            setBackgroundResource(R.drawable.bg_fly_dot)
            setImageResource(R.drawable.ic_download)
            setColorFilter(android.graphics.Color.WHITE)
            val p = (11 * d).toInt()
            setPadding(p, p, p, p)
            elevation = 24 * d
            alpha = 0f
        }
        root.addView(dot, FrameLayout.LayoutParams(size, size))

        val rl = IntArray(2); root.getLocationOnScreen(rl)
        val tl = IntArray(2); target.getLocationOnScreen(tl)
        val startX = root.width / 2f - size / 2f
        val startY = root.height * 0.6f
        val endX = tl[0] - rl[0] + target.width / 2f - size / 2f
        val endY = tl[1] - rl[1] + target.height / 2f - size / 2f
        dot.x = startX; dot.y = startY

        val path = Path().apply {
            moveTo(startX, startY)
            quadTo(startX, endY - 60 * d, endX, endY)
        }
        dot.animate().alpha(1f).setDuration(120).start()
        ObjectAnimator.ofFloat(dot, View.X, View.Y, path).apply {
            duration = 650
            interpolator = AccelerateDecelerateInterpolator()
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    root.removeView(dot)
                    Haptics.soft(target)
                    target.animate().scaleX(1.3f).scaleY(1.3f).setDuration(140).withEndAction {
                        target.animate().scaleX(1f).scaleY(1f).setDuration(260)
                            .setInterpolator(OvershootInterpolator(3f)).start()
                    }.start()
                }
            })
            start()
        }
        dot.animate().scaleX(0.55f).scaleY(0.55f).setStartDelay(250).setDuration(400).start()
    }
}
