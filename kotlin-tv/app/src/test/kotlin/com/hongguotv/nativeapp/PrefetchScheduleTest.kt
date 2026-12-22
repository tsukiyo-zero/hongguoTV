// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import com.hongguotv.nativeapp.PrefetchSchedule.Attempt
import org.junit.Assert.*
import org.junit.Test

class PrefetchScheduleTest {
    @Test fun directAndRelayLimitsAreIndependent() {
        val plan = PrefetchSchedule()
        fun next(now: Long) = plan.next("id", now) { true }
        assertEquals(Attempt.DIRECT, next(0))
        plan.record(Attempt.DIRECT, 0)
        assertNull(next(4999))
        assertNull(plan.next("id", 5000) { false })
        assertEquals(Attempt.FINAL, next(5000))
        plan.record(Attempt.FINAL, 5000)
        assertNull(next(10000))
        plan.fallback("id", 10000)
        assertNull(next(19999))
        for (time in listOf(20000L, 30000L)) {
            assertEquals(Attempt.RELAY, next(time))
            plan.record(Attempt.RELAY, time)
        }
        assertNull(next(40000))
    }
}
