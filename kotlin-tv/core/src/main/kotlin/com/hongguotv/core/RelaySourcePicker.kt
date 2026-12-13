// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

/**
 * 伴机兜底选档（app 的 relayOpen 与 relay 的 --selftest 共用）。
 *
 * 2026-11-28 供给形态调查：新剧出现「单档 1080P 竖屏 bytevc1」（标准 hvc1+hvcC），
 * 无 bytevc2 档——硬解超竖屏 1088 上限全拒后，伴机旧选档（仅认 bytevc2）接不住。
 * 两级策略：①bytevc2 最高档（老形态剧集行为不变）；②ladder 最高档（标准容器，
 * 伴机走整文件缓存模式转 H.264）。能进入伴机兜底说明正常播放路径已失败，
 * 因此不做解码能力过滤。
 */
object RelaySourcePicker {
    private val VVC_LABELS = setOf("bytevc2", "bvc2")

    /** HEVC 家族标签：caps 里统一登记为 bytevc1（hevc 解码器存在与否）。 */
    private val HEVC_LABELS = setOf("bytevc1", "bvc1", "hvc1", "hev1", "hevc", "h265")

    /** AVC 家族标签：任何 ffmpeg 均可解，不需要 caps 登记。 */
    private val AVC_LABELS = setOf("h264", "avc", "avc1", "avc3")

    /** 会话创建接受的全部供给侧编码标签（TV 与伴机两端共用，防漂移）。 */
    val KNOWN_CODEC_LABELS = VVC_LABELS + HEVC_LABELS + AVC_LABELS

    fun pick(raw: List<Rendition>, ladder: List<Rendition>): Rendition? =
        raw.filter { it.codec.lowercase() in VVC_LABELS && it.url.isNotBlank() }
            .maxByOrNull { it.quality }
            ?: ladder
                .filter { it.codec.lowercase() !in VVC_LABELS && it.url.isNotBlank() }
                .maxByOrNull { it.quality }

    /**
     * 伴机 /health caps 判定。caps 为 null（字段缺失=老伴机，仅 VVC 管线）只放行 bytevc2；
     * 明确的空列表表示伴机 ffmpeg 能力探测失败，不支持任何编码。
     * 标签按家族映射解码能力：h264/avc* 通用可解免查；hvc1/hev1/bytevc1 同属 HEVC 家族
     * （caps=bytevc1）。此前按标签等值匹配，h264/hvc1 档被误判「伴机版本过旧」
     * （2026-11-29 实机伴机 1.1.3 复现）。
     */
    fun capsAllow(caps: List<String>?, codec: String): Boolean {
        val label = codec.lowercase()
        if (caps == null) return label in VVC_LABELS
        if (caps.isEmpty()) return false
        val available = caps.map(String::lowercase)
        return when (label) {
            in VVC_LABELS -> "bytevc2" in available
            in HEVC_LABELS -> "bytevc1" in available
            else -> true
        }
    }
}
