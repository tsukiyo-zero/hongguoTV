// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.graphics.Color
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.MotionEvent
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** 用一个遥控焦点承载简介，展开后只滚动正文，避免长文本挤走整个操作区。 */
internal class DetailSynopsis(context: Context, description: String) : LinearLayout(context) {
    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private var expanded = false
    private var measuredTextWidth = -1
    private val body = TextView(context).apply {
        text = description
        textSize = 14f
        includeFontPadding = false
        setTextColor(Color.rgb(202, 210, 222))
        setLineSpacing(dp(3).toFloat(), 1f)
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }
    private val reader = object : ScrollView(context) {
        override fun onTouchEvent(event: MotionEvent): Boolean =
            expanded && super.onTouchEvent(event)

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val limit = minOf(body.lineHeight * 9, resources.displayMetrics.heightPixels / 3)
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST))
        }
    }.apply {
        isFocusable = false
        addView(body, android.widget.FrameLayout.LayoutParams(-1, -2))
    }
    private val hint = TextView(context).apply {
        textSize = 12f
        setTextColor(TvStyle.accent)
        gravity = Gravity.END
        text = "展开简介 ﹀"
        visibility = GONE
    }

    init {
        id = View.generateViewId()
        orientation = VERTICAL
        descendantFocusability = FOCUS_BLOCK_DESCENDANTS
        setPadding(dp(6), dp(4), dp(6), dp(4))
        addView(reader, LayoutParams(-1, -2))
        addView(hint, LayoutParams(-1, -2))
        setOnFocusChangeListener { _, focused ->
            background = if (focused) TvStyle.card(context, true) else null
        }
        setOnClickListener {
            if (expanded) collapse() else if (isFocusable) {
                requestFocus()
                expanded = true
                body.ellipsize = null
                body.maxLines = Int.MAX_VALUE
                hint.text = "收起简介 ︿"
                addOnLayoutChangeListener(object : OnLayoutChangeListener {
                    override fun onLayoutChange(v: View, l: Int, t: Int, r: Int, b: Int,
                        oldL: Int, oldT: Int, oldR: Int, oldB: Int) {
                        removeOnLayoutChangeListener(this)
                        if (!expanded || !hasFocus()) return
                        if (reader.canScrollVertically(1)) hint.text = "上下翻阅   ·   确认收起"
                        post {
                            if (expanded && hasFocus())
                                requestRectangleOnScreen(android.graphics.Rect(0, 0, width, height), true)
                        }
                    }
                })
            }
        }
        isFocusable = false
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        if (expanded) return
        val width = body.measuredWidth
        if (width <= 0 || width == measuredTextWidth) return
        measuredTextWidth = width
        // 截断后的布局可能丢失换行之后的文字，仅在宽度变化时额外测到第三行。
        val overflow = android.text.StaticLayout.Builder
            .obtain(body.text, 0, body.length(), body.paint, width)
            .setMaxLines(3)
            .build().lineCount > 2
        isFocusableInTouchMode = overflow
        isFocusable = overflow
        isClickable = overflow
        val target = if (overflow) VISIBLE else GONE
        if (hint.visibility != target) {
            hint.visibility = target
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }

    fun collapse(): Boolean {
        if (!expanded) return false
        expanded = false
        reader.scrollTo(0, 0)
        body.maxLines = 2
        body.ellipsize = TextUtils.TruncateAt.END
        hint.text = "展开简介 ﹀"
        requestFocus()
        return true
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (expanded && (keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN)) {
            val direction = if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) 1 else -1
            if (reader.canScrollVertically(direction)) {
                val lines = (reader.height / body.lineHeight - 1).coerceAtLeast(1)
                reader.scrollBy(0, direction * lines * body.lineHeight)
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }
}
