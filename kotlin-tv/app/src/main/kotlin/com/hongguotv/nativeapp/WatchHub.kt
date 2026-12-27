// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.hongguotv.core.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal data class WatchEntry(val hint: ViewingHint, val total: Int, val duration: Long) {
    val id get() = hint.series.id
    val fraction get() = if (duration > 0) (hint.position.toFloat() / duration).coerceIn(0f, 1f) else null

    companion object {
        fun merge(local: List<BackupProgress>, cloud: List<CloudProgress>, watched: (String) -> Boolean): List<WatchEntry> {
            val entries = linkedMapOf<String, WatchEntry>()
            fun put(entry: WatchEntry) {
                val previous = entries[entry.id]
                if (previous == null || entry.hint.updatedAt > previous.hint.updatedAt) entries[entry.id] = entry
            }
            local.forEach { put(WatchEntry(ViewingHint.local(it, false), EpisodeSummary.total(it.series.badge), it.duration)) }
            cloud.forEach {
                put(WatchEntry(ViewingHint.cloud(it), maxOf(it.episodeCount, EpisodeSummary.total(it.series.badge)), it.duration))
            }
            return entries.values.filterNot { it.hint.finished || watched(it.id) }.sortedByDescending { it.hint.updatedAt }
        }
    }
}

