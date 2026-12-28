// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.os.Handler
import android.view.KeyEvent

/** 按下只记起点，短按松手走固定步长，长按只提交最后显示的位置。 */
internal class SeekGesture(
    private val main: Handler,
    private val moved: (Long, Boolean) -> Unit,
    private val finished: (Long?, Boolean) -> Unit,
    private val currentPosition: () -> Long? = { null },
) {
    var target: Long? = null
        private set
    var held = false
        private set
    private var key = 0
    private var suppressedKey = 0
    private var started = 0L
    private var minimum = 0L
    private var limit = 0L
    private var step = 0L
    private var continuing = false
    private var origin = 0L
    private val watchdog = Runnable { cancel() }
    private val advance = object : Runnable {
        private var elapsed = 0
        override fun run() {
            if (target == null) return
            if (!held) {
                held = true
                elapsed = 0
                if (!continuing) origin = (currentPosition() ?: origin).coerceIn(minimum, limit)
                target = origin
                moved(origin, true)
            } else {
                elapsed += 300
                move(when {
                    elapsed < 1500 -> 1000L
                    elapsed < 3000 -> 2000L
                    else -> 4000L
                })
            }
            if (target != null) main.postDelayed(this, 300)
        }
    }

    fun begin(event: KeyEvent, base: Long, duration: Long, seconds: Int, offset: Long = 0, accumulating: Boolean = false) {
        continuing = accumulating
        key = event.keyCode
        started = event.eventTime
        minimum = offset
        limit = (duration - 500).coerceAtLeast(minimum)
        origin = base
        target = base
        step = SeekSteps.millis(seconds, 0)
        main.postDelayed(advance, 400)
        main.postDelayed(watchdog, 1200)
    }

    private fun move(amount: Long) {
        val delta = if (key == KeyEvent.KEYCODE_DPAD_RIGHT) amount else -amount
        val before = target ?: return
        val next = (before + delta).coerceIn(minimum, limit)
        target = next
        if (!held || next != before) moved(next, held)
    }

    fun dispatch(event: KeyEvent): Boolean {
        val down = event.action == KeyEvent.ACTION_DOWN
        if (suppressedKey != 0 && event.keyCode == suppressedKey) {
            if (down && event.repeatCount > 0) return true
            suppressedKey = 0
            if (!down) return true
        }
        if (target == null) return false
        if (event.keyCode != key) {
            if (down) cancel()
            return false
        }
        if (event.isCanceled) cancel()
        else if (down) {
            // 系统连发只用于确认按键仍按住，避免不同遥控器的重复频率改变拖动速度。
            main.removeCallbacks(watchdog)
            main.postDelayed(watchdog, 1200)
        } else if (event.action == KeyEvent.ACTION_UP) {
            if (!held && event.eventTime - started < 400) move(step)
            finish(target?.takeIf { continuing || it != origin })
        }
        return true
    }

    fun cancel() {
        if (target == null) return
        suppressedKey = key
        finish(null)
    }

    private fun finish(position: Long?) {
        main.removeCallbacks(watchdog)
        main.removeCallbacks(advance)
        target = null
        val tap = !held && position != null
        held = false
        finished(position, tap)
    }
}

// 仅在用户定位前暂时隐藏转圈，连续定位不延长已经开始的等待。
internal class SeekBufferIndicator(
    private val handler: android.os.Handler,
    private val suppress: (Boolean) -> Unit,
) {
    private var delayed = false
    private val restore = Runnable { reset() }

    fun begin() {
        if (delayed) return
        delayed = true
        suppress(true)
        handler.postDelayed(restore, 250)
    }

    fun reset() {
        if (!delayed) return
        delayed = false
        handler.removeCallbacks(restore)
        suppress(false)
    }
}
