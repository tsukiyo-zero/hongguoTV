// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.*

// 触摸按下时先定位，避免系统用第一次点击仅获取焦点。点击仍由控件处理。
@android.annotation.SuppressLint("ClickableViewAccessibility")
internal fun View.focusOnPress() {
    isFocusableInTouchMode = true
    setOnTouchListener { view, event ->
        if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN) view.requestFocus()
        false
    }
}

internal data class CastTile(val title: String, val image: String, val subtitle: String, val current: Boolean = false)

/** 只创建当前屏的卡片。左右跨屏时先建立新焦点，再移除旧行。 */
@android.annotation.SuppressLint("ViewConstructor") // 仅由详情页动态创建，不从布局文件加载。
internal class CastStrip(
    context: Context,
    private val items: List<CastTile>,
    private val upper: List<View>,
    private val posters: Boolean,
    private val load: (ImageView, String) -> Unit,
    initial: Int,
    private val select: (Int) -> Unit,
    private val open: (Int) -> Unit,
) : LinearLayout(context) {
    private val columns = if (resources.configuration.screenWidthDp < 800) 4 else 6
    private val hint = label("", 13f)
    private lateinit var active: View
    var position = initial.coerceIn(items.indices)
        private set
    private fun dp(value: Int) = (resources.displayMetrics.density * value).toInt()

    private fun label(value: String, size: Float) = TextView(context).apply {
        text = value
        textSize = size
        setTextColor(TvStyle.text)
        gravity = Gravity.CENTER
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    init {
        orientation = VERTICAL
        addView(hint, LayoutParams(-1, dp(26)))
        render(position, false)
    }

    var onLeave: (() -> Unit)? = null
    var scrollReader: ((Int) -> Boolean)? = null

    fun focusCurrent() = active.requestFocus()

    private fun render(index: Int, focus: Boolean) {
        val old = getChildAt(1)
        val start = index / columns * columns
        val line = LinearLayout(context)
        addView(line, LayoutParams(-1, -2))
        val end = minOf(items.size, start + columns)
        val cards = (start until end).map { i ->
            val item = items[i]
            val card = LinearLayout(context).apply {
                orientation = VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                id = View.generateViewId()
                isFocusable = true
                focusOnPress()
                setPadding(dp(6), dp(6), dp(6), dp(6))
                background = TvStyle.card(context, false)
                nextFocusDownId = id
                nextFocusUpId = upper.first { it.isSelected || upper.size == 1 }.id
                setOnClickListener {
                    requestFocus()
                    open(i)
                }
                setOnFocusChangeListener { view, focused ->
                    view.background = TvStyle.card(context, focused)
                    if (focused) {
                        position = i
                        active = view
                        upper.forEach { it.nextFocusDownId = view.id }
                        select(i)
                    } else onLeave?.invoke()
                }
                setOnKeyListener { _, code, event ->
                    if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                    when {
                        code == KeyEvent.KEYCODE_DPAD_UP -> return@setOnKeyListener scrollReader?.invoke(-1) == true
                        code == KeyEvent.KEYCODE_DPAD_DOWN -> return@setOnKeyListener scrollReader?.invoke(1) == true
                        code == KeyEvent.KEYCODE_DPAD_LEFT && i == start && i > 0 -> render(i - 1, true)
                        code == KeyEvent.KEYCODE_DPAD_RIGHT && i == end - 1 && end < items.size -> render(end, true)
                        else -> return@setOnKeyListener false
                    }
                    true
                }
            }
            line.addView(card, LayoutParams(0, -2, 1f).apply { marginEnd = dp(6) })
            val image = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
            if (!posters) image.setBackgroundResource(R.drawable.cast_avatar)
            val size = if (columns == 4) 76 else 94
            card.addView(image, LayoutParams(dp(size), dp(if (posters) size * 10 / 7 else size)))
            card.addView(label(item.title, 15f), LayoutParams(-1, dp(25)))
            card.addView(label(item.subtitle, 12f).apply { setTextColor(if (item.current) TvStyle.accent else TvStyle.muted) }, LayoutParams(-1, dp(21)))
            if (item.image.isNotEmpty()) load(image, item.image)
            card
        }
        repeat(columns - cards.size) { line.addView(Space(context), LayoutParams(0, 1, 1f)) }
        cards.forEachIndexed { i, card ->
            card.nextFocusLeftId = cards.getOrNull(i - 1)?.id ?: card.id
            card.nextFocusRightId = cards.getOrNull(i + 1)?.id ?: card.id
        }
        active = cards[index - start]
        upper.forEach { it.nextFocusDownId = active.id }
        hint.text = context.getString(R.string.cast_range, start + 1, end, items.size)
        if (focus) active.requestFocus()
        if (old != null) removeView(old)
    }
}
