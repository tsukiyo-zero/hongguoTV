// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import com.hongguotv.core.BackupProgress
import com.hongguotv.core.CloudProgress
import com.hongguotv.core.EpisodeSummary
import com.hongguotv.core.Series

internal enum class HistoryFilter(val label: String) {
    ALL("全部"), UNFINISHED("未看完"), FINISHED("已看完");

    fun accepts(finished: Boolean) = this == ALL || (this == FINISHED) == finished
}

// 仅用于展示，实际续播仍按详情返回的分集 ID 校正。
internal data class ViewingHint(
    val series: Series,
    val index: Int,
    val position: Long,
    val updatedAt: Long,
    val finished: Boolean,
) {
    val badge get() = if (finished && series.badge.contains("更新至")) "已追平" else if (finished) "整剧已看完" else "看到第 ${index + 1} 集"

    companion object {
        fun local(row: BackupProgress, marked: Boolean): ViewingHint {
            val total = EpisodeSummary.total(row.series.badge)
            val finished = marked || (!row.series.badge.contains("更新至") && row.completed && total > 0 && row.episodeIndex + 1 == total)
            return ViewingHint(row.series, row.episodeIndex, row.position, row.updatedAt, finished)
        }

        fun cloud(row: CloudProgress): ViewingHint {
            val total = maxOf(row.episodeCount, EpisodeSummary.total(row.series.badge))
            // 末集的最后一次上报可能略早于播放结束。缺少时长时才使用云端比例。
            val reachedEnd = when {
                row.duration <= 0 -> (row.progressRate ?: 0.0) >= 0.98
                row.duration < 10000 -> row.position >= row.duration
                else -> row.duration - row.position <= minOf(3000L, row.duration / 50)
            }
            val finished = total > 0 &&
                row.episodeIndex + 1 == total && reachedEnd
            return ViewingHint(row.series, row.episodeIndex, row.position, row.updatedAt, finished)
        }

        fun latest(local: ViewingHint?, cloud: ViewingHint?): ViewingHint? =
            if (cloud != null && (local == null || cloud.updatedAt > local.updatedAt)) cloud else local
    }
}

internal object SeekSteps {
    val seconds = listOf(5, 10, 15, 30)
    fun valid(value: Int) = value.takeIf { it in seconds } ?: 10
    fun millis(value: Int, repeat: Int) = (valid(value) * if (repeat > 4) 3000L else 1000L).coerceAtMost(30000L)
    fun feedback(delta: Long): String = when {
        delta == 0L -> "定位"
        delta > 0 -> "快进 ${(delta + 500) / 1000} 秒"
        else -> "快退 ${(-delta + 500) / 1000} 秒"
    }
}
