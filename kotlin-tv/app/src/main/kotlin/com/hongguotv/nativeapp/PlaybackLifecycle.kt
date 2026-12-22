// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import androidx.media3.common.*
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import com.hongguotv.core.*

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class PlaybackLifecycle {
    private var owner: Player? = null
    private var listener: Player.Listener? = null

    // 直连和伴机共用播放器，切换时只移除本次播放拥有的监听器。
    fun listen(player: Player, next: Player.Listener) {
        detach()
        player.addListener(next)
        owner = player
        listener = next
    }

    fun detach() {
        listener?.let { owner?.removeListener(it) }
        listener = null
        owner = null
    }

    fun create(context: Context, mode: DecoderMode): ExoPlayer {
        val load =
            DefaultLoadControl.Builder()
                .setBufferDurationsMs(15000, 30000, 1000, 2000)
                .setTargetBufferBytes(12 * 1024 * 1024)
                .build()
        val renderers = playbackRenderersFactory(context, mode)
        return ExoPlayer.Builder(context, renderers).setLoadControl(load).build().also {
            it.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                true,
            )
            it.setHandleAudioBecomingNoisy(true)
        }
    }
}
