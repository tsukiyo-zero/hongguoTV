// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23, 26, 29])
@LooperMode(LooperMode.Mode.PAUSED)
class SeekGestureTest {
    @Test fun repeatedSeekRestoresIndicatorAtOriginalDeadline() {
        val events = mutableListOf<Boolean>()
        val indicator = SeekBufferIndicator(Handler(Looper.getMainLooper())) { events.add(it) }
        indicator.begin()
        ShadowLooper.idleMainLooper(200, TimeUnit.MILLISECONDS)
        indicator.begin()
        ShadowLooper.idleMainLooper(49, TimeUnit.MILLISECONDS)
        assertEquals(listOf(true), events)
        ShadowLooper.idleMainLooper(1, TimeUnit.MILLISECONDS)
        assertEquals(listOf(true, false), events)
    }

    @Test fun fastSeekOrEpisodeChangeCancelsOldDeadline() {
        val events = mutableListOf<Boolean>()
        val indicator = SeekBufferIndicator(Handler(Looper.getMainLooper())) { events.add(it) }
        indicator.begin()
        ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
        indicator.reset()
        indicator.begin()
        ShadowLooper.idleMainLooper(150, TimeUnit.MILLISECONDS)
        assertEquals(listOf(true, false, true), events)
        indicator.reset()
        ShadowLooper.idleMainLooper(300, TimeUnit.MILLISECONDS)
        assertEquals(listOf(true, false, true, false), events)
    }

    private val moves = mutableListOf<Pair<Long, Boolean>>()
    private val commits = mutableListOf<Long?>()
    private val gesture = SeekGesture(Handler(Looper.getMainLooper()),
        { ms, held -> moves.add(ms to held) }, { ms, _ -> commits.add(ms) })
    private fun key(time: Long, repeat: Int = 0, up: Boolean = false, code: Int = KeyEvent.KEYCODE_DPAD_RIGHT) =
        KeyEvent(0, time, if (up) KeyEvent.ACTION_UP else KeyEvent.ACTION_DOWN, code, repeat)

    private fun waitMs(ms: Long) = ShadowLooper.idleMainLooper(ms, TimeUnit.MILLISECONDS)

    @Test fun shortPressOnlyAppliesConfiguredStepAtRelease() {
        val left = KeyEvent.KEYCODE_DPAD_LEFT
        gesture.begin(key(0, code = left), 18000, 60000, 15)
        waitMs(399)
        assertTrue(moves.isEmpty())
        gesture.dispatch(key(399, up = true, code = left))
        assertEquals(listOf(3000L to false), moves)
        assertEquals(3000L, commits.single())
        waitMs(1500)
        assertEquals(1, commits.size)
    }

    @Test fun rapidIndependentTapsNeverStartDragging() {
        repeat(3) {
            val time = it * 60L
            gesture.begin(key(time), commits.lastOrNull() ?: 10000L, 90000, 10)
            gesture.dispatch(key(time, up = true))
        }
        assertEquals(listOf(20000L, 30000L, 40000L), commits)
        assertFalse(moves.any { it.second })
    }

    @Test fun previewUsesLivePositionAndReleaseWithoutMovementDoesNotRewind() {
        val live = SeekGesture(Handler(Looper.getMainLooper()),
            { ms, held -> moves.add(ms to held) }, { ms, _ -> commits.add(ms) }, { 30400L })
        live.begin(key(0), 30000, 60000, 15)
        waitMs(400)
        assertEquals(listOf(30400L to true), moves)
        live.dispatch(key(450, up = true))
        assertNull(commits.single())
    }

    @Test fun holdAcceleratesByPreviewTimeAndCommitsOnlyOnce() {
        gesture.begin(key(0), 5000, 60000, 15)
        waitMs(400)
        assertEquals(listOf(5000L to true), moves)
        repeat(10) {
            gesture.dispatch(key(400L + 300 * it, it + 1))
            waitMs(300)
        }
        assertEquals(listOf(5,6,7,8,9,11,13,15,17,19,23), moves.map { (it.first / 1000).toInt() })
        assertTrue(commits.isEmpty())
        gesture.dispatch(key(3401, up = true))
        waitMs(1500)
        assertEquals(23000L, commits.single())
    }

    @Test fun bothDirectionsStopAtBounds() {
        for (code in listOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT)) {
            gesture.begin(key(0, code = code), 800, 2000, 15)
            waitMs(1000)
            gesture.dispatch(key(1001, up = true, code = code))
        }
        assertEquals(listOf(0L, 1500L), commits)
    }

    @Test fun backAndEpisodeChangeDiscardPositionAndTailRepeats() {
        repeat(2) {
            gesture.begin(key(0), 5000, 60000, 10)
            waitMs(700)
            if (it == 0) assertFalse(gesture.dispatch(key(720, code = KeyEvent.KEYCODE_BACK)))
            else gesture.cancel()
            assertTrue(gesture.dispatch(key(750, 2)))
            assertTrue(gesture.dispatch(key(780, up = true)))
            assertFalse(gesture.dispatch(key(800)))
            assertNull(gesture.target)
        }
        assertEquals(listOf(null, null), commits)
    }

    @Test fun missingReleaseCancelsWithoutSeeking() {
        gesture.begin(key(0), 5000, 60000, 10)
        waitMs(1500)
        assertNull(commits.single())
        assertNull(gesture.target)
    }
}