/** 只创建当前一排海报，翻页时复用控件，避免长历史列表集中加载图片。 */
internal class WatchHub(
    context: Context,
    private val entries: List<WatchEntry>,
    selectedId: String,
    private val load: (ImageView, String) -> Unit,
    private val select: (String) -> Unit,
    private val open: (Series, Boolean) -> Unit,
) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private fun dp(n: Int) = (n * density).toInt()
    private val compact = resources.displayMetrics.heightPixels / density < 500
    private val count = if (compact) 6 else 7
    private var index = entries.indexOfFirst { it.id == selectedId }.coerceAtLeast(0)
    private val date = SimpleDateFormat("MM月dd日 HH:mm", Locale.CHINA)
    private fun label(size: Int, color: Int = TvStyle.text) = TextView(context).apply {
        textSize = size.toFloat()
        setTextColor(color)
        includeFontPadding = false
        setSingleLine()
        ellipsize = TextUtils.TruncateAt.END
    }
    private fun row() = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    private val hero = row()
    private val title = label(if (compact) 21 else 28).apply { setTypeface(null, Typeface.BOLD) }
    private val meta = label(if (compact) 12 else 15, TvStyle.muted)
    private val bar = View(context).apply { setBackgroundColor(TvStyle.accent) }
    private val progress = row().apply {
        weightSum = 1f
        setBackgroundColor(TvStyle.outline)
        addView(bar, LayoutParams(0, -1))
    }
    private val heading = label(16)
    private val counter = label(13, TvStyle.muted)
    private val strip = row()
    private val cards = mutableListOf<LinearLayout>()
    private val play = action("继续观看", true)
    private val details = action("剧集详情", false)
    private var poster: ImageView? = null

    private fun action(name: String, resume: Boolean) = label(15).apply {
        id = View.generateViewId()
        text = name
        gravity = Gravity.CENTER
        isFocusableInTouchMode = true
        background = TvStyle.card(context, false)
        setOnFocusChangeListener { v, focused ->
            v.background = TvStyle.card(context, focused)
            setTextColor(if (focused) TvStyle.accent else TvStyle.text)
        }
        setOnClickListener { open(entries[index].hint.series, resume) }
    }

    init {
        orientation = VERTICAL
        val info = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            addView(title, LayoutParams(-1, -2))
            addView(meta, LayoutParams(-1, -2).apply { topMargin = dp(if (compact) 3 else 6) })
            addView(progress, LayoutParams(-1, dp(3)).apply { topMargin = dp(if (compact) 3 else 9) })
            addView(row().apply {
                addView(play, LayoutParams(dp(116), dp(if (compact) 34 else 40)))
                addView(details, LayoutParams(dp(116), dp(if (compact) 34 else 40)).apply { leftMargin = dp(10) })
            }, LayoutParams(-1, -2).apply { topMargin = dp(if (compact) 3 else 12) })
        }
        hero.setPadding(dp(22), dp(6), dp(20), dp(6))
        hero.addView(info, LayoutParams(0, -1, 1f).apply { rightMargin = dp(36) })
        addView(hero, LayoutParams(-1, 0, if (compact) 1.25f else 1.1f))
        addView(row().apply {
            addView(heading, LayoutParams(0, -2, 1f))
            addView(counter)
        }, LayoutParams(-1, dp(if (compact) 30 else 40)))
        addView(strip, LayoutParams(-1, 0, 1f))
        repeat(minOf(count, entries.size)) { slot ->
            val card = LinearLayout(context).apply {
                orientation = VERTICAL
                id = View.generateViewId()
                isFocusableInTouchMode = true
                setPadding(dp(4), dp(4), dp(4), dp(4))
                addView(ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP }, LayoutParams(-1, 0, 1f))
                addView(label(13).apply { setPadding(0, dp(3), 0, 0) }, LayoutParams(-1, -2))
                addView(label(12, TvStyle.muted), LayoutParams(-1, -2))
                nextFocusUpId = play.id
                setOnFocusChangeListener { _, focused ->
                    if (focused) show(index / count * count + slot)
                    background = TvStyle.card(context, focused, slot == index % count)
                }
                setOnClickListener { open(entries[index / count * count + slot].hint.series, true) }
                setOnKeyListener { _, code, event ->
                    if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                    val next = when (code) {
                        KeyEvent.KEYCODE_DPAD_LEFT -> index - 1
                        KeyEvent.KEYCODE_DPAD_RIGHT -> index + 1
                        else -> return@setOnKeyListener false
                    }
                    if (next in entries.indices) {
                        show(next)
                        cards[next % count].requestFocus()
                    }
                    true
                }
            }
            cards.add(card)
            strip.addView(card, LayoutParams(0, -1, 1f).apply { marginEnd = dp(6) })
        }
        strip.weightSum = count.toFloat()
        show(index, true)
    }

    private fun show(next: Int, initial: Boolean = false) {
        if (!initial && next == index) return
        val reload = initial || next / count != index / count
        index = next
        val entry = entries[next]
        select(entry.id)
        val hint = entry.hint
        title.text = hint.series.title
        val total = if (entry.total > 0) " / 共 ${entry.total} 集" else ""
        val time = if (hint.updatedAt > 0) "     " + date.format(Date(hint.updatedAt)) else ""
        val seconds = hint.position / 1000
        meta.text = "第 ${hint.index + 1} 集$total    ·    %02d:%02d".format(seconds / 60, seconds % 60) + time
        progress.visibility = if (entry.fraction == null) INVISIBLE else VISIBLE
        bar.layoutParams = LayoutParams(0, -1, entry.fraction ?: 0f)
        poster?.let { hero.removeView(it) }
        hero.background = DetailVisual.backdrop(TvStyle.raised).apply { cornerRadius = dp(14).toFloat() }
        val cover = hint.series.cover
        poster = DetailPoster(context, cover) { tone ->
            if (entries[index].id == entry.id)
                hero.background = DetailVisual.backdrop(tone).apply { cornerRadius = dp(14).toFloat() }
        }.apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            hero.addView(this, LayoutParams(dp(if (compact) 94 else 134), -1))
            load(this, cover)
        }
        heading.text = "正在追看  ·  ${entries.size} 部"
        counter.text = "‹   ${next + 1} / ${entries.size}   ›"
        play.nextFocusDownId = cards[next % count].id
        details.nextFocusDownId = play.nextFocusDownId
        cards.forEachIndexed { slot, card ->
            val item = entries.getOrNull(next / count * count + slot)
            card.visibility = if (item == null) INVISIBLE else VISIBLE
            card.background = TvStyle.card(context, card.hasFocus(), slot == next % count)
            if (reload && item != null) {
                val image = card.getChildAt(0) as ImageView
                image.setImageDrawable(null)
                load(image, item.hint.series.cover)
                (card.getChildAt(1) as TextView).text = item.hint.series.title
                (card.getChildAt(2) as TextView).text = item.hint.badge
                image.foreground = item.fraction?.let { DetailProgressLine(it, dp(3)) }
            }
        }
    }

    fun enter(upper: View, sources: List<View>, nav: View, focusNav: Boolean, restoreCard: Boolean) {
        play.nextFocusUpId = upper.id
        details.nextFocusUpId = upper.id
        sources.forEach { it.nextFocusDownId = play.id }
        when {
            focusNav -> nav
            restoreCard -> cards[index % count]
            else -> play
        }.requestFocus()
    }
}
