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

    @Test fun previewReservesMemoryForPlayback() {
        val mb = 1024L * 1024
        val board = previewBoard()
        assertTrue(SeekPreview.fitsPreviewBudget(board, 64 * mb, 20 * mb))
        assertFalse(SeekPreview.fitsPreviewBudget(board, 64 * mb, 40 * mb))
        assertFalse(SeekPreview.fitsPreviewBudget(board, 32 * mb, 0))
    }

    @Test fun limitedRangeConversionPreservesBlackWhiteAndChroma() {
        assertEquals(0xff000000.toInt(), PreviewHevc.rgb(16,128,128))
        assertEquals(0xffffffff.toInt(), PreviewHevc.rgb(235,128,128))
        assertTrue(PreviewHevc.rgb(81,90,240) ushr 16 and 255 >= 250)
        assertTrue(PreviewHevc.rgb(41,240,110) and 255 >= 250)
    }

    @Test fun paddedRowsAndInterleavedChromaRespectCropAndBufferOffset() {
        val y = java.nio.ByteBuffer.allocate(30)
        y.put(18, 81).put(20, 41)
        val uv = java.nio.ByteBuffer.allocate(16)
        uv.put(8, 90).put(9, 240.toByte()).put(10, 240.toByte()).put(11, 110)
        val luma = PreviewHevc.Plane(y, 8, 1, 4)
        val u = PreviewHevc.Plane(uv, 6, 2, 2)
        uv.position(1)
        val v = PreviewHevc.Plane(uv, 6, 2, 2)
        val line = IntArray(2)
        PreviewHevc.readRow(luma, u, v, 2, 2, line)
        assertArrayEquals(intArrayOf(PreviewHevc.rgb(81,90,240), PreviewHevc.rgb(41,240,110)), line)
    }

    @Test @Config(sdk = [29])
    fun unsupportedSheetDoesNotLoopOrBlockTimeSeeking() {
        val root = FrameLayout(RuntimeEnvironment.getApplication())
        var tries = 0
        val view = SeekPreview(root.context, { it.run() }) { _, _ ->
            tries++
            throw PreviewHevc.UnsupportedSheet()
        }
        val board = previewBoard()
        view.warm(board, 0)
        ShadowLooper.idleMainLooper(10000, TimeUnit.MILLISECONDS)
        assertFalse(view.canWarm(board, 0))
        view.show(root, root, board, 1000, 90000, "", true)
        assertEquals(1, tries)
        assertNull(view.parent)
        view.release()
    }

    @Test fun brokenOrOversizedContainersAreRejected() {
        for (size in listOf(0, 7, 64, 1024*1024+1)) {
            assertTrue(runCatching { PreviewHevc.split(ByteArray(size), 1360, 2400) }.isFailure)
        }
    }

    @Test @Config(sdk = [29])
    fun localTvFixturesWhenAvailable() {
        val folder = java.io.File("../../outputs/preview-lab")
        if (!folder.resolve("4.heic").exists()) return
        val sizes = listOf(1360 to 2400,1360 to 2400,2360 to 1360,2360 to 1360,2400 to 1340)
        sizes.forEachIndexed { i, (w,h) ->
            val data = folder.resolve("$i.heic").readBytes()
            val (config, frame) = PreviewHevc.split(data.copyOf(), w, h)
            assertEquals(1, config.int)
            assertEquals(1, frame.int)
            assertEquals(38, frame.get().toInt())
            assertTrue(runCatching { PreviewHevc.split(data.copyOf(), w-2, h) }.isFailure)
            assertTrue(runCatching { PreviewHevc.split(data.copyOf(data.size-1), w, h) }.isFailure)
        }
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

    @Test fun shortEpisodeCanWarmAfterFirstSecond() {
        fun allowed(stable: Long = 1000, left: Long = 55000, buffer: Long = 8000,
                    loading: Boolean = true, busy: Boolean = false, metered: Boolean = false) =
            PreviewWarmup.allowed(stable, left, buffer, 1f, loading, busy) { !metered }
        assertTrue(allowed())
        assertFalse(allowed(stable = 999))
        assertFalse(allowed(left = 4999))
        assertFalse(allowed(buffer = 7999))
        assertFalse(allowed(busy = true))
        assertFalse(allowed(buffer = 15000, busy = true))
        assertFalse(allowed(buffer = 90000, loading = false, busy = true))
        assertTrue(allowed(buffer = 15000))
        assertFalse(allowed(metered = true))
    }

    @Test fun busyPlayerSkipsSystemQueries() {
        fun allowed(stable: Long = 1000, loading: Boolean = false, busy: Boolean = false) =
            PreviewWarmup.allowed(stable, 90000, 7000, 1f, loading, busy) {
                error("首播或缓冲不足时不应查询系统能力和网络")
            }
        assertFalse(allowed(stable = 900))
        assertFalse(allowed(loading = true))
        assertFalse(allowed(busy = true))
    }

    @Test fun downloadBudgetAccountsForSpeedAndNextEpisode() {
        assertTrue(PreviewWarmup.canDownload(4000, 1f, false, false))
        assertFalse(PreviewWarmup.canDownload(3999, 1f, false, false))
        assertFalse(PreviewWarmup.canDownload(15999, 2f, true, false))
        assertTrue(PreviewWarmup.canDownload(16000, 2f, true, false))
        assertFalse(PreviewWarmup.canDownload(29999, 2f, false, true))
        assertTrue(PreviewWarmup.canDownload(30000, 2f, true, true))
    }

    @Test @Config(sdk = [29])
    fun failedRequestsBackOffButManualSeekCanRecover() {
        val root = FrameLayout(RuntimeEnvironment.getApplication())
        val board = previewBoard()
        var tries = 0
        val view = SeekPreview(root.context, { it.run() }) { _, _ ->
            if (++tries <= 3) null else Bitmap.createBitmap(680, 1200, Bitmap.Config.ARGB_8888)
        }
        fun seek() = view.show(root, root, board, 0, 100000, "", true)
        seek()
        ShadowLooper.idleMainLooper()
        seek()
        assertEquals(1, tries)
        for (delay in listOf(2000L, 6000L)) {
            ShadowLooper.idleMainLooper(delay - 1, TimeUnit.MILLISECONDS)
            assertFalse(view.canWarm(board, 0))
            ShadowLooper.idleMainLooper(1, TimeUnit.MILLISECONDS)
            view.warm(board, 0)
            ShadowLooper.idleMainLooper()
        }
        assertEquals(3, tries)
        ShadowLooper.idleMainLooper(10000, TimeUnit.MILLISECONDS)
        assertFalse(view.canWarm(board, 0))
        seek()
        ShadowLooper.idleMainLooper()
        assertEquals(View.VISIBLE, view.visibility)
        view.release()
    }

    @Test @Config(sdk = [29])
    fun releaseDuringDownloadKeepsImageForNextSeekWithoutPoppingUp() {
        val root = FrameLayout(RuntimeEnvironment.getApplication())
        val board = previewBoard()
        val tasks = mutableListOf<Runnable>()
        val view = SeekPreview(root.context, { tasks.add(it) }) { _, _ ->
            Bitmap.createBitmap(680, 1200, Bitmap.Config.ARGB_8888)
        }
        view.show(root, root, board, 0, 100000, "", true)
        view.show(root, root, board, 10000, 100000, "", false)
        view.hide()
        tasks.single().run()
        ShadowLooper.idleMainLooper()
        assertEquals(View.GONE, view.visibility)
        view.show(root, root, board, 20000, 100000, "", false)
        assertEquals(View.VISIBLE, view.visibility)
        assertEquals(1, tasks.size)
        view.release()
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
        view.show(root, root, board, 12000, 100000, "", false)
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
        view.cancelWarmup()
        view.warm(board, 0)
        view.show(root, root, board, 12000, 100000, "", true)
        view.hide()
        view.cancelWarmup()
        view.show(root, root, board, 12000, 100000, "", false)
        assertEquals(2, tasks.size)
        tasks.first().run()
        ShadowLooper.idleMainLooper()
        assertEquals(0, decoded)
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
        fun tap(ms: Long) = view.show(root, root, board, ms, 145000, "", false)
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
            view.show(root, root, board, ms, 145000, "", download)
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
        view.show(root, root, board, 12000, 145000, "", allowDownload = false)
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
        view.show(root, root, board, 35000, 145000, "", allowDownload = false)
        assertEquals(1, tasks.size)
        assertEquals(View.VISIBLE, view.visibility)
        show(102000)
        assertEquals(View.GONE, view.visibility)
        tasks.last().run()
        view.cancelDownload()
        ShadowLooper.idleMainLooper()
        assertEquals(View.GONE, view.visibility)
        show(102000)
        tasks.last().run()
        view.release()
        ShadowLooper.idleMainLooper()
        assertNull(view.parent)
        assertEquals(View.GONE, view.visibility)
        assertEquals(3, tasks.size)
    }
}
