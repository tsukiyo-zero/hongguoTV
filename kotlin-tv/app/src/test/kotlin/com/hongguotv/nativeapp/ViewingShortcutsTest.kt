// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.app.AlertDialog
import android.view.KeyEvent
import com.hongguotv.core.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23, 26])
class ViewingShortcutsTest {
    @Test
    fun historyDistinguishesEpisodeCompletionAndLatestRecord() {
        val series = Series("1", "剧", badge = "全2集")
        val row = BackupProgress(series, "1", 0, 100, 100, true, 10)
        val first = ViewingHint.local(row, false)
        val last = ViewingHint.local(row.copy(episodeIndex = 1), false)
        assertTrue(HistoryFilter.UNFINISHED.accepts(first.finished))
        assertTrue(HistoryFilter.FINISHED.accepts(last.finished))
        assertFalse(HistoryFilter.UNFINISHED.accepts(last.finished))
        assertTrue(ViewingHint.local(row, true).finished)
        assertFalse(ViewingHint.local(row.copy(series = series.copy(badge = "更新至1集")), false).finished)
        val cloud = ViewingHint.cloud(CloudProgress(series, "2", 1, 99, 100, 11))
        assertFalse(cloud.finished)
        assertEquals(cloud, ViewingHint.latest(last, cloud))
        assertEquals(last, ViewingHint.latest(last, cloud.copy(updatedAt = 10)))
    }

    @Test
    fun recentCloudHistoryPartitionsWithoutLosingRows() {
        val row = CloudProgress(Series("1", "作品"), "2", 1, 89000, 90000, 11, 2)
        val rows = listOf(row, row.copy(episodeIndex = 0), row.copy(episodeCount = 0),
            row.copy(position = 80000), row.copy(duration = 0, progressRate = 1.0),
            row.copy(duration = 0), row.copy(series = Series("1", "作品", badge = "更新至2集")))
        val states = rows.map { ViewingHint.cloud(it).finished }
        assertEquals(listOf(true, false, false, false, true, false, false), states)
        assertEquals(5, states.count(HistoryFilter.UNFINISHED::accepts))
        assertEquals(2, states.count(HistoryFilter.FINISHED::accepts))
    }

    @Test
    fun seekStepsAndFeedback() {
        assertEquals(10000L, SeekSteps.millis(99, 0))
        assertEquals(5000L, SeekSteps.millis(5, 0))
        assertEquals(30000L, SeekSteps.millis(30, 8))
        assertEquals("快退 15 秒", SeekSteps.feedback(-15000))
        assertEquals("快进 30 秒", SeekSteps.feedback(30000))
    }

    @Test
    fun recycledPosterClearsHistoryAndPickerValidatesBeforePlaying() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val tools = TvTools(activity)
        try {
            val card = CatalogPosterCard(activity)
            card.show(Series("1", "甲"), progressText = "看到第 3 集")
            assertTrue(card.contentDescription.contains("看到"))
            card.show(Series("2", "乙"))
            assertFalse(card.contentDescription.contains("看到"))
            var played = -1
            tools.episodePicker(3, 0, null, { played = it }) { fail("不应触发定位") }
            val dialog = ShadowAlertDialog.getLatestAlertDialog()
            fun key(code: Int) {
                dialog.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
            }
            key(KeyEvent.KEYCODE_9)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            assertTrue(dialog.isShowing)
            assertEquals(-1, played)
            key(KeyEvent.KEYCODE_DEL)
            key(KeyEvent.KEYCODE_2)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            assertEquals(1, played)
        } finally {
            tools.close()
            controller.pause().stop().destroy()
        }
    }
}
