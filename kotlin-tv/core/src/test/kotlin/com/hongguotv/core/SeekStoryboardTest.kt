// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SeekStoryboardTest {
    private val first = "https://a.douyinpic.com/one"
    private val last = "https://b.douyinpic.com/two"
    private fun model() = JSONObject("""{"big_thumbs":[{"img_x_size":136,"img_y_size":240,
        "img_x_len":10,"img_y_len":10,"img_num":156,"interval":1,"img_urls":["$first","$last"]}]}""")

    @Test fun matchesTimestampAndClampsIncompleteLastSheet() {
        val board = requireNotNull(SeekStoryboard.parse(model()))
        fun checkAt(ms: Long, url: String, x: Int, y: Int) {
            val f = board.frame(ms)
            assertEquals(url, f.url)
            assertEquals(x, f.column)
            assertEquals(y, f.row)
        }
        checkAt(-1, first, 0, 0)
        checkAt(32999, first, 2, 3)
        checkAt(99999, first, 9, 9)
        checkAt(100000, last, 0, 0)
        checkAt(Long.MAX_VALUE, last, 5, 5)
    }

    @Test fun rejectsUnsafeOrIncompleteSheets() {
        fun replace(key: String, value: Any) = model().also {
            it.getJSONArray("big_thumbs").getJSONObject(0).put(key, value)
        }
        assertNull(SeekStoryboard.parse(JSONObject()))
        assertNull(SeekStoryboard.parse(replace("img_num", 201)))
        assertNull(SeekStoryboard.parse(replace("interval", 0)))
        assertNull(SeekStoryboard.parse(replace("img_x_len", 999)))
        for (url in listOf("http://a.douyinpic.com/a", "https://fakedouyinpic.com/a", "https://localhost/")) {
            assertNull(SeekStoryboard.parse(JSONObject(model().toString().replace(first, url))))
        }
        assertEquals(1, SeekStoryboard.parse(replace("interval", 0.5))!!.frame(500).column)
    }
}
