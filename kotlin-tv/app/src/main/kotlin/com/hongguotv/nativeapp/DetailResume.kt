// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import com.hongguotv.core.CloudProgress
import com.hongguotv.core.Detail
import com.hongguotv.core.ResumePlayback

// 保存打开详情时的账户快照，点击播放时仍需校验当前会话。
internal class DetailResume {
    var cloud: CloudProgress? = null
    var scope = -1
    var latest = false

    fun begin(accountScope: Int, explicit: CloudProgress?, resume: Boolean,
              resumeLatest: Boolean, lookup: () -> CloudProgress?) {
        scope = accountScope
        latest = resumeLatest
        cloud = explicit ?: if (!resume || resumeLatest) lookup() else null
    }

    fun resolve(data: Detail, local: WatchProgress?, signedIn: Boolean,
                currentScope: Int, preferCloud: Boolean = false): Decision {
        val progress = ResumePlayback.progress(
            data, local, cloud?.takeIf { signedIn && scope == currentScope }, preferCloud
        )
        return Decision(data, progress)
    }

    class Decision(private val data: Detail, val progress: WatchProgress?) {
        val target = ResumePlayback.target(
            data.episodes, progress?.episodeId, progress?.position ?: 0, progress?.completed == true,
        )
        val lastIndex = progress?.let { data.episodes.indexOf(it.episodeId).coerceAtLeast(0) } ?: 0

        fun positionFor(index: Int) =
            progress?.takeIf { !it.completed && it.episodeId == data.episodes[index] }?.position ?: 0L
    }
}
