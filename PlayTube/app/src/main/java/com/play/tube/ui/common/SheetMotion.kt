package com.play.tube.ui.common

import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import com.play.tube.util.AppPrefs

/** Rows of a bottom sheet glide up and fade in one after another (cheap alpha/translate only). */
object SheetMotion {
    fun cascade(root: ViewGroup) {
        if (!AppPrefs.animations) return
        val d = root.resources.displayMetrics.density
        val count = root.childCount.coerceAtMost(14)
        for (i in 0 until count) {
            val v = root.getChildAt(i)
            v.alpha = 0f
            v.translationY = 18f * d
            v.animate().alpha(1f).translationY(0f)
                .setStartDelay(60L + i * 35L).setDuration(260)
                .setInterpolator(DecelerateInterpolator(1.8f))
                .withLayer().start()
        }
    }

    /** Pops a small HUD into view and fades it back out. */
    fun popIn(v: View) {
        if (!AppPrefs.animations) { v.alpha = 1f; v.visibility = View.VISIBLE; return }
        val fresh = v.visibility != View.VISIBLE || v.alpha < 0.5f
        v.animate().cancel()
        v.visibility = View.VISIBLE
        if (fresh) { v.alpha = 0f; v.scaleX = 0.85f; v.scaleY = 0.85f }
        v.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(150).start()
    }

    fun fadeOut(v: View) {
        if (!AppPrefs.animations) { v.visibility = View.GONE; return }
        v.animate().cancel()
        v.animate().alpha(0f).scaleX(0.92f).scaleY(0.92f).setDuration(220)
            .withEndAction { v.visibility = View.GONE }.start()
    }
}
