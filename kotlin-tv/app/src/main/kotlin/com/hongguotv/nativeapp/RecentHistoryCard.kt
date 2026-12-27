// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 仅展示当前历史来源的记录，播放和管理由历史列表统一处理。 */
internal class RecentHistoryCard(
    context: Context,
    hint: ViewingHint,
    duration: Long,
    load: (ImageView, String) -> Unit,
) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).toInt().coerceAtLeast(1)

    init {
        val compact = resources.displayMetrics.heightPixels / density < 500
        val height = dp(if (compact) 82 else 108)
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(7), dp(6), dp(9), dp(6))
        minimumHeight = height
        background = DetailVisual.backdrop(TvStyle.raised).apply { cornerRadius = dp(10).toFloat() }
        val cover = hint.series.cover
        val image = DetailPoster(context, cover) { tone ->
            background = DetailVisual.backdrop(tone).apply { cornerRadius = dp(10).toFloat() }
        }.apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = TvStyle.shape(context, TvStyle.surface, radius = 5)
            clipToOutline = true
        }
        val h = height - paddingTop - paddingBottom
        addView(image, LayoutParams((h * TvStyle.POSTER_ASPECT).toInt(), h))
        val info = LinearLayout(context).apply { orientation = VERTICAL }
        addView(info, LayoutParams(0, -2, 1f).apply { leftMargin = dp(9) })
        fun line(value: String, size: Int, color: Int, lines: Int = 1) =
            TextView(context).apply {
                text = value
                textSize = size.toFloat()
                includeFontPadding = false
                maxLines = lines
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(color)
                info.addView(this, LayoutParams(-1, -2))
            }
        line(hint.series.title, if (compact) 14 else 16, TvStyle.text, if (compact) 1 else 2)
            .setTypeface(null, Typeface.BOLD)
        val seconds = hint.position / 1000
        val state = if (hint.finished) hint.badge else "第 ${hint.index + 1} 集  ·  %02d:%02d".format(seconds / 60, seconds % 60)
        line(state, if (compact) 12 else 13, TvStyle.text).setPadding(0, dp(4), 0, 0)
        val date = if (hint.updatedAt > 0)
            SimpleDateFormat("MM月dd日 HH:mm", Locale.CHINA).format(Date(hint.updatedAt)) else ""
        if (date.isNotEmpty()) line(date, 11, 0xffc5cfdb.toInt()).setPadding(0, dp(2), 0, 0)
        if (duration > 0) {
            val track = LinearLayout(context).apply {
                setBackgroundColor(0x55ffffff)
                weightSum = 1f
                val fraction = (hint.position.toFloat() / duration).coerceIn(0f, 1f)
                addView(View(context).apply { setBackgroundColor(TvStyle.accent) }, LayoutParams(0, -1, fraction))
            }
            info.addView(track, LayoutParams(-1, dp(3)).apply { topMargin = dp(5) })
        }
        contentDescription = listOf(hint.series.title, state, date).joinToString("，")
        load(image, cover)
    }
}
