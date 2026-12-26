// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.util.Log
import com.hongguotv.core.ContentHttpException
import com.hongguotv.core.ContentRepository
import com.hongguotv.core.EmptyPlaybackResponseException
import com.hongguotv.core.RemoteVideo
import com.hongguotv.core.Rendition
import com.hongguotv.core.VideoTracks
import okhttp3.OkHttpClient

// 优先识别包装异常内的网络原因，避免把底层地址直接显示在电视上。
internal fun networkErrorText(error: Throwable): String? {
    for (cause in generateSequence(error) { it.cause }.take(8)) {
        when (cause) {
            is java.net.UnknownHostException -> return "无法解析服务地址，请检查网络（NET-01）"
            is java.net.NoRouteToHostException -> return "网络不可达，请检查连接（NET-02）"
            is java.net.ConnectException -> return "无法连接服务，请稍后重试（NET-03）"
            is java.net.SocketTimeoutException -> return "网络请求超时，请重试（NET-04）"
            is java.io.InterruptedIOException ->
                if (cause.message in setOf("timeout", "deadline reached")) return "网络请求超时，请重试（NET-04）"
        }
    }
    return null
}

/** 只展示已知错误类别，不把响应正文、媒体地址或查询凭据带到界面和日志。 */
internal fun playbackFailureSummary(problem: Throwable, decoderMode: DecoderMode = DecoderMode.AUTO): String {
    val causes = generateSequence(problem) { it.cause }.take(8).toList()
    if (causes.any { it is com.hongguotv.core.PlaybackDeviceRegistrationException })
        return "播放设备注册失败"
    if (causes.any { it is NoPlayableQualityException })
        return when (decoderMode) {
            DecoderMode.HARDWARE -> "强制硬解下本集没有可硬解的清晰度，可改回「自动」或换集"
            DecoderMode.SOFTWARE -> "本集没有可软解的清晰度（如 VVC 编码），可尝试其他集数"
            DecoderMode.AUTO -> "本集编码在本机没有可用解码器，可尝试其他集数"
        }
    if (causes.any { it is EmptyPlaybackResponseException }) return "播放信息接口返回空响应"
    causes.filterIsInstance<ContentHttpException>().firstOrNull()?.let {
        return "播放信息请求失败（HTTP ${it.statusCode}）"
    }
    causes
        .mapNotNull { it.message }
        .firstOrNull { it.matches(Regex("播放接口暂不可用（错误码 \\d+）")) }
        ?.let {
            return it
        }
    if (causes.any { it is java.net.SocketTimeoutException ||
        it is java.io.InterruptedIOException && it.message in setOf("timeout", "deadline reached") }) return "网络请求超时"
    if (causes.any { it is java.net.UnknownHostException }) return "无法解析服务器域名"
    if (causes.any { it is java.io.EOFException }) return "视频分段提前断开"
    val known =
        listOf(
            "播放请求已取消",
            "播放准备已取消",
            "视频分段范围不匹配",
            "视频资源已变化，请重试",
            "播放信息为空",
            "播放地址格式异常",
            // 前缀匹配：这两类消息带变量后缀（清晰度建议语、HTTP 码），完整文案原样透出。
            "没有电视可播放的清晰度",
            "视频服务器不支持分段读取",
            // 伴机交互文案原样透出（RelayException 的全部消息以「伴机」开头）。
            "伴机",
        )
    causes
        .mapNotNull { it.message }
        .firstOrNull { message -> known.any { message.startsWith(it) } }
        ?.let {
            return it
        }
    if (problem is androidx.media3.common.PlaybackException) return "播放器错误：${problem.errorCodeName}"
    return if (causes.any { it is java.io.IOException }) "播放数据读取失败" else "播放准备失败"
}

/**
 * 错误页诊断行的结构化 detail（issue #38 后续）：从异常链提取紧凑键值对，让用户截图自带可定位的
 * 错误类别与关键参数。只含类别代号、状态码与既有脱敏元数据，不含 Cookie、地址与凭据。
 */
internal fun diagnosticDetail(problem: Throwable): String? =
    generateSequence(problem) { it.cause }
        .take(8)
        .mapNotNull { cause ->
            when {
                cause is EmptyPlaybackResponseException -> cause.detail?.takeIf { it.isNotBlank() }
                cause is ContentHttpException -> "http=${cause.statusCode}"
                cause is androidx.media3.common.PlaybackException ->
                    "exo=${cause.errorCodeName.removePrefix("ERROR_CODE_")}"
                else -> null
            }
        }
        .distinct()
        .joinToString(" · ")
        .take(180)
        .ifEmpty { null }

