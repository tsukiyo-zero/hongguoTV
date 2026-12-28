// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.hongguotv.core.RelatedWork
import com.hongguotv.core.Series
import com.hongguotv.core.SeriesFinale

/** 从其他剧的详情返回时只恢复文本和焦点，不重新请求已经看完的视频。 */
internal data class FinaleVisit(
    val options: SeriesFinale,
    val suggestion: Int?,
    val direct: Boolean,
    val action: Int = 1,
)

// 仅由播放器按需创建，依赖本次播放的剧集信息和操作，不从 XML 加载。
@SuppressLint("ViewConstructor")
internal class FinalePanel(
    context: Context,
    private val current: Series,
    private val seasonStatus: String,
    private val replay: () -> Unit,
    private val episodes: (View) -> Unit,
    private val upcoming: (RelatedWork, View) -> Unit,
    private val open: (Series, SeriesFinale, Int?) -> Unit,
) : LinearLayout(context) {
    private fun dp(n: Int) = (resources.displayMetrics.density * n).toInt()

    private fun label(size: Float, color: Int) = TextView(context).apply {
        textSize = size
        setTextColor(color)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        includeFontPadding = false
    }

    private val caption = label(14f, TvVisual.focusedValue)
    private val title = label(24f, TvStyle.text)
    private val hint = label(15f, TvVisual.primary)
    private val actions = LinearLayout(context)
    private val suggestions = LinearLayout(context)
    private var options = SeriesFinale()
    private val restart = action("重播本集") { replay() }
    private val next = action("下一季详情") { anchor ->
        options.next?.let { if (it.upcoming) upcoming(it, anchor) else open(it.series, options, null) }
    }
    private val choose = action("选集", episodes)
    private val more = action("看看其他剧") { showSuggestions(0) }

    init {
        orientation = VERTICAL
        val side = (resources.displayMetrics.widthPixels * .05f).toInt()
        setPadding(side, dp(60), side, dp(28))
        background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Color.TRANSPARENT, Color.argb(225, 11, 15, 23), Color.rgb(11, 15, 23)))
        addView(caption)
        title.setTypeface(null, Typeface.BOLD)
        title.setPadding(0, dp(6), 0, dp(6))
        addView(title)
        hint.setPadding(0, 0, 0, dp(15))
        addView(hint)
        addView(actions)
        addView(suggestions)
        suggestions.visibility = GONE
        bind(SeriesFinale())
    }

    private fun button(value: String, click: (View) -> Unit) = label(16f, TvStyle.text).apply {
        id = View.generateViewId()
        isFocusable = true
        isFocusableInTouchMode = true
        text = value
        gravity = Gravity.CENTER
        minHeight = dp(46)
        setPadding(dp(9), dp(6), dp(9), dp(6))
        background = TvStyle.card(context, false)
        setOnFocusChangeListener { view, focused -> view.background = TvStyle.card(context, focused) }
        setOnClickListener { click(it) }
    }

    private fun action(value: String, click: (View) -> Unit) = button(value, click).also {
        actions.addView(it, LayoutParams(0, -2, 1f).apply { rightMargin = dp(9) })
    }

    private fun link(views: List<View>) {
        views.forEachIndexed { i, view ->
            view.nextFocusLeftId = views.getOrNull(i - 1)?.id ?: view.id
            view.nextFocusRightId = views.getOrNull(i + 1)?.id ?: view.id
            view.nextFocusUpId = view.id
            view.nextFocusDownId = view.id
        }
    }

    // 网络返回时只补充可用按钮，保留用户已经移动到的焦点和选集弹层锚点。
    fun bind(result: SeriesFinale) {
        options = result
        next.visibility = if (result.next == null) GONE else VISIBLE
        next.text = if (result.next?.upcoming == true) "查看下一季" else "下一季详情"
        more.visibility = if (result.suggestions.isEmpty()) GONE else VISIBLE
        val visible = listOf(restart, next, choose, more).filter { it.visibility == VISIBLE }
        link(visible)
        actions.layoutParams = actions.layoutParams.apply {
            width = minOf((resources.displayMetrics.widthPixels * .9f).toInt(), dp(140) * visible.size)
        }
        describe()
    }

    private fun describe() {
        caption.text = listOf("末集已播完", seasonStatus).filter { it.isNotBlank() }.joinToString("  ·  ")
        title.text = current.title
        val season = options.next
        hint.text = when {
            season == null -> "可重播本集或重新选集"
            season.upcoming -> "下一季待上线  ·  ${season.series.title}"
            else -> "下一季已上线  ·  ${season.series.title}"
        }
    }

    fun focusStart() { restart.requestFocus() }

    fun snapshot(direct: Boolean) = FinaleVisit(
        options,
        if (suggestions.visibility == VISIBLE) suggestions.indexOfChild(suggestions.focusedChild).coerceAtLeast(0) else null,
        direct,
        actions.indexOfChild(actions.focusedChild).coerceAtLeast(0),
    )

    fun restore(visit: FinaleVisit) {
        bind(visit.options)
        if (visit.suggestion != null) showSuggestions(visit.suggestion)
        else actions.getChildAt(visit.action).requestFocus()
    }

    private fun showSuggestions(index: Int) {
        caption.text = current.title
        title.text = "看看其他剧"
        hint.text = "确认查看详情  ·  返回片尾"
        actions.visibility = GONE
        suggestions.visibility = VISIBLE
        suggestions.removeAllViews()
        val cards = options.suggestions.mapIndexed { i, series ->
            button(series.title) { open(series, options, i) }.apply {
                maxLines = 2
                minLines = 2
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(11), dp(16), dp(11))
                suggestions.addView(this, LayoutParams(0, -2, 1f).apply { rightMargin = dp(10) })
            }
        }
        link(cards)
        cards.getOrNull(index)?.requestFocus()
    }

    fun back(): Boolean {
        if (suggestions.visibility != VISIBLE) return false
        suggestions.visibility = GONE
        actions.visibility = VISIBLE
        describe()
        more.requestFocus()
        return true
    }
}
