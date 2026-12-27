// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CastTest {
    @Test fun comicDirectoryUsesNoWebRequest() {
        val rows = """[{"role":"小雨","name":null,"person_id":"","role_photo_uri":"novel-pic/123","role_intro":"结局"},
            {"role":"真人","name":"演员","person_id":"23","role_intro":"简介"}]"""
        val record = JSONObject().put("actor_info", rows).toString()
        val repository = ContentRepository(okhttp3.OkHttpClient.Builder().addInterceptor {
            error("角色图鉴不应发起网页请求")
        }.build())
        val role = repository.cast(Detail(Series("123", "漫剧"), listOf("1"), record)).single()
        assertEquals("小雨", role.name)
        assertEquals("", role.actorId)
        assertEquals("https://p3-novel.byteimg.com/origin/novel-pic/123", role.photo)
        assertEquals("结局", role.introduction)
        assertTrue(CastParser.roles("损坏").isEmpty())
    }

    @Test fun actorsAndWorksUseIdsNotNames() {
        val page = JSONObject("""{"celebrities":[{"nickname":"演员","celebrity_id":"123","sub_title":"饰 大雨"},
            {"nickname":"演员","celebrity_id":"123"},{"nickname":"标签","celebrity_id":"abc"}]}""")
        assertEquals("饰 大雨", CastParser.actors(page).single().subtitle)
        val profile = JSONObject("""{"person_id":"123","videoList":[
            {"series_id":"1","create_time":1,"hot_score_data":{"score":10},"celebrities":[]},
            {"series_id":"2","create_time":2},{"series_id":"1"}]}""")
        val result = CastParser.profile(profile, "123") { Series(it.str("series_id"), "剧") }
        assertEquals(listOf("2","1"), result.ordered(false).map { it.series.id })
        assertEquals(listOf("1","2"), result.ordered(true).map { it.series.id })
        assertTrue(runCatching { CastParser.profile(profile, "124") { error("不应读取作品") } }.isFailure)
    }
}
