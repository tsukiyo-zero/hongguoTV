// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors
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
class PageWorkTest {
    @Test fun deferredResultsAreConsumedOrReleasedOnlyOnce() {
        val io = Executors.newSingleThreadExecutor()
        var active = false
        var generation = 0
        val main = Looper.getMainLooper()
        val work = PageWork(io, Handler(main), { active }, { false }, { generation })
        val events = mutableListOf<String>()
        fun submit() {
            work.start({ java.io.Closeable { events.add("closed") } }, { events.add("shown") }, { throw it })
            checkNotNull(work.workJob).get(5, TimeUnit.SECONDS)
            shadowOf(main).idle()
        }
        try {
            submit()
            assertTrue(events.isEmpty())
            generation++
            active = true
            work.resume()
            active = false
            submit()
            work.cancel()
            submit()
            active = true
            work.resume()
            work.resume()
            assertEquals(listOf("closed", "closed", "shown"), events)
        } finally {
            work.cancel()
            io.shutdownNow()
        }
    }
}
