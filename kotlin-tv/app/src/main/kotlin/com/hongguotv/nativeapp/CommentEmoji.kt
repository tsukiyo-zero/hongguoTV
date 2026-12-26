// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Paint
import android.graphics.drawable.BitmapDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ImageSpan
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray

/** 评论和弹幕共享同一份编号表，按需加载，缓存最多 53 张原图。 */
class CommentEmoji(private val context: Context) {
    companion object {
        private val names = listOf(
            "微笑", "偷笑", "笑", "什么", "害羞", "爱慕",
            "飞吻", "奸笑", "尬笑", "思考", "撇嘴", "做鬼脸",
            "酷", "翻白眼", "惊呆", "震惊", "送心", "委屈",
            "快哭了", "笑哭", "哭", "大笑", "舔屏", "怒",
            "捂脸", "吐", "恐惧", "抓狂", "敬礼", "石化",
            "OK", "赞", "爱心", "伤心", "KISS", "懂了",
            "探究", "重拳出击", "吃瓜", "盯", "你细品", "赶稿中",
            "注意", "饱了", "码住", "学会了", "顶帖", "求爆更",
            "求关注", "爽", "鼓掌", "没看够", "送花",
        ).mapIndexed { index, name -> name to (index + 1) }.toMap()
        private val pattern = Regex("""(?:\[|［|【)([^\[［【\]］】]{1,20})(?:\]|］|】)""")
        private val cache = ConcurrentHashMap<Int, Bitmap>()
    }

    private fun image(id: Int): Bitmap? = cache[id] ?: runCatching {
        context.assets.open("comment_emoji/$id.webp").use { BitmapFactory.decodeStream(it) }
    }.getOrNull()?.let { cache.putIfAbsent(id, it) ?: it }

    private inline fun visit(text: String, found: (Int, Int, Bitmap) -> Unit) {
        if ('[' !in text && '［' !in text && '【' !in text) return
        for (match in pattern.findAll(text)) {
            val id = names[match.groupValues[1]] ?: continue
            val bitmap = image(id) ?: continue
            found(match.range.first, match.range.last + 1, bitmap)
        }
    }

    // 在读取页面的工作线程预热，不在滚动绘制时解码。
    fun prepare(rows: JSONArray, field: String) {
        for (i in 0 until rows.length()) {
            visit(rows.optJSONObject(i)?.optString(field).orEmpty()) { _, _, _ -> }
        }
    }

    fun render(text: String, size: Float): CharSequence {
        val result = SpannableStringBuilder(text)
        visit(text) { start, end, bitmap ->
            val drawable = BitmapDrawable(context.resources, bitmap).apply {
                setBounds(0, 0, size.toInt(), size.toInt())
            }
            result.setSpan(ImageSpan(drawable, ImageSpan.ALIGN_BOTTOM), start, end,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return result
    }

    internal fun layout(text: String, paint: Paint): BulletLine {
        val parts = mutableListOf<BulletPart>()
        var width = 0f
        var cursor = 0
        fun appendText(end: Int) {
            if (end <= cursor) return
            val value = text.substring(cursor, end)
            parts.add(BulletPart(width, value, null))
            width += paint.measureText(value)
        }
        visit(text) { start, end, bitmap ->
            appendText(start)
            parts.add(BulletPart(width, "", bitmap))
            width += paint.textSize
            cursor = end
        }
        appendText(text.length)
        return BulletLine(width, parts.toTypedArray())
    }
}

internal class BulletPart(val offset: Float, val text: String, val bitmap: Bitmap?)
internal class BulletLine(val width: Float, val parts: Array<BulletPart>)
