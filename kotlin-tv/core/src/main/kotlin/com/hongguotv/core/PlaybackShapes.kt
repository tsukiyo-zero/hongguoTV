// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

/**
 * 播放模型的请求路径。
 *
 * 平台在 2026-11 反复切换：11-20 早只放 v1、11-20 晚只放 GET、11-22 恢复 player、
 * 11-23 再次只放 GET。
 */
enum class PlaybackPath(val label: String, val segment: String) {
    /**
     * 2026-11-23 起官方客户端实际调用的模型接口（由 logcat 的 FeatureInterceptor 与 APK 的
     * `RpcOperation("$POST /novel/player/video_model/v1/")` 共同确认）。平台只对该组合放行时，
     * 其余形态都会返回空体。
     */
    POST_VIDEO_MODEL("video-model", "novel/player/video_model/v1/"),
    /**
     * 官方 7.4.5.32 当前客户端的预加载形态：`reading.snssdk.com` +
     * `/novel/player/multi_video_model/preload/v1`，配合更新后的公共参数集
     * （channel=update_64、device_type=25053RT47C、os_api=36、host_abi…）
     * 与 `dr_scene=preload` / `device_level=2`。2026-11-23 起唯一可用的形态。
     */
    POST_PRELOAD("preload", "novel/player/multi_video_model/preload/v1"),
    GET_VIDEO_TAB("get", "reading/bookapi/video_tab/multi_video_model/v1"),
    POST_PLAYER("player", "novel/player/multi_video_model/player/v1"),
    POST_V1("v1", "novel/player/multi_video_model/v1"),
}

/** 播放请求的签名规范：v5（x-khronos/x-ss-stub）与旧 Argus（x-argus/x-ladon）。 */
enum class PlaybackSigner(val label: String) {
    V5("v5"),
    ARGUS("argus"),
}

/**
 * 形态 = 路径 × 签名规范。
 *
 * 只换路径不换签名是不够的：11-23 的故障正是「路径没变、签名规范变了」，
 * 固定签名会让轮换在同一条路径上反复空转。因此把两者都纳入形态维度。
 */
data class PlaybackShape(val path: PlaybackPath, val signer: PlaybackSigner) {
    val label: String = "${path.label}-${signer.label}"

    companion object {
        /** 默认顺序：近期验证过的组合优先，其余作为兜底矩阵。 */
        val all: List<PlaybackShape> =
            listOf(
                PlaybackShape(PlaybackPath.POST_VIDEO_MODEL, PlaybackSigner.V5),
                PlaybackShape(PlaybackPath.POST_PRELOAD, PlaybackSigner.V5),
                PlaybackShape(PlaybackPath.GET_VIDEO_TAB, PlaybackSigner.V5),
                PlaybackShape(PlaybackPath.POST_VIDEO_MODEL, PlaybackSigner.ARGUS),
                PlaybackShape(PlaybackPath.POST_PLAYER, PlaybackSigner.V5),
                PlaybackShape(PlaybackPath.POST_V1, PlaybackSigner.ARGUS),
                PlaybackShape(PlaybackPath.GET_VIDEO_TAB, PlaybackSigner.ARGUS),
                PlaybackShape(PlaybackPath.POST_V1, PlaybackSigner.V5),
                PlaybackShape(PlaybackPath.POST_PLAYER, PlaybackSigner.ARGUS),
            )

        /**
         * 能返回完整清晰度阶梯的形态：preload 与 video_tab 返回 360P–1080P 多档；
         * 单集 `video_model/v1` 当前只返回一档 720P（约 364 kbps），仅作为兜底。
         */
        val fullLadder: List<PlaybackShape> =
            listOf(
                PlaybackShape(PlaybackPath.POST_PRELOAD, PlaybackSigner.V5),
                PlaybackShape(PlaybackPath.GET_VIDEO_TAB, PlaybackSigner.V5),
            )

        fun parse(value: String?): PlaybackShape? = all.firstOrNull { it.label == value }
    }
}

/**
 * 记住最近一次成功的形态：进程内生效，[onChange] 由 app 层接到偏好存储上。
 *
 * 顺序规则：完整档位优先，历史偏好仅在同组内优先，短期冷却除外；
 * 首选形态连续失败两次即清空，避免平台长期关掉某条组合时每次都白试。
 */
object PlaybackShapeMemory {
    @Volatile private var preferred: PlaybackShape? = null
    private val failures = mutableMapOf<PlaybackShape, Int>()

    /** 形态变化回调（null 表示清空记忆）；app 层用它把结果写进 SharedPreferences。 */
    @Volatile var onChange: ((PlaybackShape?) -> Unit)? = null

    fun current(): PlaybackShape? = preferred

    @Synchronized
    fun restore(shape: PlaybackShape?) {
        preferred = shape
        failures.clear()
        lastMiss = null
        coolingSince = null
    }

    private const val WINDOW_NS = 30_000_000_000L
    private var lastMiss: Long? = null
    private var coolingSince: Long? = null

    @Synchronized
    fun order(now: Long = System.nanoTime()): List<PlaybackShape> {
        val first = preferred
        val cooling = coolingSince?.let { now - it < WINDOW_NS } == true
        return buildList {
            // 冷却只提前一条已验证的兜底；它失效时立即尝试完整档位。
            if (first != null && (first in PlaybackShape.fullLadder || cooling)) add(first)
            PlaybackShape.fullLadder.filterTo(this) { it !in this }
            if (first != null && first !in this) add(first)
            PlaybackShape.all.filterTo(this) { it !in this }
        }
    }

    @Synchronized
    fun success(shape: PlaybackShape, missedBoth: Boolean = false, now: Long = System.nanoTime()) {
        if (shape in PlaybackShape.fullLadder) {
            lastMiss = null
            coolingSince = null
        } else if (missedBoth) {
            // 仅统计两条高清请求均失败且兜底成功的轮次；冷却命中不续期。
            if (lastMiss?.let { now - it < WINDOW_NS } == true) {
                coolingSince = now
                lastMiss = null
            } else {
                lastMiss = now
            }
        }
        failures.clear()
        if (preferred == shape) return
        preferred = shape
        onChange?.invoke(shape)
    }

    @Synchronized
    fun failure(shape: PlaybackShape) {
        val count = (failures[shape] ?: 0) + 1
        failures[shape] = count
        if (count >= 2 && preferred == shape) {
            preferred = null
            failures.clear()
            onChange?.invoke(null)
        }
    }
}
