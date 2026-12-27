// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.json.JSONArray
import org.json.JSONObject

data class CastMember(
    val name: String,
    val photo: String,
    val actorId: String = "",
    val subtitle: String = "",
    val introduction: String = "",
)

data class ActorWork(val series: Series, val created: Long, val heat: Long)

data class ActorProfile(val description: String, val works: List<ActorWork>) {
    fun ordered(hot: Boolean) = works.sortedByDescending { if (hot) it.heat else it.created }
}

internal object CastParser {
    val actorId = Regex("[0-9]{1,20}")
    private val picture = Regex("novel-pic/[a-zA-Z0-9_-]+")
    private fun photo(raw: String): String = when {
        picture.matches(raw) -> "https://p3-novel.byteimg.com/origin/$raw"
        raw.startsWith("https://") -> cleanUrl(raw)
        else -> ""
    }

    // 目录里的备案信息和演员数组都可能是序列化的字符串。
    fun roles(record: String): List<CastMember> {
        if (record.isBlank()) return emptyList()
        val rows = runCatching { JSONArray(JSONObject(record).str("actor_info")) }.getOrNull()
            ?: return emptyList()
        return (0 until rows.length()).mapNotNull { i ->
            val row = rows.optJSONObject(i) ?: return@mapNotNull null
            val name = row.str("role")
            val image = photo(row.str("role_photo_uri"))
            val intro = row.str("role_intro")
            if (name.isBlank() || row.str("person_id").isNotEmpty() || row.str("name").isNotEmpty() ||
                (image.isEmpty() && intro.isEmpty() && row.str("comic_celebrity_id").isEmpty())
            ) return@mapNotNull null
            CastMember(name, image, introduction = intro)
        }.distinctBy { it.name }
    }

    fun actors(page: JSONObject): List<CastMember> {
        val rows = page.optJSONArray("celebrities") ?: return emptyList()
        return (0 until rows.length()).mapNotNull { i ->
            val row = rows.optJSONObject(i) ?: return@mapNotNull null
            val id = row.str("celebrity_id")
            val name = row.str("nickname")
            if (row.optBoolean("is_label") || name.isEmpty() || !actorId.matches(id)) return@mapNotNull null
            CastMember(name, photo(row.str("avatar")), id, row.str("sub_title"))
        }.distinctBy { it.actorId }
    }

    fun profile(page: JSONObject, id: String, card: (JSONObject) -> Series): ActorProfile {
        val info = page.optJSONObject("userInfo")
        require(page.str("person_id").ifEmpty { info?.str("person_id") } == id)
        val rows = page.getJSONArray("videoList")
        val works = (0 until rows.length()).mapNotNull { i ->
            val row = rows.optJSONObject(i) ?: return@mapNotNull null
            val series = card(row)
            if (!VidFormat.isValid(series.id) || series.title.isBlank()) return@mapNotNull null
            ActorWork(series, row.optLong("create_time"), row.optJSONObject("hot_score_data")?.optLong("score") ?: 0L)
        }.distinctBy { it.series.id }
        return ActorProfile(info?.str("description").orEmpty(), works)
    }
}

/** 按访问顺序淘汰，只保存成功的元数据。网络请求和解析不持有缓存锁。 */
internal class CastCache<T>(private val limit: Int, private val clock: () -> Long) {
    private val entries = LinkedHashMap<String, Pair<Long, T>>(limit, 0.75f, true)

    @Synchronized
    fun get(id: String): T? {
        val entry = entries[id] ?: return null
        if (clock() - entry.first in 0L until 15 * 60_000L) return entry.second
        entries.remove(id)
        return null
    }

    @Synchronized
    fun put(id: String, value: T) {
        RequestScope.ensureActive()
        entries[id] = clock() to value
        if (entries.size > limit) entries.remove(entries.keys.first())
    }
}
