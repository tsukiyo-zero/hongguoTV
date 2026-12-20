// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

/** 下一集伴机会话的准备状态：PREPARING 可继续等待，READY 已确认可播。 */
internal enum class NextRelayState { PREPARING, READY }

/** 下一集预创建会话的完整接管信息；与当前正在播放的伴机会话隔离。 */
internal data class NextRelaySession(
    val episodeId: String,
    val maxQuality: Int,
    val requestId: String,
    val sessionId: String,
    val host: String,
    val hlsUrl: String,
    val qualityLabel: String,
    val state: NextRelayState,
    val createdAtMs: Long,
    val baseOffsetMs: Long = 0L,
)

/** 写入结果：displaced 表示被替换、需要停止的旧会话（仅成功写入且会话不同）。 */
internal data class NextRelayStoreResult(
    val stored: Boolean,
    val displaced: NextRelaySession?,
)

/**
 * 下一集伴机预创建槽：单条记录、按集与清晰度匹配、120 秒过期。
 * 所有方法线程安全；begin/take/clear/removeIfHolds 会使旧的 ticket 失效。
 */
internal class NextRelaySlot(
    private val clock: () -> Long,
    private val ttlMs: Long = 120_000,
) {
    private var revision = 0L
    private var entry: NextRelaySession? = null

    /** 开始新一轮预创建；返回新 ticket 与需要清理的旧会话。 */
    @Synchronized
    fun begin(): Pair<Long, NextRelaySession?> {
        val old = entry
        entry = null
        revision++
        return revision to old
    }

    /** 写入新会话；ticket 已失效时返回 stored=false 且不接管旧记录。 */
    @Synchronized
    fun store(ticket: Long, next: NextRelaySession): NextRelayStoreResult {
        if (ticket != revision) return NextRelayStoreResult(false, null)
        val old = entry
        entry = next
        return NextRelayStoreResult(true, old?.takeIf { it.sessionId != next.sessionId })
    }

    /** 把同一会话从 PREPARING 升级为 READY；槽已被接管或清理时返回 false。 */
    @Synchronized
    fun upgradeReady(ticket: Long, ready: NextRelaySession): Boolean {
        val current = entry ?: return false
        if (ticket != revision || current.sessionId != ready.sessionId) return false
        entry = ready
        return true
    }

    /** 判断指定 ticket 与会话是否仍由本槽持有。 */
    @Synchronized
    fun holds(ticket: Long, sessionId: String): Boolean =
        revision == ticket && entry?.sessionId == sessionId

    /** 取出匹配且未过期的会话；过期或集/清晰度不匹配时不取走。 */
    @Synchronized
    fun takeMatching(episodeId: String, maxQuality: Int): NextRelaySession? {
        val current = entry ?: return null
        if (current.episodeId != episodeId || current.maxQuality != maxQuality) return null
        if (!isFresh(current)) return null
        entry = null
        revision++
        return current
    }

    /** 只取走匹配且就绪、未过期的会话；准备中、过期或键不匹配时保留原记录。 */
    @Synchronized
    fun takeReady(episodeId: String, maxQuality: Int): NextRelaySession? {
        val current = entry ?: return null
        if (current.episodeId != episodeId || current.maxQuality != maxQuality) return null
        if (current.state != NextRelayState.READY || !isFresh(current)) return null
        entry = null
        revision++
        return current
    }

    /** 查看匹配且未过期的会话但不取走，用于避免重复启动预创建。 */
    @Synchronized
    fun peekFresh(episodeId: String, maxQuality: Int): NextRelaySession? {
        val current = entry ?: return null
        if (current.episodeId != episodeId || current.maxQuality != maxQuality) return null
        return current.takeIf(::isFresh)
    }

    /** 取出已过期会话供调用方停止；未过期或为空时返回 null。 */
    @Synchronized
    fun takeExpired(): NextRelaySession? {
        val current = entry ?: return null
        if (isFresh(current)) return null
        entry = null
        revision++
        return current
    }

    /** 仅在槽仍持有该 ticket 与会话时移除并返回，供预创建失败清理。 */
    @Synchronized
    fun removeIfHolds(ticket: Long, sessionId: String): NextRelaySession? {
        val current = entry ?: return null
        if (revision != ticket || current.sessionId != sessionId) return null
        entry = null
        revision++
        return current
    }

    /** 清空并返回当前会话，供切集、暂停、退出等统一清理。 */
    @Synchronized
    fun clear(): NextRelaySession? {
        val old = entry
        entry = null
        revision++
        return old
    }

    private fun isFresh(session: NextRelaySession): Boolean =
        clock() - session.createdAtMs in 0..ttlMs
}
