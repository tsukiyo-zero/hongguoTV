// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.view.KeyEvent

internal class PlaybackKeys(
    private val goBack: () -> Unit,
    private val requestPlayback: (Boolean) -> Unit,
    private val skipEpisode: (Int) -> Unit,
    private val returnToDetail: () -> Unit,
    private val seek: (Int, Int) -> Unit,
    private val togglePlayback: () -> Unit,
    private val showEpisodePanel: () -> Unit,
    private val showPanel: () -> Unit,
    private val showHud: () -> Unit,
) {
    private val mediaKeys = setOf(
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
        KeyEvent.KEYCODE_MEDIA_PLAY,
        KeyEvent.KEYCODE_MEDIA_PAUSE,
        KeyEvent.KEYCODE_MEDIA_NEXT,
        KeyEvent.KEYCODE_MEDIA_PREVIOUS,
        KeyEvent.KEYCODE_MEDIA_STOP,
        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
        KeyEvent.KEYCODE_MEDIA_REWIND,
    )
    private val playerKeys = setOf(
        KeyEvent.KEYCODE_DPAD_LEFT,
        KeyEvent.KEYCODE_DPAD_RIGHT,
        KeyEvent.KEYCODE_DPAD_CENTER,
        KeyEvent.KEYCODE_ENTER,
        KeyEvent.KEYCODE_DPAD_UP,
        KeyEvent.KEYCODE_DPAD_DOWN,
        KeyEvent.KEYCODE_MENU,
    )

    fun dispatch(event: KeyEvent, panel: Boolean, playError: Boolean): Boolean {
        if (panel && !playError && event.action == KeyEvent.ACTION_DOWN) showHud()
        val key = event.keyCode
        if (key == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP) goBack()
            return true
        }
        if (key in mediaKeys) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0)
                when (key) {
                    KeyEvent.KEYCODE_MEDIA_PLAY -> requestPlayback(true)
                    KeyEvent.KEYCODE_MEDIA_PAUSE -> requestPlayback(false)
                    KeyEvent.KEYCODE_MEDIA_NEXT -> skipEpisode(1)
                    KeyEvent.KEYCODE_MEDIA_PREVIOUS -> skipEpisode(-1)
                    KeyEvent.KEYCODE_MEDIA_STOP -> returnToDetail()
                    KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> seek(1, 0)
                    KeyEvent.KEYCODE_MEDIA_REWIND -> seek(-1, 0)
                    else -> togglePlayback()
                }
            return true
        }
        if (!panel) {
            if (key in playerKeys) {
                if (event.action == KeyEvent.ACTION_DOWN)
                    when (key) {
                        KeyEvent.KEYCODE_DPAD_LEFT -> seek(-1, event.repeatCount)
                        KeyEvent.KEYCODE_DPAD_RIGHT -> seek(1, event.repeatCount)
                        KeyEvent.KEYCODE_DPAD_CENTER,
                        KeyEvent.KEYCODE_ENTER -> if (event.repeatCount == 0) togglePlayback()
                        KeyEvent.KEYCODE_DPAD_DOWN ->
                            if (event.repeatCount == 0) showEpisodePanel()
                        KeyEvent.KEYCODE_DPAD_UP,
                        KeyEvent.KEYCODE_MENU -> if (event.repeatCount == 0) showPanel()
                        else -> showHud()
                    }
                return true
            }
        }
        return false
    }
}
