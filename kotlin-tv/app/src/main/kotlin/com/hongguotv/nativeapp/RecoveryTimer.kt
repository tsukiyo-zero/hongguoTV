// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.os.Handler
import android.os.SystemClock

/** 主线程独占计时器，倒计时只更新文案，重试由独立回调触发。 */
internal class RecoveryTimer(
    private val handler: Handler,
    private val tick: (Long) -> Unit,
    private val retry: () -> Unit,
) {
    var pending = false
        private set
    private var deadline = 0L
    private val fire = Runnable {
        cancel()
        retry()
    }
    private val countdown = object : Runnable {
        override fun run() {
            val remaining = deadline - SystemClock.uptimeMillis()
            if (!pending || remaining <= 0) return
            handler.postDelayed(this, 1000)
            tick(remaining)
        }
    }

    fun schedule(delay: Long) {
        cancel()
        pending = true
        deadline = SystemClock.uptimeMillis() + delay
        handler.postDelayed(fire, delay)
        handler.postDelayed(countdown, 1000)
        tick(delay)
    }

    fun cancel() {
        handler.removeCallbacks(fire)
        handler.removeCallbacks(countdown)
        pending = false
    }
}
