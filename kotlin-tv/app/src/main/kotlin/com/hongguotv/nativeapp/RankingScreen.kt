// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

// 排行榜界面组件：展示榜单，转发作品点击和加载请求。

import android.app.Activity
import android.view.Gravity
import android.view.View
import android.widget.*
import com.hongguotv.core.*

/** Recycled poster grid: one focus target per work, stable source ranks after filtering. */
internal class RankingScreen(
    private val activity: Activity,
    private val state: RankBrowserState,
    nav: List<View>,
    private val tools: TvTools,
    private val cover: (ImageView, String) -> Unit,
    private val open: (Series) -> Unit,
    private val more: (Series, View) -> Unit,
    private val load: (RankBoard, ((RankSnapshot?, String?) -> Unit)) -> Unit,
) : LinearLayout(activity) {
    private val nav = nav.toList()
    var progressLabel: (Series) -> String = { "" }
    private val initialSelection = state.selectedId
    private val controls = mutableListOf<TextView>()
    private val subtitle = label("", 12f, TvStyle.muted)
    private val body = LinearLayout(activity).apply { orientation = VERTICAL }
    private var filterButton: TextView
    private var refreshButton: TextView
    private var browser: ContinuousCatalogView? = null

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun label(value: String, size: Float = 16f, color: Int = TvStyle.text) =
        TextView(activity).apply {
            text = value
            textSize = size
            setTextColor(color)
            includeFontPadding = false
        }

    private fun params(w: Int = -1, h: Int = -2) = LayoutParams(w, h)

    private fun row() = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }

    private fun button(value: String, action: () -> Unit) =
        label(value, 15f).apply {
            id = View.generateViewId()
            isFocusable = true
            isClickable = true
            focusOnPress()
            gravity = Gravity.CENTER
            setPadding(dp(15), dp(10), dp(15), dp(10))
            minHeight = dp(42)
            fun paint() {
                setTextColor(if (isSelected) TvStyle.accent else TvStyle.text)
                background = TvStyle.card(activity, hasFocus(), isSelected)
            }
            setOnFocusChangeListener { _, _ -> paint() }
            setOnClickListener { requestFocus(); action() }
            paint()
        }

    init {
        orientation = VERTICAL
        val bar = row().apply { setPadding(0, dp(6), 0, dp(8)) }
        RankBoard.entries.forEach { board ->
            val control =
                button(board.label) {
                        // 每榜独立异步：TTL 内的缓存直接渲染零请求；未缓存或过期则后台
                        // 拉取该榜，其他榜单的在途请求不受影响，切换不会让任何读取重来。
                        if (state.board == board) return@button
                        state.select(board)
                        markControls()
                        render()
                        maybeRefresh(board)
                    }
                    .apply {
                        isSelected = state.board == board
                        nextFocusUpId = nav[2].id
                    }
            bar.addView(
                control,
                params().apply {
                    width = dp(92)
                    rightMargin = dp(8)
                },
            )
            controls += control
        }
        subtitle.maxLines = 1
        subtitle.ellipsize = android.text.TextUtils.TruncateAt.END
        subtitle.gravity = Gravity.CENTER
        bar.addView(subtitle, params(0, -2).apply { weight = 1f })
        filterButton = button("筛选题材") { chooseTopic() }.apply { nextFocusUpId = nav[2].id }
        refreshButton = button("刷新") { maybeRefresh(state.board, force = true) }
            .apply { nextFocusUpId = nav[2].id }
        bar.addView(filterButton, params(-2))
        bar.addView(refreshButton, params(-2).apply { leftMargin = dp(8) })
        controls += filterButton
        controls += refreshButton
        controls.forEachIndexed { i, v ->
            v.nextFocusLeftId = controls.getOrNull(i - 1)?.id ?: v.id
            v.nextFocusRightId = controls.getOrNull(i + 1)?.id ?: v.id
        }
        addView(bar)
        addView(body, params(-1, 0).apply { weight = 1f })
        markControls()
        render()
    }

    private val receiveRefresh = ::showRefresh

    override fun onDetachedFromWindow() {
        if (state.onRefreshFinished === receiveRefresh) state.onRefreshFinished = null
        browser?.close()
        super.onDetachedFromWindow()
    }

    fun back(): Boolean {
        if (nav.any { it.hasFocus() }) return false
        if (controls.any { it.hasFocus() }) nav[2].requestFocus()
        else controls[state.board.ordinal].requestFocus()
        return true
    }

    private fun markControls() {
        nav.forEach { it.nextFocusDownId = controls[state.board.ordinal].id }
        RankBoard.entries.forEachIndexed { i, b ->
            controls[i].isSelected = state.board == b
            controls[i].text = b.label + if (state.isRefreshing(b)) " …" else ""
            controls[i].setTextColor(if (state.board == b) TvStyle.accent else TvStyle.text)
            controls[i].background = TvStyle.card(activity, controls[i].hasFocus(), state.board == b)
        }
        refreshButton.text = if (state.isRefreshing(state.board)) "读取中…" else "刷新"
    }

    fun start(force: Boolean, focusNav: Boolean) {
        state.onRefreshFinished = receiveRefresh
        if (focusNav) nav[2].requestFocus() else controls[state.board.ordinal].requestFocus()
        // 进入页面时 TTL 内的缓存直接展示；是否续期由状态机判断，不做模态等待。
        maybeRefresh(state.board, force = force && !state.isFresh(state.board))
        if (!focusNav && initialSelection.isNotEmpty()) {
            val grid = browser?.grid ?: return
            // 触摸模式下网格可能在获得焦点时重置选中项，按作品 ID 恢复。
            val index = state.snapshots[state.board]?.filtered(state.topic)
                ?.indexOfFirst { it.id == initialSelection } ?: -1
            grid.requestFocusFromTouch()
            if (index >= 0) {
                grid.setSelection(index)
                grid.post {
                    if (browser?.grid === grid && grid.hasFocus() && grid.selectedItemPosition != index)
                        grid.setSelection(index)
                }
            }
        }
    }

    /** 单一入口：按 TTL 决定是否拉取当前/目标榜单；同榜在途自动去重，跨榜并行。 */
    private fun maybeRefresh(target: RankBoard, force: Boolean = false) {
        if (!force && state.isFresh(target)) return
        if (!state.beginRefresh(target)) {
            markControls()
            return
        }
        markControls()
        if (target == state.board) {
            refreshButton.text = "读取中…"
            render()
        }
        // 在途任务只更新共享状态，由完成时仍在展示的页面接收结果。
        val owner = state
        load(target) { snapshot, error -> owner.endRefresh(target, snapshot, error) }
    }

    private fun showRefresh(target: RankBoard, snapshot: RankSnapshot?, error: String?) {
        markControls()
        if (target != state.board) return // 其他榜的后台完成只更新按钮状态
        refreshButton.text = "刷新"
        if (snapshot != null) {
            render()
        } else {
            render()
            if (state.snapshots[target] == null) {
                body.removeAllViews()
                body.addView(
                    label("暂时无法读取榜单，请按右上方刷新重试", 17f, TvStyle.muted).apply {
                        setPadding(dp(16), dp(30), 0, 0)
                    }
                )
            }
            subtitle.text =
                if (state.snapshots[target] != null) "本次更新失败，保留上次榜单 · ${error.orEmpty()}"
                else "读取失败 · ${error.orEmpty()} · 按右上方刷新重试"
        }
    }

    private fun chooseTopic() {
        val snapshot = state.snapshots[state.board] ?: return
        val topics = snapshot.topics
        if (topics.isEmpty()) {
            tools.info("筛选题材", "本次榜单暂无可筛选的题材，仍可浏览全部作品或刷新榜单。", filterButton)
            return
        }
        val values = listOf("") + topics
        val labels =
            values.map {
                if (it.isEmpty()) "全部题材 · ${snapshot.items.size} 部"
                else "$it · ${snapshot.filtered(it).size} 部"
            }
        tools.chooseGrid(
            "${state.board.label}热播榜 · 选择题材",
            labels,
            values.indexOf(state.topic),
            filterButton,
        ) { i ->
            state.filter(values[i])
            render()
        }
    }

    private fun render() {
        val enterRows = browser?.grid?.hasFocus() == true
        browser?.close()
        body.removeAllViews()
        val snapshot = state.snapshots[state.board]
        filterButton.text = if (state.topic.isBlank()) "筛选题材" else "题材：${state.topic}"
        filterButton.isEnabled = snapshot != null
        val all = snapshot?.filtered(state.topic).orEmpty()
        subtitle.text = if (snapshot != null && state.isRefreshing(state.board)) "正在后台更新…" else ""
        if (all.isEmpty()) {
            if (enterRows) controls[state.board.ordinal].requestFocus()
            browser = null
            body.addView(
                label(
                    if (snapshot == null) "正在准备榜单，请稍候…" else "本榜暂无符合条件的作品，可切换题材",
                    17f,
                    TvStyle.muted,
                )
            )
            controls.forEach { it.nextFocusDownId = it.id }
            return
        }
        val saved = state.selectedId
        val list =
            ContinuousCatalogView(
                activity,
                6,
                controls[state.board.ordinal],
                { item, recycled ->
                    val card = recycled as? CatalogPosterCard ?: CatalogPosterCard(activity)
                    card.show(item, snapshot?.ranking?.positions?.get(item.id), progressLabel(item))
                    cover(card.image, item.cover)
                    card
                },
                { state.selectedId = it.id },
                {
                    state.selectedId = it.id
                    open(it)
                },
                { item, anchor ->
                    state.selectedId = item.id
                    more(item, anchor)
                },
                {},
            )
        browser = list
        body.addView(list, params(-1, 0).apply { weight = 1f })
        list.show(
            all,
            false,
            saved.takeIf { it.isNotBlank() }?.let { ContinuousCatalogView.Position(it, 0) },
        )
        controls.forEach { it.nextFocusDownId = list.grid.id }
        if (enterRows) list.enter()
    }
}
