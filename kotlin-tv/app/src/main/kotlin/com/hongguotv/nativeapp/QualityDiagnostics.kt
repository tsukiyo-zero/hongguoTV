// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.util.DisplayMetrics
import androidx.media3.exoplayer.ExoPlayer
import com.hongguotv.core.RemoteVideo
import com.hongguotv.core.Rendition
import com.hongguotv.core.StreamLadder
import com.hongguotv.core.VideoTracks
import java.util.Locale
import java.util.WeakHashMap

/** 弱引用跟随预加载视频，值中不保存视频对象、播放地址或密钥。 */
internal object QualityDiagnostics {
    internal data class Report(val playback: String, val sources: String)
    internal data class Tiers(val rows: List<String>, val selected: Int, val qualities: List<Int>)
    private val cache = WeakHashMap<RemoteVideo, Tiers>()

    private fun tier(value: Int) = if (value > 0) "${value}P" else "未知档位"
    private fun size(w: Int?, h: Int?) =
        if (w != null && h != null && w > 0 && h > 0) "$w × $h" else "未提供"

    private fun codec(value: String?) = when (value?.lowercase()) {
        "avc1", "avc3", "avc", "h264", "video/avc" -> "H.264"
        "hevc", "hvc1", "hev1", "h265", "bytevc1", "video/hevc" -> "HEVC"
        "video/av01", "av01", "av1" -> "AV1"
        "video/x-vnd.on2.vp9", "vp09", "vp9" -> "VP9"
        else -> "未知编码"
    }

    fun remember(video: RemoteVideo, ladder: StreamLadder, chosen: Rendition) {
        val rows = ladder.renditions.sortedByDescending { it.quality }.map {
            val marker = if (it === chosen) "当前" else "候选"
            "$marker   ${tier(it.quality)} · ${codec(it.codec)} · ${size(it.width, it.height)}"
        } + ladder.excludedBytevc2.map { "过滤   ${tier(it)} · bytevc2" }
        val tiers = Tiers(rows, chosen.quality, ladder.renditions.map { it.quality })
        synchronized(cache) { cache[video] = tiers }
    }

    fun tiers(video: RemoteVideo?): Tiers? = synchronized(cache) { cache[video] }

    fun selection(tiers: Tiers?, limit: Int): String {
        if (tiers == null || tiers.selected <= 0) return "未取得档位信息"
        val best = tiers.qualities.filter { it in 1..limit }.maxOrNull()
        return when {
            tiers.selected > limit -> "使用兼容档位"
            best != null && tiers.selected < best -> "已降档（最高候选 ${tier(best)}）"
            tiers.selected < limit -> "候选最高 ${tier(tiers.selected)}，低于设置上限"
            else -> "达到设置上限"
        }
    }

    fun bitrate(average: Int?, bytes: Long, durationMs: Long): String {
        fun mbps(value: Double) = String.format(Locale.ROOT, "%.2f Mbps", value / 1_000_000)
        return when {
            average != null && average > 0 -> "视频平均码率  " + mbps(average.toDouble())
            bytes > 0 && durationMs > 0 -> "估算总码率  " + mbps(bytes * 8000.0 / durationMs) + "（含音频）"
            else -> "码率  未提供"
        }
    }

    /** 从持久化记录键中提取可读的 codec|宽|高（去掉次数与时间戳）。 */
    private fun lessonLabels(lessonKeys: List<String>): List<String> =
        lessonKeys.map { it.substringBeforeLast("|").substringBeforeLast("|") }.distinct().take(3)

    /** 只读诊断行：解码模式与当前生效的失败经验键，不含地址或凭据。 */
    fun decoderLine(mode: DecoderMode, lessonKeys: List<String>): String? {
        val labels = lessonLabels(lessonKeys)
        return if (labels.isEmpty()) null else "解码 ${mode.label} · 失败经验 ${labels.joinToString(",")}"
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun snapshot(
        player: ExoPlayer?, video: RemoteVideo?, track: VideoTracks.Track?, episode: Int,
        limit: Int, label: String, frame: String, decoder: String, display: DisplayMetrics, relay: Boolean,
        lessonKeys: List<String> = emptyList(),
    ): Report {
        val format = player?.videoFormat
        val actual = player?.videoSize
        val tiers = tiers(video)
        val resolution = when {
            actual != null && actual.width > 0 && actual.height > 0 -> size(actual.width, actual.height)
            format != null && format.width > 0 && format.height > 0 -> size(format.width, format.height)
            track != null -> size(track.width, track.height)
            else -> "等待起播"
        }
        val fps = format?.frameRate?.takeIf { it > 0 && it.isFinite() }
            ?.let { String.format(Locale.ROOT, "%.2f fps", it) } ?: "未提供"
        val playback = listOf(
            "第 $episode 集 · ${if (relay) "伴机转码" else "本机播放"}",
            "视频尺寸  $resolution",
            "${codec(format?.sampleMimeType ?: track?.fourcc)} · 标称帧率 $fps",
            bitrate(format?.averageBitrate, video?.total ?: 0, player?.duration ?: 0),
            "显示区域  ${size(display.widthPixels, display.heightPixels)} · $frame",
            decoder,
        ).joinToString("\n")
        val sources = buildString {
            append("设置上限  ${tier(limit)}\n")
            append("播放档位  ${label.ifBlank { "等待起播" }}\n")
            if (relay) append("伴机输出尺寸以左侧视频为准")
            else {
                append(selection(tiers, limit))
                if (tiers != null) append("\n\n" + tiers.rows.joinToString("\n"))
            }
            val labels = lessonLabels(lessonKeys)
            if (labels.isNotEmpty()) append("\n失败经验  ${labels.joinToString(", ")}")
        }
        return Report(playback, sources)
    }
}
