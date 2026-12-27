package com.hongguotv.nativeapp

/**
 * 运行期解码失败经验：只记录「编解码器宣称支持但实际解不了」的精确 codec + 宽高组合。
 *
 * 一次瞬态失败不永久屏蔽；同一尺寸在 24 小时窗口内累计两次才生效，且过期自动失效。
 * 禁止无尺寸记录，避免一条记录覆盖整个编码、误杀横屏剧集。
 */
internal class DecoderLessons {
    private data class Record(var count: Int, var lastFailedAt: Long)

    private val pending = HashMap<String, Record>()
    private val active = HashMap<String, Record>()

    companion object {
        internal const val WINDOW_MS = 24 * 60 * 60 * 1000L
        private const val THRESHOLD = 2
    }

    fun key(codec: String, width: Int?, height: Int?): String? {
        val normalized = codec.trim().lowercase()
        if (normalized.isEmpty()) return null
        if (width == null || height == null || width <= 0 || height <= 0) return null
        return "$normalized|$width|$height"
    }

    /** 累计一次失败；仅在窗口内达到阈值时返回正式记录键供持久化。 */
    fun remember(codec: String, width: Int?, height: Int?, now: Long = System.currentTimeMillis()): String? {
        val exact = key(codec, width, height) ?: return null
        // 已过期的正式记录重新从待确认表累计，避免一次迟到失败就复活旧结论。
        val expired = { record: Record -> now < record.lastFailedAt || now - record.lastFailedAt > WINDOW_MS }
        if (active[exact]?.let(expired) == true) {
            active.remove(exact)
            pending.remove(exact)
        }
        val target = active[exact] ?: pending.getOrPut(exact) { Record(0, now) }
        if (now < target.lastFailedAt || now - target.lastFailedAt > WINDOW_MS) {
            target.count = 1
        } else {
            target.count++
        }
        target.lastFailedAt = now
        if (target.count < THRESHOLD) return null
        active[exact] = target
        pending.remove(exact)
        return "$exact|${target.count}|${target.lastFailedAt}"
    }

    fun fails(codec: String, width: Int?, height: Int?, now: Long = System.currentTimeMillis()): Boolean {
        val exact = key(codec, width, height) ?: return false
        val record = active[exact] ?: return false
        return now >= record.lastFailedAt && now - record.lastFailedAt <= WINDOW_MS
    }

    /** 序列化未过期记录；格式 codec|宽|高|次数|最近失败毫秒。 */
    fun keys(now: Long = System.currentTimeMillis()): Set<String> =
        active.entries
            .filter { (_, record) -> now >= record.lastFailedAt && now - record.lastFailedAt <= WINDOW_MS }
            .map { (exact, record) -> "$exact|${record.count}|${record.lastFailedAt}" }
            .toSet()

    fun restore(keys: Set<String>, now: Long = System.currentTimeMillis()) {
        active.clear()
        pending.clear()
        for (entry in keys) {
            // 格式 codec|宽|高|次数|最近失败毫秒
            val parts = entry.split("|")
            if (parts.size != 5) continue // 忽略无尺寸或无时间的旧键
            val width = parts[1].toIntOrNull() ?: continue
            val height = parts[2].toIntOrNull() ?: continue
            val count = parts[3].toIntOrNull() ?: continue
            val lastFailedAt = parts[4].toLongOrNull() ?: continue
            if (width <= 0 || height <= 0) continue
            active["${parts[0]}|$width|$height"] = Record(count.coerceAtLeast(THRESHOLD), lastFailedAt)
        }
    }

    fun reset() {
        active.clear()
        pending.clear()
    }

    fun size(now: Long = System.currentTimeMillis()) = keys(now).size
}
