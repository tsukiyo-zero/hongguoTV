// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import org.junit.Assert.assertEquals
import org.junit.Test

class EpisodeLookaheadTest {
    @Test fun readsOnlyRequestedEpisodes() {
        var reads = 0
        val episodes = object : AbstractList<String>() {
            override val size = 1000
            override fun get(index: Int): String {
                reads++
                return index.toString()
            }
        }
        val baseline = episodes.drop(1).take(2)
        assertEquals(999, reads)
        reads = 0
        assertEquals(baseline, episodeLookahead(episodes, 1))
        assertEquals(2, reads)
        assertEquals(listOf("999"), episodeLookahead(episodes, 999))
        assertEquals(emptyList<String>(), episodeLookahead(episodes, 1000))
    }
}
