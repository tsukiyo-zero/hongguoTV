// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.ActivityManager
import android.content.Context
import androidx.media3.common.*
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import com.hongguotv.core.*

// 保留小堆电视原有的内存目标，避免仅按系统低内存标记判断。
internal object EpisodeBuffer {
    const val MIN_MS = 30_000
    const val MAX_MS = 300_000
    const val START_MS = 1_000
    const val RESUME_MS = 2_000

    private fun smallDevice(lowRam: Boolean, heapMiB: Int) = lowRam || heapMiB <= 128

    fun targetBytes(lowRam: Boolean, heapMiB: Int): Int =
        (if (smallDevice(lowRam, heapMiB)) 12 else 16) * 1024 * 1024

    fun backMs(lowRam: Boolean, heapMiB: Int) =
        if (smallDevice(lowRam, heapMiB)) 15_000 else 60_000
}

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
        val memory = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val lowRam = memory.isLowRamDevice
        val heapMiB = memory.memoryClass
        val load =
            DefaultLoadControl.Builder()
                .setBufferDurationsMs(EpisodeBuffer.MIN_MS, EpisodeBuffer.MAX_MS, EpisodeBuffer.START_MS, EpisodeBuffer.RESUME_MS)
                // 从关键帧保留回看数据，和前向缓冲共用内存目标。
                .setBackBuffer(EpisodeBuffer.backMs(lowRam, heapMiB), true)
                .setTargetBufferBytes(EpisodeBuffer.targetBytes(lowRam, heapMiB))
                .setPrioritizeTimeOverSizeThresholds(false)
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
