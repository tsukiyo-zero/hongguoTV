// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

// 视频数据源适配：连接播放器读取请求与底层视频数据处理。

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import com.hongguotv.core.RemoteVideo
import java.io.EOFException
import java.io.IOException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class VideoDataSource(
    private val video: RemoteVideo,
    private val activeEpisode: () -> Boolean = { false },
) : BaseDataSource(true) {
    companion object {
        private const val SMALL_RANGE = RemoteVideo.SMALL_RANGE_BYTES
        internal fun rangeLength(remaining: Long, active: Boolean): Int = when {
            !active -> minOf(remaining, SMALL_RANGE.toLong()).toInt()
            remaining <= RemoteVideo.MAX_STREAM_BYTES -> remaining.toInt()
            else -> 4 * 1024 * 1024
        }
    }

    private var largeRequest = false
    private var smallOnly = false
    private var position = 0L
    private var remaining = 0L
    private var reader: java.io.InputStream? = null
    private var rangeRemaining = 0
    private var opened = false
    private var uri: Uri? = null

    override fun open(spec: DataSpec): Long {
        reader?.close()
        reader = null
        rangeRemaining = 0
        smallOnly = false
        transferInitializing(spec)
        uri = spec.uri
        position = spec.position
        if (position > video.total) throw java.io.IOException("读取位置超出视频长度")
        remaining =
            if (spec.length == C.LENGTH_UNSET.toLong()) video.total - position
            else minOf(spec.length, video.total - position)
        opened = true
        transferStarted(spec)
        return remaining
    }

    override fun read(target: ByteArray, targetOffset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val cached = if (reader == null) video.cachedBytes(position) else 0
        val count =
            if (cached > 0) {
                val bytes =
                    video.read(
                        position,
                        minOf(length.toLong(), cached.toLong(), remaining, 32 * 1024L).toInt(),
                    )
                bytes.copyInto(target, targetOffset)
                bytes.size
            } else {
                try {
                    readStream(target, targetOffset, length)
                } catch (error: IOException) {
                    // 仅大段失败时补试一次；鉴权失败、资源变化和主动取消交给原播放流程。
                    if (!largeRequest || smallOnly || !activeEpisode() ||
                        Thread.currentThread().isInterrupted ||
                        (error !is EOFException && error !is ProtocolException &&
                            error !is SocketTimeoutException && error !is SocketException &&
                            !(error is java.io.InterruptedIOException && error.message == "timeout") &&
                            error !is RemoteVideo.RangeRejected)
                    ) throw error
                    reader?.close()
                    reader = null
                    smallOnly = true
                    readStream(target, targetOffset, length)
                }
            }
        position += count
        remaining -= count
        bytesTransferred(count)
        return count
    }

    private fun readStream(target: ByteArray, offset: Int, length: Int): Int {
        if (reader == null) {
            rangeRemaining = rangeLength(remaining, !smallOnly && activeEpisode())
            largeRequest = rangeRemaining > SMALL_RANGE
            reader = video.openRead(position, rangeRemaining)
        }
        val n = reader!!.read(target, offset, minOf(length, rangeRemaining))
        if (n <= 0) throw EOFException("视频分段意外结束")
        rangeRemaining -= n
        if (rangeRemaining == 0) {
            reader?.close()
            reader = null
        }
        return n
    }

    override fun getUri() = uri

    override fun close() {
        try {
            reader?.close()
        } finally {
            reader = null
            uri = null
            if (opened) {
                opened = false
                transferEnded()
            }
        }
    }
}
