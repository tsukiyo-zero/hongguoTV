// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import org.junit.Assert.*
import org.junit.Test

class RelaySessionStateTest {
    @Test fun staleRequestsCannotOverwriteOrClearNewSession() {
        val state = RelaySessionState()
        state.begin("a", false)
        assertTrue(state.bind("a", "old", "one"))
        state.begin("b", true)
        assertTrue(state.current("b", "old"))
        assertEquals("old" to "one", state.replace("c", "new", "two"))
        assertFalse(state.bind("a", "late", "one"))
        assertFalse(state.bind("b", null, null))
        assertEquals("new" to "two", state.detach())
        assertFalse(state.current("c", null))
    }
}
