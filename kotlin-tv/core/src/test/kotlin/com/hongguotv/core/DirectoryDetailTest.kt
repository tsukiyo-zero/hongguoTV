package com.hongguotv.core

import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class DirectoryDetailTest {
    private val repository = ContentRepository()
    private val series = Series("123", "测试剧", "封面", "简介")

    @Test
    fun validDirectorySkipsWebAndKeepsCard() {
        val episodes = listOf("22", "11")
        val detail = repository.resolveDetail(series, episodes) { error("不应请求网页") }
        assertEquals(Detail(series, episodes), detail)
    }

    @Test
    fun missingTitleAndUnavailableWebKeepDirectory() {
        val card = Series("123", "")
        val detail = repository.resolveDetail(card, listOf("11")) { throw IOException("页面没有内容数据") }
        assertEquals(Detail(card, listOf("11")), detail)
    }

    @Test
    fun invalidDirectoryUsesWholeWebListWithoutShiftingEpisodes() {
        for (ids in listOf(emptyList(), listOf("11", "", "33"), listOf("11", "11"))) {
            val detail = repository.resolveDetail(series, ids) {
                JSONObject().put("series_name", "测试剧").put("vid_list", JSONArray(listOf("1", "2", "3")))
            }
            assertEquals(listOf("1", "2", "3"), detail.episodes)
        }
    }

    @Test(expected = IOException::class)
    fun previewIdsCannotReplaceFullDirectory() {
        repository.resolveDetail(series, emptyList()) {
            JSONObject().put("vid_list", JSONArray(listOf("v1_preview")))
        }
    }
}
