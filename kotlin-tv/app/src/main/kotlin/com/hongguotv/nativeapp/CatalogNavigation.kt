// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.graphics.Typeface
import android.os.Handler
import android.view.KeyEvent
import android.view.View
import android.widget.TextView

internal class CatalogNavigation(
    private val main: Handler,
    private val nav: List<View>,
    private val current: () -> Int,
    private val active: () -> Boolean,
    private val switchTab: (Int) -> Unit,
) {
    fun bind(item: TextView, index: Int) {
        fun paint(focused: Boolean) {
            item.background = TvVisual.tab(item.context, focused, index == current())
            item.setTextColor(if (index == current()) TvStyle.accent else if (focused) TvStyle.text else TvStyle.muted)
            item.setTypeface(null, if (focused || index == current()) Typeface.BOLD else Typeface.NORMAL)
        }
        paint(false)
        val selectTab = Runnable {
            if (active() && nav.getOrNull(index) === item && item.hasFocus() && index != current())
                switchTab(index)
        }
        item.setOnFocusChangeListener { _, focused ->
            paint(focused)
            main.removeCallbacks(selectTab)
            // 只加载停留的栏目，逐项经过时仍立即显示焦点。
            if (focused && index != current()) main.postDelayed(selectTab, 150L)
        }
    }

    fun enter(event: KeyEvent, root: View): Boolean {
        // 快速移到目标栏目后立即按下，先切换再由新页面处理方向键。
        if (active() && event.action == KeyEvent.ACTION_DOWN &&
            event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
            val target = nav.indexOfFirst { it.hasFocus() }
            if (target >= 0 && target != current()) {
                switchTab(target)
                val entryId = nav.getOrNull(target)?.nextFocusDownId ?: View.NO_ID
                if (entryId != View.NO_ID && root.findViewById<View>(entryId)?.requestFocus() == true)
                    return true
            }
        }
        return false
    }

    fun restoreAfterRefresh(
        sourceButtons: List<View>,
        reservationFilters: List<View>,
        historyManage: () -> View?,
        rebuild: (Boolean) -> Unit,
    ) {
        val focusedTab = nav.indexOfFirst { it.hasFocus() }
        val focusSource = sourceButtons.indexOfFirst { it.hasFocus() }
        val focusFilter = reservationFilters.indexOfFirst { it.hasFocus() }
        val focusManage = historyManage()?.hasFocus() == true
        rebuild(focusedTab >= 0)
        if (focusedTab >= 0) nav.getOrNull(focusedTab)?.requestFocus()
        else if (focusSource >= 0) sourceButtons.getOrNull(focusSource)?.requestFocus()
        else if (focusFilter >= 0) reservationFilters.getOrNull(focusFilter)?.requestFocus()
        else if (focusManage) historyManage()?.requestFocus()
    }
}
