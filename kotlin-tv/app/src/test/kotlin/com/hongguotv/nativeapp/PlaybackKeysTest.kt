// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.view.KeyEvent
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23, 26])
@LooperMode(LooperMode.Mode.PAUSED)
class PlaybackKeysTest {
    @Test fun repeatedKeysAndPanelNavigation() {
        val actions = mutableListOf<String>()
        val keys = PlaybackKeys(
            { actions.add("back") }, {}, { actions.add("skip$it") }, {},
            { d, r -> actions.add("seek$d/$r") }, { actions.add("toggle") },
            {}, { actions.add("panel") }, {},
        )
        fun down(code: Int, repeat: Int = 0, panel: Boolean = false) =
            keys.dispatch(KeyEvent(0, 0, KeyEvent.ACTION_DOWN, code, repeat), panel, false)
        assertFalse(down(KeyEvent.KEYCODE_DPAD_RIGHT, panel = true))
        down(KeyEvent.KEYCODE_DPAD_RIGHT, 4)
        down(KeyEvent.KEYCODE_DPAD_CENTER)
        down(KeyEvent.KEYCODE_DPAD_CENTER, 1)
        down(KeyEvent.KEYCODE_MEDIA_NEXT)
        down(KeyEvent.KEYCODE_MEDIA_NEXT, 1)
        down(KeyEvent.KEYCODE_MENU)
        down(KeyEvent.KEYCODE_DPAD_UP)
        down(KeyEvent.KEYCODE_BACK)
        keys.dispatch(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK), false, false)
        assertEquals(listOf("seek1/4", "toggle", "skip1", "panel", "panel", "back"), actions)
    }
}
