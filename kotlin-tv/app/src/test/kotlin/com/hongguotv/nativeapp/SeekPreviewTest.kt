// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.ComponentCallbacks2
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
    private fun previewBoard() = requireNotNull(SeekStoryboard.parse(JSONObject("""{"big_thumbs":[{
        "img_x_size":137,"img_y_size":241,"img_x_len":10,"img_y_len":10,"interval":1,
        "img_num":100,"img_urls":["https://a.douyinpic.com/1"]}]}""")))

    private fun previewCall() = okhttp3.OkHttpClient().newCall(
        okhttp3.Request.Builder().url("https://a.douyinpic.com/1").build()
    )

    @Test fun previewReservesMemoryForPlayback() {
        val mb = 1024L * 1024
        val board = previewBoard()
        assertTrue(SeekPreview.fitsPreviewBudget(board, 64 * mb, 20 * mb))
        assertFalse(SeekPreview.fitsPreviewBudget(board, 64 * mb, 40 * mb))
        assertFalse(SeekPreview.fitsPreviewBudget(board, 32 * mb, 0))
    }

    @Test fun canceledOrMismatchedSourceIsReleased() {
        val board = previewBoard()
        val small = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        assertNull(SeekPreview.shrinkPreview(small, board, previewCall()))
        assertTrue(small.isRecycled)
        val full = Bitmap.createBitmap(1370, 2410, Bitmap.Config.RGB_565)
        assertNull(SeekPreview.shrinkPreview(full, board, previewCall().apply { cancel() }))
        assertTrue(full.isRecycled)
    }

    @Test fun previewConvertsToArgbWithWholeCells() {
        val full = Bitmap.createBitmap(1370, 2410, Bitmap.Config.RGB_565)
        val result = requireNotNull(SeekPreview.shrinkPreview(full, previewBoard(), previewCall()))
        assertTrue(full.isRecycled)
        assertEquals(Bitmap.Config.ARGB_8888, result.config)
        assertEquals(680, result.width)
        assertEquals(1200, result.height)
        result.recycle()
    }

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
        if (Build.VERSION.SDK_INT < 29) assertFalse(SeekPreview.supported(RuntimeEnvironment.getApplication()))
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

    @Test fun warmupGivesVideoAndNextEpisodePriority() {
        fun allowed(stable: Long = 4000, left: Long = 80000, buffer: Long = 20000, speed: Float = 1f,
                    loading: Boolean = false, busy: Boolean = false, needsNext: Boolean = true, metered: Boolean = false) =
            PreviewWarmup.allowed(stable, left, buffer, speed, loading, busy, needsNext) { !metered }
        assertTrue(allowed())
        assertFalse(allowed(stable = 2000))
        assertFalse(allowed(left = 63000))
        assertFalse(allowed(speed = 2f, buffer = 28000))
        assertTrue(allowed(left = 30000, needsNext = false))
        assertFalse(allowed(left = 8000, needsNext = false))
        assertFalse(allowed(buffer = 10000))
        assertFalse(allowed(loading = true))
        assertFalse(allowed(busy = true))
        assertFalse(allowed(metered = true))
    }

    @Test fun ongoingLoadingAllowsImagesOnlyWithEnoughPlaybackTime() {
        fun allowed(buffer: Long, busy: Boolean = false, needsNext: Boolean = false) =
            PreviewWarmup.allowed(4000, 100000, buffer, 2f, true, busy, needsNext) { true }
        assertFalse(allowed(59999))
        assertTrue(allowed(60000))
        assertFalse(allowed(60000, busy = true))
        assertFalse(allowed(60000, needsNext = true))
    }

    @Test fun busyPlayerSkipsSystemQueries() {
        fun allowed(stable: Long = 4000, loading: Boolean = false, busy: Boolean = false) =
            PreviewWarmup.allowed(stable, 90000, 18000, 1f, loading, busy, true) {
                error("首播、缓冲或预加载期间不应查询系统能力和网络")
            }
        assertFalse(allowed(stable = 3400))
        assertFalse(allowed(loading = true))
        assertFalse(allowed(busy = true))
    }

    @Test fun manualDownloadYieldsToPlaybackAndPrefetch() {
        assertTrue(PreviewWarmup.canDownload(12000, 1f, false, false))
        assertFalse(PreviewWarmup.canDownload(11999, 1f, false, false))
        assertFalse(PreviewWarmup.canDownload(23000, 2f, false, false))
        assertFalse(PreviewWarmup.canDownload(29999, 1f, true, false))
        assertTrue(PreviewWarmup.canDownload(30000, 1f, true, false))
        assertFalse(PreviewWarmup.canDownload(30000, 1f, false, true))
    }

    @Test fun memoryLimitsSurviveRetriesAndResetOnEpisodeChange() {
        val memory = PreviewMemory()
        memory.select("a")
        memory.trim(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        assertTrue(memory.allowWarmup)
        memory.trim(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
        memory.select("a")
        assertFalse(memory.allowWarmup)
        assertTrue(memory.allowImages)
        memory.trim(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
        memory.trim(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
        memory.select("a")
        assertFalse(memory.allowImages)
        assertFalse(memory.allowWarmup)
        memory.select("b")
        assertTrue(memory.allowWarmup)
        assertTrue(memory.allowImages)
    }

    @Test @Config(sdk = [29])
    fun interruptedWarmupRecoversForTapWithoutLongPress() {
        val root = FrameLayout(RuntimeEnvironment.getApplication())
        val tasks = mutableListOf<Runnable>()
        val board = requireNotNull(SeekStoryboard.parse(JSONObject("""{"big_thumbs":[{
            "img_x_size":136,"img_y_size":240,"img_x_len":10,"img_y_len":10,"interval":1,
            "img_num":100,"img_url":"https://a.douyinpic.com/1"}]}""")))
        var decoded = 0
        val view = SeekPreview(root.context, { tasks.add(it) }) { _, _ ->
            decoded++
            Bitmap.createBitmap(680, 1200, Bitmap.Config.ARGB_8888)
        }
        view.warm(board, 0)
        view.cancelDownload()
        assertTrue(view.canWarm(board, 0))
        view.warm(board, 0)
        view.warm(board, 0)
        assertEquals(2, tasks.size)
        tasks.forEach { it.run() }
        ShadowLooper.idleMainLooper()
        view.show(root, root, board, 12000, 100000, "", false, tap = true)
        assertEquals(View.VISIBLE, view.visibility)
        assertEquals(1, decoded)
        assertFalse(view.canWarm(board, 0))
        view.release()
    }

    @Test @Config(sdk = [29])
    fun cancelledWarmupSkipsDecodeAndManualRequestStillWorks() {
        val root = FrameLayout(RuntimeEnvironment.getApplication())
        val tasks = mutableListOf<Runnable>()
        val board = requireNotNull(SeekStoryboard.parse(JSONObject("""{"big_thumbs":[{
            "img_x_size":136,"img_y_size":240,"img_x_len":10,"img_y_len":10,"interval":1,
            "img_num":100,"img_url":"https://a.douyinpic.com/1"}]}""")))
        var decoded = 0
        val view = SeekPreview(root.context, { tasks.add(it) }) { _, _ ->
            decoded++
            Bitmap.createBitmap(680, 1200, Bitmap.Config.ARGB_8888)
        }
        view.warm(board, 0)
        view.cancelDownload()
        view.show(root, root, board, 12000, 100000, "", true)
        assertEquals(2, tasks.size)
        tasks.first().run()
        ShadowLooper.idleMainLooper()
        assertEquals(0, decoded)
        assertFalse(view.failed)
        tasks.last().run()
        ShadowLooper.idleMainLooper()
        assertEquals(1, decoded)
        assertEquals(View.VISIBLE, view.visibility)
        view.release()
    }

    @Test @Config(sdk = [29])
    fun naturalPlaybackWarmsNextSheetAndTapUsesItWithoutLongPress() {
        val root = FrameLayout(RuntimeEnvironment.getApplication())
        val tasks = mutableListOf<Runnable>()
        val board = requireNotNull(SeekStoryboard.parse(JSONObject("""{"big_thumbs":[{
            "img_x_size":136,"img_y_size":240,"img_x_len":10,"img_y_len":10,"interval":1,
            "img_num":145,"img_urls":["https://a.douyinpic.com/1","https://a.douyinpic.com/2"]}]}""")))
        val view = SeekPreview(root.context, { tasks.add(it) }) { _, _ ->
            Bitmap.createBitmap(680, 1200, Bitmap.Config.ARGB_8888)
        }
        view.warm(board, 0)
        view.warm(board, 100000)
        tasks.single().run()
        ShadowLooper.idleMainLooper()
        assertFalse(view.canWarm(board, 99999))
        assertTrue(view.canWarm(board, 100000))
        view.warm(board, 100000)
        view.cancelDownload()
        view.warm(board, 101000)
        assertEquals(3, tasks.size)
        tasks.drop(1).forEach { it.run() }
        ShadowLooper.idleMainLooper()
        fun tap(ms: Long) = view.show(root, root, board, ms, 145000, "", false, tap = true)
        tap(110000)
        assertEquals(View.VISIBLE, view.visibility)
        assertFalse(view.canWarm(board, 0))
        view.hide()
        tap(50000)
        assertEquals(View.GONE, view.visibility)
        assertEquals(3, tasks.size)
        view.release()
    }

    @Test @Config(sdk = [29])
    fun lateTapOnlyFillsCacheAndCannotShowAnOldTarget() {
        val root = FrameLayout(RuntimeEnvironment.getApplication())
        val tasks = mutableListOf<Runnable>()
        val board = requireNotNull(SeekStoryboard.parse(JSONObject("""{"big_thumbs":[{
            "img_x_size":136,"img_y_size":240,"img_x_len":10,"img_y_len":10,"interval":1,
            "img_num":145,"img_urls":["https://a.douyinpic.com/1","https://a.douyinpic.com/2"]}]}""")))
        val view = SeekPreview(root.context, { tasks.add(it) }) { _, _ ->
            Bitmap.createBitmap(680, 1200, Bitmap.Config.ARGB_8888)
        }
        fun tap(ms: Long, download: Boolean) =
            view.show(root, root, board, ms, 145000, "", download, tap = true)
        tap(5000, false)
        assertTrue(tasks.isEmpty())
        tap(5000, true)
        view.hide()
        tasks.single().run()
        ShadowLooper.idleMainLooper()
        assertEquals(View.GONE, view.visibility)
        tap(10000, false)
        assertEquals(View.VISIBLE, view.visibility)
        tap(110000, true)
        tap(10000, false)
        tasks.last().run()
        ShadowLooper.idleMainLooper()
        assertEquals(View.GONE, view.visibility)
        assertEquals(2, tasks.size)
        view.release()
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
        fun show(ms: Long, allowDownload: Boolean = true) = view.show(root, root, board, ms, 145000, "", allowDownload)
        show(0, false)
        assertNull(view.parent)
        assertTrue(tasks.isEmpty())
        view.warm(board, 0)
        view.show(root, root, board, 12000, 145000, "", allowDownload = false, tap = true)
        assertEquals(View.GONE, view.visibility)
        assertEquals(1, tasks.size)
        show(0)
        show(25000)
        tasks.single().run()
        ShadowLooper.idleMainLooper()
        assertEquals(View.VISIBLE, view.visibility)
        view.hide()
        show(102000, false)
        assertEquals(View.GONE, view.visibility)
        view.show(root, root, board, 35000, 145000, "", allowDownload = false, tap = true)
        assertEquals(1, tasks.size)
        assertEquals(View.VISIBLE, view.visibility)
        show(102000)
        assertEquals(View.GONE, view.visibility)
        tasks.last().run()
        view.cancelDownload()
        ShadowLooper.idleMainLooper()
        assertEquals(View.GONE, view.visibility)
        assertFalse(view.failed)
        show(102000)
        tasks.last().run()
        view.release()
        ShadowLooper.idleMainLooper()
        assertNull(view.parent)
        assertEquals(View.GONE, view.visibility)
        assertEquals(3, tasks.size)
        val unavailable = SeekPreview(root.context, { it.run() }) { _, _ -> null }
        unavailable.warm(board, 0)
        ShadowLooper.idleMainLooper()
        assertFalse(unavailable.failed)
        assertNull(unavailable.parent)
        unavailable.show(root, root, board, 0, 145000, "", true)
        ShadowLooper.idleMainLooper()
        assertTrue(unavailable.failed)
        assertEquals(View.GONE, unavailable.visibility)
    }
}