internal class OpenedStream(
    val video: RemoteVideo,
    val rendition: Rendition?,
    val tiers: List<Rendition>,
    val track: VideoTracks.Track?,
) : java.io.Closeable {
    override fun close() = video.close()
}

/**
 * 阶梯非空但没有任何一档能被本机解码（bytevc2 锁定集或无可用档位的确定性结果）：
 * 异常定义在 core 供内容解析与播放层共用，这里以别名兼容 app 内既有引用。
 */
internal typealias NoPlayableQualityException = com.hongguotv.core.NoPlayableQualityException

/**
 * 试播后移换集：候选集固定为前三集（绝对上限，试播兜底不无限后移），从 start 集起依次尝试，
 * 跳过「该集无电视可解码档」的确定性失败，返回首个打开成功的集内序号（0 起）与结果；全部
 * 不可解返回 null。只吞 NoPlayableQualityException，网络类异常原样上抛。
 */
internal fun <T> firstPlayableEpisode(
    episodes: List<String>,
    start: Int,
    open: (String) -> T,
): Pair<T, Int>? {
    for (index in start..minOf(2, episodes.size - 1)) {
        try {
            return open(episodes[index]) to index
        } catch (problem: NoPlayableQualityException) {
            // 该集在电视上无可解码档：尝试下一集。
        }
    }
    return null
}

/**
 * Opens the first rendition the device can actually decode: select by API metadata, then verify the
 * coded size read from the MP4 header and step down the ladder on mismatch. Throws
 * [NoPlayableQualityException] when the ladder has renditions but none is decodable on this device
 * (deterministic — retrying yields the same result); returns null only for an empty ladder.
 */
internal fun openStream(
    http: OkHttpClient,
    repository: ContentRepository,
    id: String,
    maxQuality: Int,
    supportsRendition: (Rendition) -> Boolean,
    initialBytes: Int = 256 * 1024,
    metadataAhead: List<String> = emptyList(),
    speculative: Boolean = false,
    supportsTrack: (VideoTracks.Track?) -> Boolean,
): OpenedStream? {
    val ladder = repository.streamLadder(id, metadataAhead, speculative, collectQuality = BuildConfig.DEBUG)
    fun tryOrder(order: List<Rendition>, trackCheck: (VideoTracks.Track?) -> Boolean): OpenedStream? {
        for (rendition in order) {
            val video = RemoteVideo(http, rendition.toStreamInfo())
            try {
                video.prepare(initialBytes)
                val track = video.trackInfo()
                if (trackCheck(track)) {
                    if (BuildConfig.DEBUG) QualityDiagnostics.remember(video, ladder, rendition)
                    return OpenedStream(video, rendition, ladder.renditions, track)
                }
                Log.i(
                    "HongguoTV",
                    "Skipped ${rendition.quality}P ${rendition.codec}: coded ${track?.width}x${track?.height} beyond decoder capability",
                )
                video.close()
            } catch (error: Exception) {
                video.close()
                throw error
            }
        }
        return null
    }
    // 严格按当前解码模式选档：强制硬解下没有可用硬解档位时即为确定性失败，
    // 由错误页提供「改解码方式」入口，不在播放层擅自退让。
    tryOrder(ladder.playbackOrder(maxQuality, supportsRendition), supportsTrack)?.let { return it }
    // 空阶梯维持 null（供给异常语义，由调用方提示）；非空阶梯走到这里说明每一档都被
    // 能力判定（metadata 过滤或 moov 复核）拒掉，属确定性失败。
    if (ladder.renditions.isNotEmpty()) throw NoPlayableQualityException()
    return null
}

/**
 * Lowest ladder tier strictly below the attempted quality — the manual button always plays exactly
 * the tier it names. Null when the ladder has nothing lower, so no dead-end button is offered.
 */
internal fun nextLowerQuality(attempted: Int, tiers: List<Rendition>): Int? =
    tiers.map { it.quality }.filter { it in 1 until attempted }.minOrNull()

/**
 * Auto-downgrade is worth another attempt while budget remains and a strictly lower tier exists.
 */
internal fun shouldAutoDowngrade(
    attempts: Int,
    maxAttempts: Int,
    tiers: List<Rendition>,
    currentQuality: Int,
): Boolean =
    attempts < maxAttempts &&
        currentQuality > 0 &&
        tiers.any { it.quality in 1 until currentQuality }

/** 仅读取接下来的两个标识，避免长剧开播时复制整个剩余列表。 */
internal fun episodeLookahead(episodes: List<String>, start: Int): List<String> =
    List((episodes.size - start).coerceIn(0, 2)) { episodes[start + it] }
