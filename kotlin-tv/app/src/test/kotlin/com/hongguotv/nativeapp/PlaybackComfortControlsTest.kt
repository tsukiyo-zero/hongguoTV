// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.ViewConfiguration
import com.hongguotv.core.Series
import com.hongguotv.core.VideoFrameMode
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23, 26])
@LooperMode(LooperMode.Mode.PAUSED)
class PlaybackComfortControlsTest {
    @Test fun enterRepeatedClicksBecomeOneHold() {
        val actions = mutableListOf<String>()
        val loop = Looper.getMainLooper()
        val hold = HoldSpeed(Handler(loop), { actions.add("tap") }, { actions.add("boost") }, { actions.add("end") })
        fun send(action: Int) = hold.dispatch(KeyEvent(action, KeyEvent.KEYCODE_ENTER), true)
        fun advance(ms: Long) = shadowOf(loop).idleFor(ms, TimeUnit.MILLISECONDS)
        send(KeyEvent.ACTION_DOWN)
        advance(ViewConfiguration.getLongPressTimeout().toLong() - 30)
        send(KeyEvent.ACTION_UP)
        advance(45)
        assertTrue(actions.isEmpty())
        repeat(15) {
            send(KeyEvent.ACTION_DOWN)
            send(KeyEvent.ACTION_UP)
            advance(40)
        }
        assertEquals(listOf("boost"), actions)
        advance(120)
        assertEquals(listOf("boost", "end"), actions)
        send(KeyEvent.ACTION_DOWN)
        send(KeyEvent.ACTION_UP)
        advance(601)
        assertEquals("tap", actions.last())
        send(KeyEvent.ACTION_DOWN)
        send(KeyEvent.ACTION_UP)
        hold.cancel()
        advance(500)
        assertEquals(3, actions.size)
    }

    @Test fun syntheticFirstClickWaitsForDelayedRepeatAndReleaseIsQuick() {
        val actions = mutableListOf<String>()
        val loop = Looper.getMainLooper()
        val hold = HoldSpeed(Handler(loop), { actions.add("tap") }, { actions.add("boost") }, { actions.add("end") })
        fun advance(ms: Long) = shadowOf(loop).idleFor(ms, TimeUnit.MILLISECONDS)
        fun send(action: Int) = hold.dispatch(KeyEvent(action, KeyEvent.KEYCODE_ENTER), true)
        fun click() {
            send(KeyEvent.ACTION_DOWN)
            advance(5)
            send(KeyEvent.ACTION_UP)
        }
        click()
        advance(490)
        assertTrue(actions.isEmpty())
        repeat(20) {
            click()
            advance(35)
        }
        assertEquals(listOf("boost"), actions)
        advance(31)
        assertEquals(listOf("boost", "end"), actions)
        send(KeyEvent.ACTION_DOWN)
        advance(ViewConfiguration.getLongPressTimeout().toLong() + 10)
        send(KeyEvent.ACTION_UP)
        assertEquals(listOf("boost", "end", "boost", "end"), actions)
        send(KeyEvent.ACTION_DOWN)
        advance(80)
        send(KeyEvent.ACTION_UP)
        assertEquals("tap", actions.last())
    }

    @Test fun instantClicksLearnOnlyFromSustainedRepeats() {
        val actions = mutableListOf<String>()
        val loop = Looper.getMainLooper()
        val hold = HoldSpeed(Handler(loop), { actions.add("tap") }, { actions.add("boost") }, { actions.add("end") })
        fun advance(ms: Long) = shadowOf(loop).idleFor(ms, TimeUnit.MILLISECONDS)
        fun click() {
            hold.dispatch(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER), true)
            hold.dispatch(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER), true)
        }
        click()
        advance(250)
        repeat(20) { click(); advance(40) }
        advance(80)
        assertEquals(listOf("boost", "end"), actions)
        click()
        advance(329)
        assertEquals(2, actions.size)
        advance(1)
        assertEquals("tap", actions.last())
        click()
        advance(300)
        repeat(20) { click(); advance(40) }
        advance(80)
        assertEquals(listOf("boost", "end", "tap", "boost", "end"), actions)
    }

    @Test fun repeatedDownWithoutRepeatCountKeepsOriginalTimer() {
        val loop = Looper.getMainLooper()
        var boosts = 0
        val hold = HoldSpeed(Handler(loop), { fail() }, { boosts++; true }, {})
        val down = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)
        val timeout = ViewConfiguration.getLongPressTimeout().toLong()
        repeat(3) {
            hold.dispatch(down, true)
            shadowOf(loop).idleFor(timeout / 2 + 1, TimeUnit.MILLISECONDS)
        }
        assertEquals(1, boosts)
        hold.cancel()
    }

    @Test fun tapHoldAndInterrupt() {
        val actions = mutableListOf<String>()
        val loop = Looper.getMainLooper()
        val hold = HoldSpeed(Handler(loop), { actions.add("tap") }, { actions.add("boost") }, { actions.add("end") })
        val key = KeyEvent.KEYCODE_DPAD_CENTER
        val down = KeyEvent(KeyEvent.ACTION_DOWN, key)
        val up = KeyEvent(KeyEvent.ACTION_UP, key)
        fun waitForHold() = shadowOf(loop).idleFor(ViewConfiguration.getLongPressTimeout().toLong(), TimeUnit.MILLISECONDS)
        assertFalse(hold.dispatch(down, false))
        assertTrue(hold.dispatch(down, true))
        hold.dispatch(up, true)
        waitForHold()
        assertEquals(listOf("tap"), actions)
        hold.dispatch(down, true)
        waitForHold()
        hold.dispatch(KeyEvent(0, 0, KeyEvent.ACTION_DOWN, key, 2), true)
        hold.dispatch(up, false)
        assertEquals(listOf("tap", "boost", "end"), actions)
        hold.dispatch(down, true)
        hold.cancel()
        waitForHold()
        hold.dispatch(down, true)
        waitForHold()
        hold.cancel()
        hold.dispatch(up, true)
        assertEquals(listOf("tap", "boost", "end", "boost", "end"), actions)
    }

    @Test fun overridesAreIndependentAndCanFollowDefaultsAgain() {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("test-series", 0)
        val settings = SeriesPlaybackSettings(prefs)
        assertEquals(2f, settings.boost)
        settings.boost = 2.5f
        settings.setSpeed("a", 1.25f)
        settings.setFrame("a", VideoFrameMode.ZOOM)
        val restored = SeriesPlaybackSettings(prefs)
        assertEquals(1.25f, restored.speed("a"))
        assertEquals(2.5f, restored.boost)
        assertNull(restored.speed("b"))
        assertNull(restored.frame("b"))
        restored.setSpeed("a", null)
        assertNull(restored.speed("a"))
        assertEquals(VideoFrameMode.ZOOM, restored.frame("a"))
        restored.setFrame("a", null)
        assertNull(restored.frame("a"))
    }

    @Test fun protectBriefReplayButAllowCompletionAndNewEpisodes() {
        val old = WatchProgress(Series("a", "剧"), "3", 2, 40000, 60000, false, 0)
        val early = old.copy(episodeId = "1", episodeIndex = 0, position = 14999)
        assertTrue(keepResume(old, early))
        assertTrue(keepResume(old, old.copy(position = 0)))
        assertFalse(keepResume(old, early.copy(position = 15000)))
        assertFalse(keepResume(old, early.copy(completed = true)))
        assertFalse(keepResume(old, early.copy(episodeId = "4", episodeIndex = 3)))
        assertFalse(keepResume(null, early))
    }
}
