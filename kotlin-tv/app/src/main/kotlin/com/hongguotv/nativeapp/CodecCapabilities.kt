// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.content.SharedPreferences
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import com.hongguotv.core.Rendition
import com.hongguotv.core.VideoTracks

/**
 * Device decoder capability probe. TV boxes commonly cap AVC decoders near 1920x1088 with
 * width/height checked independently, so portrait sizes like 1080x1920 are rejected while landscape
 * 1920x1080 plays fine — and some boxes claim support they don't have. Learned runtime failures
 * (persisted across restarts) override the static probe.
 */
object CodecCapabilities {
    private val lessons = DecoderMode.entries.associateWith { DecoderLessons() }
    private var prefs: SharedPreferences? = null
    private var playbackPrefs: SharedPreferences? = null
    private val hardwareByMime = HashMap<String, Boolean>()
    private val verdicts = HashMap<String, Boolean>()
    private val logged = java.util.concurrent.atomic.AtomicBoolean()

    @Synchronized
    fun init(context: Context) {
        if (prefs != null) return
        val v2 = context.getSharedPreferences(LessonStorage.STORE_V2, Context.MODE_PRIVATE)
        val v1 = context.getSharedPreferences(LessonStorage.STORE_V1, Context.MODE_PRIVATE)
        prefs = v2
        playbackPrefs = context.getSharedPreferences("native-playback-v1", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        lessons.forEach { (mode, records) ->
            val stored = LessonStorage.readV2(v2, mode)
            val legacy = LessonStorage.readV1(v1, mode)
            if (stored.isEmpty() && legacy.isNotEmpty()) {
                val migrated = LessonStorage.migrate(legacy, now)
                LessonStorage.writeV2(v2, mode, migrated)
                records.restore(migrated, now)
            } else {
                records.restore(stored, now)
            }
            // v1 无次数/时间戳且可能有无尺寸键，迁移后统一清理。
            LessonStorage.removeV1(v1, mode)
        }
        v1.edit().remove("failures").apply()
    }

    private fun requestedMode() = playbackPrefs?.let(DecoderMode::read) ?: DecoderMode.AUTO

    fun mime(codec: String): String? =
        when (codec.lowercase()) {
            "h264",
            "avc",
            "avc1",
            "avc3" -> MediaFormat.MIMETYPE_VIDEO_AVC
            "bytevc1",
            "hvc1",
            "hev1",
            "h265",
            "hevc" -> MediaFormat.MIMETYPE_VIDEO_HEVC
            else -> null
        }

    fun supports(
        codec: String,
        width: Int?,
        height: Int?,
        respectHardwareMode: Boolean = true,
    ): Boolean = supports(codec, width, height, respectHardwareMode, requestedMode())

    private fun supports(
        codec: String,
        width: Int?,
        height: Int?,
        respectHardwareMode: Boolean,
        mode: DecoderMode,
    ): Boolean {
        if (synchronized(this) { lessons.getValue(mode).fails(codec, width, height) }) return false
        // bytevc2（VVC 变体）没有系统解码器，不能按"未知编码视为支持"处理，
        // 否则它会占住候选列表，导致宽松回退拿不到真正可播的 HEVC 档。
        if (codec.lowercase() in setOf("bytevc2", "bvc2")) return false
        val type = mime(codec) ?: return true
        // 强制硬解时跳过本机没有硬件解码器的编码（例如只有软解的 HEVC），让选档回落到 AVC。
        // 放宽模式用于「硬解把全部档位排除后」的回退，避免用户什么也看不了。
        if (respectHardwareMode && DecoderMode.shouldSkipForHardware(mode, hasHardwareDecoder(type))) return false
        if (width == null || height == null || width <= 0 || height <= 0) return true
        if (type == MediaFormat.MIMETYPE_VIDEO_HEVC && mode != DecoderMode.SOFTWARE &&
            gokeHevcQuirk?.supports(width, height) == true
        ) return true
        val key = "$type $width $height"
        synchronized(verdicts) {
            verdicts[key]?.let {
                return it
            }
        }
        val verdict =
            runCatching {
                    MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
                        !info.isEncoder &&
                            runCatching {
                                    info
                                        .getCapabilitiesForType(type)
                                        .videoCapabilities
                                        .isSizeSupported(width, height)
                                }
                                .getOrDefault(false)
                    }
                }
                .getOrDefault(true) // A broken ROM probe must not block playback.
        synchronized(verdicts) { verdicts[key] = verdict }
        return verdict
    }

