// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import org.junit.Assert.*
import org.junit.Test

class PositionCacheTest {
    @Test fun replacementDoesNotEvictAnotherPage() {
        val positions = PositionCache<Int>()
        repeat(20) { positions[it.toString()] = it }
        positions["2"] = 99
        assertEquals(20, positions.size)
        positions["20"] = 20
        assertNull(positions["0"])
        assertEquals(99, positions["2"])
        assertEquals(20, positions.size)
    }
}
