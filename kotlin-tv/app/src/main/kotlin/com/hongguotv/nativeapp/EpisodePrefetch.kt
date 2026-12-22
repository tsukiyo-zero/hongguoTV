// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import com.hongguotv.core.PreparedSlot
import com.hongguotv.core.RemoteVideo
import com.hongguotv.core.RequestScope

// 只有交接成功后，预取任务和连接才归正式播放持有。
internal class EpisodePrefetch(
    private val preparedNext: PreparedSlot<RemoteVideo>,
    private val closeTransport: (okhttp3.OkHttpClient?) -> Unit,
) {
    private var prefetchHttp: okhttp3.OkHttpClient? = null
    private var prefetchedFor = ""
    private var prefetchJob: java.util.concurrent.Future<*>? = null
    private var prefetchScope: RequestScope? = null

    data class PendingEpisodePreparation(
        val key: String,
        val job: java.util.concurrent.Future<*>,
        val scope: RequestScope,
        val http: okhttp3.OkHttpClient,
    )

    var promotedPreparation: PendingEpisodePreparation? = null

    val running get() = prefetchJob?.isDone == false

    fun start(key: String, scope: RequestScope, http: okhttp3.OkHttpClient,
              submit: () -> java.util.concurrent.Future<*>) {
        prefetchedFor = key
        prefetchScope = scope
        prefetchHttp = http
        prefetchJob = submit()
    }

    fun takeTransport() = prefetchHttp.also { prefetchHttp = null }

    fun cancel(keepPrepared: Boolean) {
        prefetchScope?.cancel()
        prefetchScope = null
        if (!keepPrepared) preparedNext.clear()
        prefetchJob?.cancel(true)
        prefetchJob = null
        closeTransport(prefetchHttp)
        prefetchHttp = null
        prefetchedFor = ""
    }

    fun claimPendingPreparation(key: String): PendingEpisodePreparation? {
        if (prefetchedFor != key || preparedNext.isFresh(key)) return null
        val job = prefetchJob?.takeIf { !it.isDone } ?: return null
        val scope = prefetchScope ?: return null
        val http = prefetchHttp ?: return null
        prefetchJob = null
        prefetchScope = null
        prefetchHttp = null
        prefetchedFor = ""
        return PendingEpisodePreparation(key, job, scope, http)
    }

    fun awaitPreparedEpisode(pending: PendingEpisodePreparation, remainingMillis: Long): RemoteVideo? {
        try {
            pending.job.get(remainingMillis.coerceAtLeast(1), java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: java.util.concurrent.TimeoutException) {
            pending.scope.cancel()
            pending.job.cancel(true)
            closeTransport(pending.http)
            throw java.net.SocketTimeoutException("预加载等待超时")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw java.io.InterruptedIOException("播放准备已取消")
        } catch (_: java.util.concurrent.ExecutionException) {
            // 预加载失败只影响本次投机任务；正式播放仍可正常重新获取一次。
        } catch (_: java.util.concurrent.CancellationException) {
            throw java.io.InterruptedIOException("播放准备已取消")
        }
        if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException("播放准备已取消")
        return preparedNext.take(pending.key)
    }

    fun cancelPromotedPreparation() {
        val pending = promotedPreparation ?: return
        promotedPreparation = null
        pending.scope.cancel()
        pending.job.cancel(true)
        preparedNext.clear()
        closeTransport(pending.http)
    }

}
