// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import com.hongguotv.core.SeekStoryboard
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23, 26, 29])
@LooperMode(LooperMode.Mode.PAUSED)
class SeekPreviewTest {
    private val moves = mutableListOf<Pair<Long, Boolean>>()
    private val commits = mutableListOf<Pair<Long?, Long>>()
    private val gesture = SeekGesture(Handler(Looper.getMainLooper()),
        { ms, held -> moves.add(ms to held) }, { ms, delay -> commits.add(ms to delay) })
    private fun key(time: Long, repeat: Int = 0, up: Boolean = false, code: Int = KeyEvent.KEYCODE_DPAD_RIGHT) =
        KeyEvent(0, time, if (up) KeyEvent.ACTION_UP else KeyEvent.ACTION_DOWN, code, repeat)

    @Test fun shortPressKeepsConfiguredStepAndOriginalDeadline() {
        if (Build.VERSION.SDK_INT < 29) assertFalse(SeekPreview.supported(RuntimeEnvironment.getApplication()))
        gesture.begin(key(0, code = KeyEvent.KEYCODE_DPAD_LEFT), 18000, 60000, 15)
        gesture.dispatch(key(60, up = true, code = KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals(listOf(3000L to false), moves)
        assertEquals(3000L to 190L, commits.single())
    }

    @Test fun holdLimitsRepeatsAndCommitsOnlyAtRelease() {
        gesture.begin(key(0), 5000, 22000, 10)
        gesture.dispatch(key(400, 1))
        gesture.dispatch(key(450, 2))
        gesture.dispatch(key(600, 3))
        gesture.dispatch(key(2100, 4))
        assertEquals(listOf(15000L to false, 15000L to true, 17000L to true, 21500L to true), moves)
        assertTrue(commits.isEmpty())
        gesture.dispatch(key(2190, up = true))
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
        assertEquals(21500L to 0L, commits.single())
        assertNull(gesture.target)
    }

    @Test fun interruptionDiscardsTargetAndMissingReleaseCannotLeaveStuckOverlay() {
        gesture.begin(key(0), 5000, 60000, 10)
        gesture.dispatch(key(420, 1))
        assertFalse(gesture.dispatch(key(520, code = KeyEvent.KEYCODE_BACK)))
        assertNull(commits.single().first)
        assertTrue(gesture.dispatch(key(550, 2)))
        assertTrue(gesture.dispatch(key(600, up = true)))
        assertFalse(gesture.dispatch(key(700)))
        gesture.begin(key(0), 0, 60000, 5)
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
        assertEquals(5000L to 0L, commits.last())
        assertNull(gesture.target)
    }

    @Test fun switchingEpisodeDiscardsHeldPositionEvenAfterTimeout() {
        gesture.begin(key(0), 0, 70000, 5)
        gesture.dispatch(key(500, 1))
        gesture.cancel()
        assertTrue(gesture.dispatch(key(750, 2)))
        ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS)
        assertNull(commits.single().first)
        assertFalse(gesture.held)
        assertFalse(gesture.dispatch(key(3000)))
    }

    @Test @Config(sdk = [29])
    fun sheetReuseAndCancellationDiscardStaleResults() {
        val root = FrameLayout(RuntimeEnvironment.getApplication())
        val tasks = mutableListOf<Runnable>()
        val board = requireNotNull(SeekStoryboard.parse(JSONObject("""{"big_thumbs":[{
            "img_x_size":136,"img_y_size":240,"img_x_len":10,"img_y_len":10,"interval":1,
            "img_num":145,"img_urls":["https://a.douyinpic.com/1","https://a.douyinpic.com/2"]}]}""")))
        val view = SeekPreview(root.context, { tasks.add(it) }) { _, _ ->
            Bitmap.createBitmap(680, 1200, Bitmap.Config.ARGB_8888)
        }
        fun show(ms: Long) = view.show(root, root, board, ms, 145000, "")
        show(0)
        show(25000)
        tasks.single().run()
        ShadowLooper.idleMainLooper()
        assertEquals(View.VISIBLE, view.visibility)
        view.hide()
        show(35000)
        assertEquals(1, tasks.size)
        assertEquals(View.VISIBLE, view.visibility)
        show(102000)
        assertEquals(View.GONE, view.visibility)
        tasks.last().run()
        view.release()
        ShadowLooper.idleMainLooper()
        assertNull(view.parent)
        assertEquals(View.GONE, view.visibility)
        assertEquals(2, tasks.size)
        val unavailable = SeekPreview(root.context, { it.run() }) { _, _ -> null }
        unavailable.show(root, root, board, 0, 145000, "")
        ShadowLooper.idleMainLooper()
        assertTrue(unavailable.failed)
        assertEquals(View.GONE, unavailable.visibility)
    }
}
