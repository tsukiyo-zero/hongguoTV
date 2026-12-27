package com.hongguotv.nativeapp

import android.view.KeyEvent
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
    fun singlePointerTapFocusesAndOpensCardOnce() {
        val controller = Robolectric.buildActivity(android.app.Activity::class.java).setup()
        try {
            val context = controller.get()
            val tab = View(context).apply { id = View.generateViewId() }
            val opened = mutableListOf<Int>()
            val strip = CastStrip(context, listOf(CastTile("甲", "", ""), CastTile("乙", "", "")),
                listOf(tab), false, { _, _ -> }, 0, {}, { opened.add(it) })
            context.setContentView(strip)
            strip.measure(View.MeasureSpec.makeMeasureSpec(960, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(540, View.MeasureSpec.EXACTLY))
            strip.layout(0, 0, 960, 540)
            strip.focusCurrent()
            val second = strip.findViewById<View>(strip.findViewById<View>(tab.nextFocusDownId).nextFocusRightId)
            for (action in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
                val event = android.view.MotionEvent.obtain(0, 1, action, 20f, 20f, 0)
                second.dispatchTouchEvent(event)
                event.recycle()
            }
            ShadowLooper.idleMainLooper()
            assertTrue(second.hasFocus())
            assertEquals(listOf(1), opened)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun castLastPageReturnsToPreviousCard() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val tab = View(context).apply { id = View.generateViewId() }
        val tiles = (1..7).map { CastTile("演员$it", "", "") }
        val strip = CastStrip(context, tiles, listOf(tab), false, { _, _ -> }, 5, {}, {})
        strip.focusCurrent()
        fun move(key: Int) {
            strip.measure(View.MeasureSpec.makeMeasureSpec(960, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(540, View.MeasureSpec.AT_MOST))
            strip.layout(0, 0, strip.measuredWidth, strip.measuredHeight)
            val card = strip.findViewById<View>(tab.nextFocusDownId)
            assertTrue("焦点应在卡片上", card.isFocused)
            assertTrue(card.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key)))
            assertTrue(strip.findViewById<View>(tab.nextFocusDownId).hasFocus())
        }
        move(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertTrue(texts(strip).any { it.text == "演员7" })
        move(KeyEvent.KEYCODE_DPAD_LEFT)
        assertTrue((texts(strip).single { it.text == "演员6" }.parent as View).hasFocus())
    }

    @Test
    fun castRestoresFocusAndHidesSpoilers() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        try {
            val library = get(activity, "library") as Library
            (get(library, "loader") as ExecutorService).submit {}.get(5, TimeUnit.SECONDS)
            val account = get(activity, "cloudAccount") as AccountController
            (get(account, "worker") as ExecutorService).submit {}.get(5, TimeUnit.SECONDS)
            ShadowLooper.idleMainLooper()
            set(activity, "foreground", true)
            var now = 0L
            set(activity, "repository", ContentRepository(OkHttpClient.Builder().addInterceptor { chain ->
                val data = when (chain.request().url.encodedPath) {
                    "/detail" -> """{"detail_page":{"seriesDetail":{"celebrities":[{"nickname":"演员甲","celebrity_id":"123"}]}}}"""
                    "/character/123" -> if (now > 900_000L)
                        """{"character_(id)/page":{"person_id":"123","videoList":[{"series_id":"111","series_title":"测试"},{"series_id":"222","series_title":"作品甲"}]}}"""
                    else """{"character_(id)/page":{"person_id":"123","videoList":[{"series_id":"222","series_title":"作品甲"},{"series_id":"111","series_title":"测试"}]}}"""
                    else -> "{}"
                }
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                    .body(("_ROUTER_DATA = {\"loaderData\":" + data + "}").toResponseBody()).build()
            }.build(), { now }))
            val root = activity.findViewById<View>(android.R.id.content)
            fun awaitCast() {
                val job = activity.javaClass.getDeclaredMethod("getCastWork").apply { isAccessible = true }
                    .invoke(activity) as PageWork
                checkNotNull(job.workJob).get(5, TimeUnit.SECONDS)
                ShadowLooper.idleMainLooper()
            }
            fun show(record: String, label: String): View {
                set(activity, "detail", Detail(Series("111", "测试"), listOf("1"), record))
                activity.javaClass.getDeclaredMethod("showDetail", Boolean::class.javaPrimitiveType)
                    .apply { isAccessible = true }.invoke(activity, false)
                ShadowLooper.idleMainLooper(500, TimeUnit.MILLISECONDS)
                awaitCast()
                val tab = texts(root).single { it.text == label }
                tab.performClick()
                return root.findViewById<View>(tab.nextFocusDownId).apply { requestFocus() }
            }
            fun resumePage() {
                set(activity, "initialCatalogPending", false)
                for (name in listOf("onStop", "onResume")) {
                    activity.javaClass.getDeclaredMethod(name).apply { isAccessible = true }.invoke(activity)
                }
            }
            val intro = "秘密结局\\n".repeat(40)
            val role = show("""{"actor_info":[{"role":"小雨","role_intro":"$intro"},{"role":"小明","role_intro":"另一段剧情"}]}""", "角色图鉴")
            assertFalse(texts(root).any { it.text.contains("秘密结局") })
            role.performClick()
            val reader = texts(root).single { it.text.contains("秘密结局") }.parent as android.widget.ScrollView
            reader.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(106, View.MeasureSpec.EXACTLY))
            reader.layout(0, 0, 320, 106)
            assertFalse(reader.isFocusable)
            assertTrue(role.hasFocus())
            role.measure(View.MeasureSpec.makeMeasureSpec(140, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(160, View.MeasureSpec.EXACTLY))
            role.layout(0, 0, 140, 160)
            assertTrue("长简介应超出阅读区", reader.getChildAt(0).height > reader.height)
            repeat(100) {
                role.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN))
            }
            assertTrue(reader.scrollY > 0)
            assertFalse(reader.canScrollVertically(1))
            role.performClick()
            assertFalse(texts(root).any { it.text.contains("秘密结局") })
            assertTrue(role.hasFocus())
            assertEquals("detail", get(activity, "screen"))
            role.performClick()
            val nextRole = root.findViewById<View>(role.nextFocusRightId)
            nextRole.requestFocus()
            assertFalse(texts(root).any { it.text.contains("秘密结局") })
            nextRole.performClick()
            assertTrue(texts(root).any { it.text.contains("另一段剧情") })
            resumePage()
            assertFalse(texts(root).any { it.text.contains("秘密结局") })
            val restoredRole = texts(root).single { it.text == "小明" }.parent as View
            assertTrue(restoredRole.hasFocus())
            assertFalse(texts(root).any { it.text.contains("另一段剧情") })
            restoredRole.performClick()
            activity.onBackPressed()
            assertEquals("catalog", get(activity, "screen"))
            show("", "演员阵容").performClick()
            awaitCast()
            assertTrue(texts(root).any { it.text == "作品甲" })
            val hot = texts(root).single { it.text == "最热作品" }
            val down = android.view.MotionEvent.obtain(0, 1, android.view.MotionEvent.ACTION_DOWN, 20f, 20f, 0)
            hot.dispatchTouchEvent(down)
            down.recycle()
            assertTrue(hot.hasFocus())
            hot.performClick()
            (texts(root).single { it.text == "作品甲" }.parent as View).performClick()
            resumePage()
            now = 900_001L
            activity.onBackPressed()
            awaitCast()
            assertEquals("测试", texts(root).first { it.text == "作品甲" || it.text == "测试" }.text)
            assertTrue(texts(root).single { it.text == "最热作品" }.isSelected)
            assertTrue((texts(root).single { it.text == "作品甲" }.parent as View).hasFocus())
            activity.onBackPressed()
            val actor = texts(root).single { it.text == "演员甲" }.parent as View
            assertTrue(actor.hasFocus())
            actor.performClick()
            (texts(root).single { it.text == "当前剧集" }.parent as View).performClick()
            assertTrue(texts(root).single { it.text == "选集" }.isSelected)
            assertTrue(texts(root).any { it.hasFocus() && it.text.startsWith("1") })
        } finally {
            controller.destroy()
        }
    }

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
            toggle.performClick()
            assertEquals("完整简介", toggle.text)
            assertTrue(toggle.hasFocus())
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
            toggle.performClick()
            assertEquals("收起简介", toggle.text)
            activity.onBackPressed()
            assertEquals("catalog", get(activity, "screen"))
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun confirmRestoresSynopsisFocusAfterLayout() {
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
                toggle.performClick()
                assertEquals("完整简介", toggle.text)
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
        toggle.performClick()
        assertEquals("完整简介", toggle.text)
        assertTrue(toggle.hasFocus())
        layout(long)
        assertEquals(initial, long.height)
        assertEquals(0, reader.scrollY)
        assertFalse(press(KeyEvent.KEYCODE_DPAD_DOWN))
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
