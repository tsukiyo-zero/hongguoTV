// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import com.hongguotv.core.RecoveryBudget
import org.junit.Assert.*
import org.junit.Test

class RecoveryPolicyTest {
    @Test fun deadlineSlowPhaseAndExhaustion() {
        val budget = RecoveryBudget()
        assertEquals(1L, RecoveryPolicy.delayMs(budget, false, 100, 99))
        assertNull(RecoveryPolicy.delayMs(budget, false, 100, 100))
        repeat(3) { budget.consume() }
        assertNull(RecoveryPolicy.delayMs(budget, false, 100, 1))
        assertEquals(budget.delayMillis, RecoveryPolicy.delayMs(budget, true, 100, 101))
        repeat(budget.total) { budget.consume() }
        assertNull(RecoveryPolicy.delayMs(budget, true, 100, 101))
    }
}
