// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.os.Handler
import android.os.Looper
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23, 26])
@LooperMode(LooperMode.Mode.PAUSED)
class RecoveryTimerTest {
    @Test fun reschedulingAndCancellationRemoveOldCallbacks() {
        val ticks = mutableListOf<Long>()
        var retries = 0
        val loop = Looper.getMainLooper()
        val timer = RecoveryTimer(Handler(loop), { ticks.add(it) }) { retries++ }
        timer.schedule(500)
        timer.schedule(2000)
        shadowOf(loop).idleFor(2, TimeUnit.SECONDS)
        assertEquals(listOf(500L, 2000L, 1000L), ticks)
        assertEquals(1, retries)
        assertFalse(timer.pending)
        timer.schedule(1500)
        timer.cancel()
        shadowOf(loop).idleFor(2, TimeUnit.SECONDS)
        assertEquals(4, ticks.size)
        assertEquals(1, retries)
    }
}
