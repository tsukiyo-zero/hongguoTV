package com.hongguotv.nativeapp

import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.hongguotv.core.*
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23, 26], qualifiers = "w960dp-h540dp-land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class TvUsabilityTest {
    private fun get(target: Any, name: String) =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)

    private fun set(target: Any, name: String, value: Any) {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
    }

    private fun texts(view: View): List<TextView> =
        if (view is ViewGroup) (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
        else if (view is TextView) listOf(view) else emptyList()

    @Test
    fun nextSeasonBannerDoesNotOpenDialogAndIsRemovedOnCancelAndBackground() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        try {
            val library = get(activity, "library") as Library
            (get(library, "loader") as ExecutorService).submit {}.get(5, TimeUnit.SECONDS)
            val account = get(activity, "cloudAccount") as AccountController
            (get(account, "worker") as ExecutorService).submit {}.get(5, TimeUnit.SECONDS)
            ShadowLooper.idleMainLooper()
            val pageWork = get(activity, "pageWork") as PageWork
            library.seasonAutoplay = true
            library.autoNext = true
            set(activity, "repository", ContentRepository(OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                    .body("""{"code":0,"data":[{"show_type":547,"video_data":[{"series_id":"222","title":"长剧第二季","content_type":1004,"episode_cnt":10,"season_index":2}]}]}""".toResponseBody()).build()
            }.build()))
            val current = Detail(Series("111", "长剧第一季"), listOf("123"))
            set(activity, "detail", current)
            set(activity, "episodeIndex", 0)
            set(activity, "foreground", true)
            set(activity, "screen", "player")
            set(activity, "pausedForLifecycle", false)
            val offer = MainActivity::class.java.getDeclaredMethod("offerNextSeason", Detail::class.java).apply { isAccessible = true }
            offer.invoke(activity, current)
            checkNotNull(pageWork.workJob).get(5, TimeUnit.SECONDS)
            ShadowLooper.idleMainLooper()
            val banner = get(activity, "seasonBanner") as TextView
            assertTrue(banner.text.contains("本季结束后播放《长剧第二季》"))
            assertFalse(banner.isFocusable)
            MainActivity::class.java.getDeclaredMethod("cancelNextSeason").apply { isAccessible = true }.invoke(activity)
            assertNull(get(activity, "seasonBanner"))
            assertNull(banner.parent)
            assertEquals("IDLE", get(activity, "seasonState").toString())
            offer.invoke(activity, current)
            checkNotNull(pageWork.workJob).get(5, TimeUnit.SECONDS)
            ShadowLooper.idleMainLooper()
            val second = get(activity, "seasonBanner") as TextView
            MainActivity::class.java.getDeclaredMethod("onPause").apply { isAccessible = true }.invoke(activity)
            assertNull(second.parent)
            assertEquals("111", (get(activity, "detail") as Detail).series.id)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun startupLocalHistoryRendersRecordsWithoutSearchingAnEmptyKeyword() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        try {
            val library = get(activity, "library") as Library
            (get(library, "loader") as ExecutorService).submit {}.get(5, TimeUnit.SECONDS)
            val account = get(activity, "cloudAccount") as AccountController
            (get(account, "worker") as ExecutorService).submit {}.get(5, TimeUnit.SECONDS)
            ShadowLooper.idleMainLooper()
            library.save(WatchProgress(Series("123", "启动历史回归"), "456", 0, 1000, 90000, false, 1000))
            set(activity, "tab", 4)
            set(activity, "query", "")
            activity.javaClass.getDeclaredMethod("showCatalog", Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(activity, true, false, false)
            ShadowLooper.idleMainLooper()
            val root = get(activity, "root") as View
            val labels = texts(root).map { it.text.toString() }
            assertTrue(labels.contains("本机历史"))
            assertFalse(labels.any { it.contains("Failed requirement") || it.contains("正在加载…") })
            assertEquals(listOf("123"), (get(activity, "catalog") as List<*>).filterIsInstance<Series>().map { it.id })
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun playbackControlsPutEpisodePickerInFirstRowAndSkipUnavailableNeighbors() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        try {
            val library = get(activity, "library") as Library
            (get(library, "loader") as ExecutorService).submit {}.get(5, TimeUnit.SECONDS)
            ShadowLooper.idleMainLooper()
            val hud = android.widget.LinearLayout(activity)
            val controls = android.widget.LinearLayout(activity)
            hud.addView(controls)
            activity.setContentView(hud)
            set(activity, "hud", hud)
            set(activity, "controls", controls)
            set(activity, "playbackText", TextView(activity))
            set(activity, "screen", "player")
            set(activity, "detail", Detail(Series("123", "测试剧"), listOf("456", "789")))
            val showPanel = activity.javaClass.getDeclaredMethod("showPanel").apply { isAccessible = true }

            showPanel.invoke(activity)
            assertEquals(listOf("播放", "上一集", "下一集", "选集"), texts(controls.getChildAt(0)).map { it.text })
            assertEquals(listOf("评论", "弹幕设置", "播放设置"), texts(controls.getChildAt(1)).map { it.text })
            val (play, previous, next, episodes) = texts(controls.getChildAt(0))
            val settings = texts(controls.getChildAt(1)).last()
            assertTrue(play.hasFocus())
            assertFalse(previous.isFocusable)
            assertEquals(next.id, play.nextFocusRightId)
            assertEquals(settings.id, episodes.nextFocusDownId)
            assertEquals(episodes.id, settings.nextFocusUpId)
            assertTrue(episodes.performClick())
            (get(activity, "episodePanel") as EpisodePanel).dismiss()
            ShadowLooper.idleMainLooper()

            set(activity, "episodeIndex", 1)
            showPanel.invoke(activity)
            val (_, lastPrevious, lastNext, lastEpisodes) = texts(controls.getChildAt(0))
            assertFalse(lastNext.isFocusable)
            assertEquals(lastEpisodes.id, lastPrevious.nextFocusRightId)
            assertEquals(lastPrevious.id, lastEpisodes.nextFocusLeftId)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun detailKeepsPlaybackCommentsAndSeparateSecondaryActions() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        try {
            val library = get(activity, "library") as Library
            (get(library, "loader") as ExecutorService).submit {}.get(5, TimeUnit.SECONDS)
            val account = get(activity, "cloudAccount") as AccountController
            (get(account, "worker") as ExecutorService).submit {}.get(5, TimeUnit.SECONDS)
            ShadowLooper.idleMainLooper()
            set(
                activity,
                "repository",
                ContentRepository(
                    OkHttpClient.Builder()
                        .addInterceptor { chain ->
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(404)
                                .message("fixture")
                                .body("".toResponseBody())
                                .build()
                        }
                        .build()
                ),
            )
            val series = Series("1", "详情测试剧", description = "很长的简介。".repeat(50))
            val data = Detail(series, (1..40).map { "$it" })
            library.save(WatchProgress(series, "25", 24, 12000, 90000, false, 1000))
            set(activity, "detail", data)
            set(activity, "episodeIndex", 24)
            set(activity, "group", 1)
            MainActivity::class
                .java
                .getDeclaredMethod("showDetail", Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }
                .invoke(activity, false)
            val root = activity.findViewById<View>(android.R.id.content)
            val rows = texts(root)
            val play = rows.first { it.text == "继续第 25 集" }
            val comments = rows.first { it.text == "评论 · 第 25 集" }
            assertFalse(rows.any { it.text.toString().startsWith("选集 · 共") })
            assertSame(play.parent, comments.parent)
            assertEquals(comments.id, play.nextFocusRightId)
            assertEquals(play.id, comments.nextFocusLeftId)
            assertNotSame(play.parent, rows.first { it.text == "加入本机收藏" }.parent)
            assertEquals(2, rows.first { it.text.toString().startsWith("很长的简介") }.maxLines)
            assertEquals(1, get(activity, "group"))
            val selected = texts(root).first { it.text == "25\n当前" }
            assertTrue(selected.isSelected)
            assertTrue(selected.foreground is DetailProgressLine)
            assertTrue(rows.any { it.text == "跳转集数" })
            val toggle = rows.first { it.text == "完整简介" }
            val accountButton = rows.first { it.text == "登录后加入账户收藏" }
            val local = rows.first { it.text == "加入本机收藏" }
            assertSame(play.parent, toggle.parent)
            assertSame(accountButton.parent, local.parent)
            assertEquals(View.VISIBLE, (local.parent as View).visibility)
            assertEquals(accountButton.id, play.nextFocusDownId)
            assertEquals(local.id, toggle.nextFocusDownId)
            assertEquals(toggle.id, comments.nextFocusRightId)
            toggle.performClick()
            assertEquals("收起简介", toggle.text)
            activity.onBackPressed()
            assertEquals("完整简介", toggle.text)
            val episodes = rows.first { it.text == "选集" }
            val related = rows.first { it.text == "其他季与相关作品" }
            assertEquals(episodes.id, local.nextFocusDownId)
            assertEquals(selected.id, episodes.nextFocusDownId)
            val grid = (selected.parent as View).parent as View
            related.performClick()
            assertEquals(View.GONE, grid.visibility)
            assertTrue(related.isSelected)
            episodes.performClick()
            assertEquals(View.VISIBLE, grid.visibility)
            assertTrue(episodes.isSelected)
            assertEquals("detail", get(activity, "screen"))
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun collapseRestoresSynopsisFocusAfterLayoutForClickAndBack() {
        val controller = Robolectric.buildActivity(android.app.Activity::class.java).setup()
        try {
            val activity = controller.get()
            val column = android.widget.LinearLayout(activity).apply { orientation = android.widget.LinearLayout.VERTICAL }
            val back = TextView(activity).apply { isFocusableInTouchMode = true }
            val toggle = TextView(activity).apply { isFocusableInTouchMode = true }
            val synopsis = DetailSynopsis(activity, "长简介\n".repeat(60))
            synopsis.bind(toggle)
            column.addView(back)
            column.addView(synopsis)
            column.addView(toggle)
            activity.setContentView(android.widget.ScrollView(activity).apply { addView(column) })
            fun layout() {
                column.measure(View.MeasureSpec.makeMeasureSpec(480, View.MeasureSpec.EXACTLY), 0)
                column.layout(0, 0, 480, column.measuredHeight)
            }
            layout()
            repeat(2) {
                toggle.performClick()
                layout()
                if (it == 0) toggle.performClick() else assertTrue(synopsis.collapse())
                layout()
                assertTrue(back.requestFocus())
                column.viewTreeObserver.dispatchOnPreDraw()
                assertTrue(toggle.hasFocus())
                assertTrue(back.requestFocus())
                column.viewTreeObserver.dispatchOnPreDraw()
                assertTrue(back.hasFocus())
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun synopsisPagesFromSeparateButtonWithoutTakingFocus() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        fun layout(view: View) {
            view.measure(View.MeasureSpec.makeMeasureSpec(480, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            view.layout(0, 0, 480, view.measuredHeight)
        }
        val short = DetailSynopsis(context, "一句话简介")
        val hidden = TextView(context)
        short.bind(hidden)
        layout(short)
        assertFalse(short.isFocusable)
        assertEquals(View.GONE, hidden.visibility)
        val long = DetailSynopsis(context, (1..80).joinToString("\n") { "第 $it 行简介" })
        val toggle = TextView(context).apply { isFocusableInTouchMode = true }
        long.bind(toggle)
        layout(long)
        assertFalse(long.isFocusable)
        assertEquals(View.VISIBLE, toggle.visibility)
        val initial = long.height
        toggle.performClick()
        assertTrue(toggle.hasFocus())
        layout(long)
        assertTrue(long.height > initial)
        val reader = long
        fun press(key: Int) = toggle.dispatchKeyEvent(android.view.KeyEvent(0, key))
        assertTrue(press(android.view.KeyEvent.KEYCODE_DPAD_DOWN))
        assertTrue(reader.scrollY > 0)
        assertTrue(press(android.view.KeyEvent.KEYCODE_DPAD_UP))
        assertEquals(0, reader.scrollY)
        repeat(40) { press(android.view.KeyEvent.KEYCODE_DPAD_DOWN) }
        assertFalse(reader.canScrollVertically(1))
        assertFalse(press(android.view.KeyEvent.KEYCODE_DPAD_DOWN))
        assertTrue(long.collapse())
        assertTrue(toggle.hasFocus())
        layout(long)
        assertEquals(initial, long.height)
        assertEquals(0, reader.scrollY)
        assertFalse(long.collapse())
    }

    @Test
    fun detailThemePrefersColoredEdgesAndFallsBackToCenter() {
        val red = android.graphics.Color.RED
        val blue = android.graphics.Color.BLUE
        fun poster(border: Int) = IntArray(256) {
            if (it % 16 in 2..13 && it / 16 in 2..13) red else border
        }
        val warm = DetailVisual.dominant(IntArray(256) { red })
        val cool = DetailVisual.dominant(IntArray(256) { blue })
        assertNotEquals(warm, cool)
        assertEquals(cool, DetailVisual.dominant(poster(blue)))
        assertEquals(warm, DetailVisual.dominant(poster(android.graphics.Color.WHITE)))
        assertEquals(warm, DetailVisual.dominant(poster(android.graphics.Color.TRANSPARENT)))
    }

    @Test
    fun detailThemeIgnoresNeutralPixelsAndKeepsDarkTones() {
        val neutral = intArrayOf(0, -1, android.graphics.Color.BLACK)
        val warm = DetailVisual.dominant(neutral + android.graphics.Color.RED)
        val cool = DetailVisual.dominant(neutral + android.graphics.Color.BLUE)
        assertEquals(DetailVisual.dominant(intArrayOf()), DetailVisual.dominant(neutral))
        assertTrue(android.graphics.Color.red(warm) > android.graphics.Color.blue(warm))
        assertTrue(android.graphics.Color.blue(cool) > android.graphics.Color.red(cool))
        assertTrue(android.graphics.Color.red(warm) <= 100)
    }

    @Test
    fun watchHubLivesUnderHistoryAndPreservesBothHistorySources() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        try {
            val library = get(activity, "library") as Library
            (get(library, "loader") as ExecutorService).submit {}.get(5, TimeUnit.SECONDS)
            ShadowLooper.idleMainLooper()
            val switch = MainActivity::class.java.getDeclaredMethod("switchTab", Int::class.javaPrimitiveType)
                .apply { isAccessible = true }
            switch.invoke(activity, 4)
            fun tab(index: Int) = (get(activity, "nav") as List<*>)[index] as TextView
            val root = get(activity, "root") as View
            assertEquals(7, (get(activity, "nav") as List<*>).size)
            assertEquals(tab(1).id, tab(0).nextFocusRightId)
            fun sources() = (get(activity, "sourceButtons") as List<*>).map { it as TextView }
            assertEquals(listOf("继续追看", "本机历史", "账户历史"), sources().map { it.text.toString() })
            sources()[0].performClick()
            assertTrue(texts(root).any { it.text == "去找剧" })
            library.save(BackupProgress(Series("123", "追剧测试"), "456", 2, 15000, 60000, false, 100000))
            switch.invoke(activity, 4)
            assertTrue(texts(root).any { it.text == "追剧测试" })
            assertEquals(sources()[0].id, tab(4).nextFocusDownId)
            assertEquals("继续观看", root.findViewById<TextView>(sources()[0].nextFocusDownId).text.toString())
            for (i in listOf(1, 2, 0)) {
                sources()[i].performClick()
                assertTrue(sources()[i].isSelected)
                assertTrue(sources()[i].hasFocus())
            }
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun watchHubMergesBeforeFilteringAndPrefersLocalOnTies() {
        fun local(id: String) = BackupProgress(Series(id, id), "1", 0, 100, 200, false, 10)
        fun cloud(id: String, time: Long, end: Boolean = false) =
            CloudProgress(Series(id, id), "2", 1, if (end) 200 else 120, 200, time, 2)
        val rows = WatchEntry.merge(
            listOf("a", "b", "c", "d").map(::local),
            listOf(cloud("a", 10), cloud("b", 11), cloud("c", 12, true), cloud("e", 9)),
        ) { it == "d" }
        assertEquals(listOf("b", "a", "e"), rows.map { it.id })
        assertEquals(1, rows.first().hint.index)
        assertEquals(0, rows[1].hint.index)
        assertEquals(0.5f, rows[1].fraction)
    }

    @Test
    fun watchHubMovesAcrossPagesAndOpensSelectedSeries() {
        val controller = Robolectric.buildActivity(android.app.Activity::class.java).setup()
        try {
            val context = controller.get()
            val rows = WatchEntry.merge((1..9).map {
                BackupProgress(Series("$it", "测试剧$it"), "1", 0, 10, 100, false, 100L - it)
            }, emptyList()) { false }
            var selected = ""
            var opened = ""
            val hub = WatchHub(context, rows, "", { _, _ -> }, { selected = it }) { series, resume ->
                opened = "${series.id}:$resume"
            }
            val nav = TextView(context).apply { id = View.generateViewId() }
            context.setContentView(hub)
            ShadowLooper.idleMainLooper()
            hub.enter(nav, listOf(nav), nav, false, false)
            val play = hub.findViewById<View>(nav.nextFocusDownId)
            assertTrue(hub.findViewById<View>(play.nextFocusDownId).requestFocus())
            repeat(8) { step ->
                hub.findFocus()!!.dispatchKeyEvent(android.view.KeyEvent(0, android.view.KeyEvent.KEYCODE_DPAD_RIGHT))
                assertEquals((step + 2).toString(), selected)
            }
            assertEquals("9", selected)
            hub.findFocus()!!.performClick()
            assertEquals("9:true", opened)
            repeat(2) {
                hub.findFocus()!!.dispatchKeyEvent(android.view.KeyEvent(0, android.view.KeyEvent.KEYCODE_DPAD_LEFT))
            }
            assertEquals("7", selected)
            texts(hub).first { it.text == "剧集详情" }.performClick()
            assertEquals("7:false", opened)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun movingTopBarFocusSwitchesTabsWithoutConfirmationAndKeepsFocus() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        try {
            val library = get(activity, "library") as Library
            (get(library, "loader") as ExecutorService).submit {}.get(5, TimeUnit.SECONDS)
            ShadowLooper.idleMainLooper()
            MainActivity::class.java.getDeclaredMethod("switchTab", Int::class.javaPrimitiveType)
                .apply { isAccessible = true }
                .invoke(activity, 6)
            fun tab(index: Int) = (get(activity, "nav") as List<*>)[index] as View

            assertTrue(tab(2).requestFocus())
            assertTrue(tab(3).requestFocus())
            assertEquals(6, get(activity, "tab"))
            ShadowLooper.idleMainLooper(160, TimeUnit.MILLISECONDS)
            assertEquals(3, get(activity, "tab"))
            assertTrue(tab(3).hasFocus())
            assertEquals(tab(4).id, tab(3).nextFocusRightId)

            assertTrue(tab(4).requestFocus())
            ShadowLooper.idleMainLooper(160, TimeUnit.MILLISECONDS)
            assertEquals(4, get(activity, "tab"))
            assertTrue(tab(4).hasFocus())
            assertTrue(tab(3).requestFocus())
            activity.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DPAD_DOWN))
            assertEquals(3, get(activity, "tab"))
            ShadowLooper.idleMainLooper(200, TimeUnit.MILLISECONDS)
            assertEquals(3, get(activity, "tab"))
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun settingsSeparatesAccountDataAndUpdatesWithValidFocusLinks() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        try {
            val library = get(activity, "library") as Library
            (get(library, "loader") as ExecutorService).submit {}.get(5, TimeUnit.SECONDS)
            (get(get(activity, "cloudAccount")!!, "worker") as ExecutorService)
                .submit {}
                .get(5, TimeUnit.SECONDS)
            ShadowLooper.idleMainLooper()
            MainActivity::class
                .java
                .getDeclaredMethod("switchTab", Int::class.javaPrimitiveType)
                .apply { isAccessible = true }
                .invoke(activity, 6)
            val root = activity.findViewById<View>(android.R.id.content)
            root.measure(View.MeasureSpec.makeMeasureSpec(960, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(540, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, 960, 540)
            val quality = texts(root).first { it.text.toString().startsWith("默认清晰度") }
            assertTrue(quality.hasFocus())
            val card = quality.parent as View
            assertEquals(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, card.layoutParams.height)
            val rows = texts(root)
            listOf("播放", "外观与操作", "账户", "应用与更新").forEach { title ->
                assertTrue(rows.any { it.text == title })
            }
            val appearance = root.findViewWithTag<View>("settings-category-1")
            appearance.requestFocus()
            appearance.performClick()
            val startup = texts(root).first { it.text.toString().startsWith("启动页面") }
            assertTrue(startup.hasFocus())
            assertEquals(appearance.id, startup.nextFocusLeftId)
            val clock = texts(root).first { it.text.toString().startsWith("播放时钟") }
            clock.requestFocus()
            root.findViewWithTag<View>("settings-category-0").requestFocus()
            assertTrue(texts(root).any { it.text.toString().startsWith("默认清晰度") })
            appearance.requestFocus()
            appearance.performClick()
            assertTrue(texts(root).first { it.text.toString().startsWith("播放时钟") }.hasFocus())
            val switches = mutableListOf<android.widget.Switch>()
            fun findSwitches(view: View) {
                if (view is android.widget.Switch) switches += view
                if (view is ViewGroup) for (i in 0 until view.childCount) findSwitches(view.getChildAt(i))
            }
            findSwitches(root)
            val preview = switches.single()
            val previous = library.homeAutoplay
            (preview.parent as View).performClick()
            assertEquals(!previous, library.homeAutoplay)
            assertEquals(!previous, preview.isChecked)
            assertFalse(preview.isFocusable)
            root.findViewWithTag<View>("settings-category-2").requestFocus()
            val account = texts(root).first { it.text == "登录与账户管理" }
            assertEquals(root.findViewWithTag<View>("settings-category-2").id, account.nextFocusLeftId)
            assertFalse(texts(root).any { it.text.toString().startsWith("版本与更新") })
            root.findViewWithTag<View>("settings-category-3").requestFocus()
            assertTrue(texts(root).any { it.text.toString().startsWith("版本与更新") })
            assertFalse(texts(root).any { it.text == "登录与账户管理" })
        } finally {
            controller.destroy()
        }
    }
}
