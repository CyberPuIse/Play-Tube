package com.play.tube.playback

/**
 * Turns the player's coarse position reports into a position that advances
 * a little on every screen frame, so a seek bar glides instead of hopping.
 *
 * ExoPlayer's position (and Media3's control view) only change every few
 * hundred milliseconds. Between two reports this class keeps the position
 * moving at the playback speed from the clock the caller passes in, then
 * re-anchors on the next real report. It never moves backwards by a small
 * amount (report jitter); a real backward seek still goes through.
 *
 * Pure logic with no Android types, so it is unit-tested on the JVM.
 */
class SmoothPosition {

    private var anchorPos = -1L
    private var anchorAt = 0L
    private var shown = -1L

    /** Forget the last value, e.g. after the user seeks or the item changes. */
    fun reset() {
        anchorPos = -1L
        shown = -1L
    }

    /**
     * @param reportedMs the player's own position
     * @param nowMs a monotonic clock in milliseconds (SystemClock.uptimeMillis)
     * @param playing whether the player is actually playing right now
     * @param speed playback speed (1.0 = normal)
     * @param durationMs total duration, or 0 when unknown
     */
    fun next(
        reportedMs: Long,
        nowMs: Long,
        playing: Boolean,
        speed: Float,
        durationMs: Long
    ): Long {
        val reported = reportedMs.coerceAtLeast(0L)
        if (!playing) {
            // Paused / buffering: show the exact reported position.
            anchorPos = reported
            anchorAt = nowMs
            shown = reported
            return reported
        }
        if (reported != anchorPos) {
            anchorPos = reported
            anchorAt = nowMs
        }
        val safeSpeed = if (speed > 0f) speed else 1f
        val ahead = ((nowMs - anchorAt).coerceAtLeast(0L) * safeSpeed).toLong()
            .coerceAtMost(MAX_AHEAD_MS)
        var est = anchorPos + ahead
        if (durationMs > 0L) est = est.coerceAtMost(durationMs)
        // Small backwards wobble (a report landing just behind our estimate): hold.
        if (shown >= 0L && est < shown && shown - est < BACK_TOLERANCE_MS) est = shown
        shown = est
        return est
    }

    companion object {
        /** Never run further ahead of the last real report than this (stalls, hiccups). */
        const val MAX_AHEAD_MS = 1000L

        /** Backward moves smaller than this are jitter; larger ones are real seeks. */
        const val BACK_TOLERANCE_MS = 300L
    }
}
