package com.play.tube.ui.common

import androidx.recyclerview.widget.DefaultItemAnimator
import androidx.recyclerview.widget.RecyclerView

/** Removed rows slide out to the right while fading, then the rest close the gap. */
class SlideItemAnimator : DefaultItemAnimator() {
    init {
        supportsChangeAnimations = false
        removeDuration = 260
    }

    override fun animateRemove(holder: RecyclerView.ViewHolder): Boolean {
        val v = holder.itemView
        dispatchRemoveStarting(holder)
        v.animate().translationX(v.width * 0.6f).alpha(0f).setDuration(removeDuration)
            .withEndAction {
                v.translationX = 0f
                v.alpha = 1f
                dispatchRemoveFinished(holder)
                dispatchFinishedWhenDone()
            }.start()
        return false
    }

    private fun dispatchFinishedWhenDone() {
        if (!isRunning) dispatchAnimationsFinished()
    }
}