    /** 该 MIME 是否存在硬件解码器；探测失败按「有」处理，避免误杀可播档位。 */
    fun hasHardwareDecoder(type: String): Boolean =
        synchronized(hardwareByMime) {
            hardwareByMime.getOrPut(type) {
                runCatching {
                        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
                            !info.isEncoder &&
                                !info.isSoftwareDecoder() &&
                                runCatching { info.getCapabilitiesForType(type) }.isSuccess
                        }
                    }
                    .getOrDefault(true)
            }
        }

    internal val gokeHevcQuirk: GokeHevcQuirk? by lazy {
        if (Build.VERSION.SDK_INT != Build.VERSION_CODES.P) return@lazy null
        runCatching {
                val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                fun videoCapabilities(name: String, type: String) =
                    codecs.firstOrNull { !it.isEncoder && !it.isSoftwareDecoder() && it.name == name }
                        ?.getCapabilitiesForType(type)
                        ?.videoCapabilities

                val hevc = videoCapabilities(GokeHevcQuirk.HEVC_DECODER, MediaFormat.MIMETYPE_VIDEO_HEVC)
                    ?: return@runCatching null
                val avc = videoCapabilities(GokeHevcQuirk.AVC_DECODER, MediaFormat.MIMETYPE_VIDEO_AVC)
                    ?: return@runCatching null
                GokeHevcQuirk.fromReportedSizes(
                    Build.VERSION.SDK_INT,
                    hevc.supportedWidths.upper,
                    hevc.supportedHeights.upper,
                    avc.supportedWidths.upper,
                    avc.supportedHeights.upper,
                )
            }
            .getOrNull()
    }

    private fun MediaCodecInfo.isSoftwareDecoder(): Boolean =
        if (Build.VERSION.SDK_INT >= 29) isSoftwareOnly
        else {
            val lower = name.lowercase()
            lower.startsWith("c2.android.") ||
                lower.startsWith("omx.google.") ||
                lower.contains(".sw.") ||
                lower.contains("software")
        }

    fun supports(rendition: Rendition) =
        supports(rendition.codec, rendition.width, rendition.height)

    fun supports(track: VideoTracks.Track, respectHardwareMode: Boolean = true) =
        supports(track.fourcc, track.width, track.height, respectHardwareMode)

    /**
     * Records a runtime decode failure; true when the static probe had claimed support
     * (over-reporting).
     */
    @Synchronized
    fun learnFailure(codec: String, width: Int?, height: Int?, mode: DecoderMode): Boolean {
        val overReported = supports(codec, width, height, respectHardwareMode = true, mode = mode)
        val records = lessons.getValue(mode)
        val key = records.remember(codec, width, height) ?: return false
        prefs?.let { LessonStorage.writeV2(it, mode, records.keys()) }
        android.util.Log.w(
            "HongguoTV",
            "Learned decoder failure ${mode.name}/$key (static probe claimed support: $overReported)",
        )
        return overReported
    }

    @Synchronized
    fun resetLearned() {
        val edit = prefs?.edit()
        lessons.forEach { (mode, records) ->
            records.reset()
            edit?.remove("failures-${mode.name}")
        }
        edit?.apply()
    }

    @Synchronized
    fun learnedCount() = lessons.values.sumOf { it.size() }

    /** 当前模式下仍生效的失败经验键，供诊断展示；不含凭据或地址。 */
    fun activeLessonKeys(mode: DecoderMode): List<String> =
        prefs?.let { LessonStorage.activeLessonKeys(it, mode, System.currentTimeMillis()) }.orEmpty()

    fun logDeviceCapabilities() {
        if (!logged.compareAndSet(false, true)) return
        val lines =
            runCatching {
                    MediaCodecList(MediaCodecList.REGULAR_CODECS)
                        .codecInfos
                        .filter { !it.isEncoder }
                        .flatMap { info ->
                            listOf(MediaFormat.MIMETYPE_VIDEO_AVC, MediaFormat.MIMETYPE_VIDEO_HEVC)
                                .filter { type ->
                                    runCatching { info.getCapabilitiesForType(type) }.isSuccess
                                }
                                .map { type ->
                                    val video = info.getCapabilitiesForType(type).videoCapabilities
                                    "${info.name} $type up to ${video.supportedWidths.upper}x${video.supportedHeights.upper}"
                                }
                        }
                }
                .getOrNull() ?: return
        android.util.Log.i("HongguoTV", "Decoder capabilities: ${lines.joinToString("; ")}")
    }
}
