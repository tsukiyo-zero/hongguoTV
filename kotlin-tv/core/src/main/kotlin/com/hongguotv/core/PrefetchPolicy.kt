// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

object PrefetchPolicy {
    const val WARM_BYTES = 2 * 1024 * 1024
    const val DEFAULT_WINDOW_MS = 60_000L

    /** 伴机仍在转码时缩短预创建窗口，避免长时间两路 ffmpeg 争抢 CPU。 */
    const val RELAY_WINDOW_MS = 15_000L

    /** 直连预取首次 speculative 失败后，留给末尾非 speculative 最终重试的窗口。 */
    const val FINAL_RETRY_WINDOW_MS = 25_000L

    /** 当前伴机播放选择预创建窗口：会话已完成可提前，否则只在结尾前 15 秒启动。 */
    fun relayWindowMs(relayPlaying: Boolean, relayCompleted: Boolean): Long =
        if (!relayPlaying || relayCompleted) DEFAULT_WINDOW_MS else RELAY_WINDOW_MS

    /** 按倍速折算的实际剩余时间；默认提前到 60 秒给媒体预热和伴机会话启动留出余量。 */
    fun nearEnd(
        position: Long,
        duration: Long,
        speed: Float,
        windowMs: Long = DEFAULT_WINDOW_MS,
    ): Boolean {
        if (
            duration <= 0 || position < 0 || position >= duration || !speed.isFinite() || speed <= 0 ||
                windowMs <= 0
        )
            return false
        return (duration - position) / speed <= windowMs.toFloat()
    }

    /** Start sooner on short dramas, but do not compete with a starving current episode. */
    fun canStart(
        position: Long,
        duration: Long,
        speed: Float,
        stableFor: Long,
        bufferedAhead: Long,
        windowMs: Long = DEFAULT_WINDOW_MS,
    ): Boolean =
        nearEnd(position, duration, speed, windowMs) &&
            stableFor >= 1500 &&
            bufferedAhead >= minOf(5000L, duration - position)
}
