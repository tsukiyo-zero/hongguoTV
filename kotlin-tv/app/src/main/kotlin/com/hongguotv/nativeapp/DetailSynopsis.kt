// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.text.StaticLayout
import android.text.TextUtils
import android.view.KeyEvent
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.OneShotPreDrawListener

/** 正文不参与焦点导航，展开、翻页和收起都在第一排的简介按钮上完成。 */
internal class DetailSynopsis(context: Context, description: String) : ScrollView(context) {
    private var expanded = false
    private var measuredTextWidth = -1
    private lateinit var toggle: TextView
    private val body = TextView(context).apply {
        text = description
        textSize = 14f
        includeFontPadding = false
        setTextColor(Color.rgb(202, 210, 222))
        setLineSpacing(3 * resources.displayMetrics.density, 1f)
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }

    init {
        isFocusable = false
        descendantFocusability = FOCUS_BLOCK_DESCENDANTS
        addView(body, LayoutParams(-1, -2))
    }

    fun bind(button: TextView) {
        toggle = button
        button.setOnClickListener {
            if (!collapse()) {
                expanded = true
                body.ellipsize = null
                body.maxLines = Int.MAX_VALUE
                button.text = "收起简介"
                button.requestFocus()
            }
        }
        button.setOnKeyListener { _, key, event ->
            if (!expanded || event.action != KeyEvent.ACTION_DOWN ||
                (key != KeyEvent.KEYCODE_DPAD_UP && key != KeyEvent.KEYCODE_DPAD_DOWN)
            ) return@setOnKeyListener false
            val direction = if (key == KeyEvent.KEYCODE_DPAD_DOWN) 1 else -1
            if (!canScrollVertically(direction)) return@setOnKeyListener false
            val lines = (height / body.lineHeight - 1).coerceAtLeast(1)
            scrollBy(0, direction * lines * body.lineHeight)
            true
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val limit = minOf(body.lineHeight * 9, resources.displayMetrics.heightPixels / 3)
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST))
        val width = body.measuredWidth
        if (expanded || width <= 0 || width == measuredTextWidth) return
        measuredTextWidth = width
        val overflow = StaticLayout.Builder.obtain(body.text, 0, body.length(), body.paint, width)
            .setMaxLines(3).build().lineCount > 2
        toggle.visibility = if (overflow) VISIBLE else GONE
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        if (changed && toggle.hasFocus()) post {
            if (toggle.hasFocus()) toggle.requestRectangleOnScreen(Rect(0, 0, toggle.width, toggle.height), true)
        }
    }

    private fun collapse(): Boolean {
        if (!expanded) return false
        expanded = false
        scrollTo(0, 0)
        body.maxLines = 2
        body.ellipsize = TextUtils.TruncateAt.END
        toggle.text = "完整简介"
        toggle.requestFocus()
        // 正文缩短后外层滚动容器可能重新分配焦点，等布局完成再定位按钮。
        if (toggle.isAttachedToWindow) {
            OneShotPreDrawListener.add(toggle) {
                if (!expanded && toggle.isShown) {
                    toggle.requestFocus()
                    toggle.requestRectangleOnScreen(Rect(0, 0, toggle.width, toggle.height), true)
                }
            }
        }
        return true
    }
}
