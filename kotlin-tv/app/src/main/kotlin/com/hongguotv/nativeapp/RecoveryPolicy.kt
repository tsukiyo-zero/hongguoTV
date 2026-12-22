// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import com.hongguotv.core.RecoveryBudget

/** 快速恢复受本集准备截止时间约束，用户选择继续等待后只受次数限制。 */
internal object RecoveryPolicy {
    const val PREPARATION_MS = 20_000L

    fun remainingMs(extended: Boolean, deadline: Long, now: Long) =
        if (extended) PREPARATION_MS else deadline - now

    fun delayMs(budget: RecoveryBudget, extended: Boolean, deadline: Long, now: Long): Long? {
        val delay = budget.delayMillis ?: return null
        if (extended) return delay
        val left = remainingMs(false, deadline, now)
        if (budget.slow || left <= 0) return null
        return minOf(delay, left)
    }
}
