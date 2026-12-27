// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

/** 仅保存分集拼图索引。签名地址不持久化，也不进入日志。 */
class SeekStoryboard private constructor(
    val width: Int,
    val height: Int,
    val columns: Int,
    val rows: Int,
    private val count: Int,
    private val intervalMs: Long,
    private val urls: List<String>,
) {
    class Frame(val url: String, val column: Int, val row: Int)

    fun frame(positionMs: Long): Frame {
        val index = (positionMs / intervalMs).coerceIn(0, count - 1L).toInt()
        return Frame(urls[index / (columns * rows)], index % columns, index / columns % rows)
    }

    companion object {
        fun parse(model: JSONObject): SeekStoryboard? {
            val meta = model.optJSONArray("big_thumbs")?.optJSONObject(0) ?: return null
            val width = meta.optInt("img_x_size")
            val height = meta.optInt("img_y_size")
            val columns = meta.optInt("img_x_len")
            val rows = meta.optInt("img_y_len")
            val count = meta.optInt("img_num")
            val interval = (meta.optDouble("interval") * 1000).toLong()
            if (width !in 16..512 || height !in 16..512 || columns !in 1..32 || rows !in 1..32 ||
                count !in 1..100_000 || interval !in 100..60_000 ||
                width * columns > 4096 || height * rows > 4096 ||
                width * columns * height * rows > 4_000_000) return null
            val sheets = 1 + (count - 1) / (columns * rows)
            if (sheets > 32) return null
            val array = meta.optJSONArray("img_urls")
            val urls = List(sheets) { i ->
                val raw = array?.optString(i).orEmpty().ifEmpty {
                    if (sheets == 1) meta.optString("img_url") else ""
                }
                if (raw.length !in 1..4096) return null
                val url = raw.toHttpUrlOrNull() ?: return null
                if (!url.isHttps || !url.host.endsWith(".douyinpic.com") || url.port != 443 ||
                    url.username.isNotEmpty() || url.password.isNotEmpty()) return null
                url.toString()
            }
            return SeekStoryboard(width, height, columns, rows, count, interval, urls)
        }
    }
}
