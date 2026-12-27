// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.LruCache
import android.widget.ImageView

/** 只缓存主题色，不额外持有海报。 */
internal object DetailVisual {
    private val colors = LruCache<String, Int>(64)
    private const val SIDE = 16

    fun tone(key: String, cover: Bitmap): Int {
        colors.get(key)?.let { return it }
        val sample = Bitmap.createScaledBitmap(cover, SIDE, SIDE, true)
        val pixels = IntArray(SIDE * SIDE)
        sample.getPixels(pixels, 0, SIDE, 0, 0, SIDE, SIDE)
        if (sample !== cover) sample.recycle()
        return dominant(pixels).also { colors.put(key, it) }
    }

    // 按色相分组，减弱白色标题、黑边和低饱和背景对主色的影响。
    internal fun dominant(pixels: IntArray): Int {
        val weights = FloatArray(12)
        val hsv = FloatArray(3)
        for ((index, pixel) in pixels.withIndex()) {
            if (Color.alpha(pixel) < 160) continue
            Color.colorToHSV(pixel, hsv)
            if (hsv[1] < .16f || hsv[2] < .15f) continue
            // 边缘更接近海报周围的背景，逐层降低权重，仍保留中央主体的颜色。
            val x = index % SIDE
            val y = index / SIDE
            val edge = minOf(minOf(x, SIDE - 1 - x), minOf(y, SIDE - 1 - y))
            val weight = when (edge) {
                0, 1 -> 3f
                2 -> 2f
                else -> 1f
            }
            weights[((hsv[0] + 15) / 30).toInt() % 12] += hsv[1] * hsv[2] * weight
        }
        val bucket = weights.indices.maxByOrNull { weights[it] } ?: 0
        if (weights[bucket] == 0f) return Color.rgb(39, 61, 88)
        return Color.HSVToColor(floatArrayOf(bucket * 30f, .58f, .39f))
    }

    fun backdrop(color: Int) = GradientDrawable(
        GradientDrawable.Orientation.TR_BL,
        intArrayOf(color, Color.rgb(23, 32, 46), TvStyle.background),
    )

    fun play(context: Context, focused: Boolean) = TvStyle.shape(
        context, if (focused) Color.rgb(255, 149, 88) else Color.rgb(47, 43, 46),
        if (focused) Color.WHITE else TvStyle.accent, 12,
    )
}

/** 封面复用现有加载器，只有当前详情页可以更新背景。 */
internal class DetailPoster(
    context: Context,
    private val key: String,
    private val applyTone: (Int) -> Unit,
) : ImageView(context) {
    override fun setImageBitmap(bitmap: Bitmap?) {
        super.setImageBitmap(bitmap)
        if (bitmap != null && !bitmap.isRecycled && key.isNotBlank()) {
            applyTone(DetailVisual.tone(key, bitmap))
        }
    }
}

/** 仅显示已知的续播位置，不推断此前每一集都已看完。 */
internal class DetailProgressLine(private val fraction: Float, private val thickness: Int) :
    android.graphics.drawable.Drawable() {
    private val paint = android.graphics.Paint().apply { color = TvStyle.accent }
    override fun draw(canvas: android.graphics.Canvas) {
        val left = bounds.left + thickness * 3f
        val bottom = bounds.bottom - thickness * 1.5f
        canvas.drawRect(left, bottom - thickness, left + (bounds.width() - thickness * 6) * fraction, bottom, paint)
    }
    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(filter: android.graphics.ColorFilter?) { paint.colorFilter = filter }
    @Deprecated("兼容旧版 Android")
    override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}
