package com.play.tube.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SmoothPositionTest {

    @Test fun advancesBetweenCoarseReportsWhilePlaying() {
        val s = SmoothPosition()
        assertEquals(5_000L, s.next(5_000L, 100L, true, 1f, 60_000L))
        // Player still reports 5000, 16 ms and 48 ms later: we keep moving.
        assertEquals(5_016L, s.next(5_000L, 116L, true, 1f, 60_000L))
        assertEquals(5_048L, s.next(5_000L, 148L, true, 1f, 60_000L))
    }

    @Test fun respectsPlaybackSpeed() {
        val s = SmoothPosition()
        s.next(1_000L, 0L, true, 2f, 60_000L)
        assertEquals(1_200L, s.next(1_000L, 100L, true, 2f, 60_000L))
    }

    @Test fun pausedShowsExactReportedPosition() {
        val s = SmoothPosition()
        s.next(3_000L, 0L, true, 1f, 60_000L)
        assertEquals(3_000L, s.next(3_000L, 500L, false, 1f, 60_000L))
    }

    @Test fun neverRunsMoreThanOneSecondAheadOfAStalledReport() {
        val s = SmoothPosition()
        s.next(2_000L, 0L, true, 1f, 60_000L)
        assertEquals(3_000L, s.next(2_000L, 10_000L, true, 1f, 60_000L))
    }

    @Test fun neverPassesTheDuration() {
        val s = SmoothPosition()
        s.next(9_900L, 0L, true, 1f, 10_000L)
        assertEquals(10_000L, s.next(9_900L, 500L, true, 1f, 10_000L))
    }

    @Test fun smallBackwardJitterIsHeldButRealSeeksGoThrough() {
        val s = SmoothPosition()
        s.next(5_000L, 0L, true, 1f, 60_000L)
        val ahead = s.next(5_000L, 200L, true, 1f, 60_000L) // 5200
        // A report lands 100 ms behind our estimate: hold, no hop backwards.
        assertEquals(ahead, s.next(5_100L, 201L, true, 1f, 60_000L))
        // Seeking back 20 s is real.
        assertEquals(30_000L, s.next(30_000L, 300L, true, 1f, 60_000L))
        assertTrue(s.next(30_000L, 301L, true, 1f, 60_000L) in 30_000L..30_010L)
    }

    @Test fun resetDropsTheMonotonicHold() {
        val s = SmoothPosition()
        s.next(5_000L, 0L, true, 1f, 60_000L)
        s.next(5_000L, 200L, true, 1f, 60_000L)
        s.reset()
        assertEquals(4_900L, s.next(4_900L, 201L, true, 1f, 60_000L))
    }
}
