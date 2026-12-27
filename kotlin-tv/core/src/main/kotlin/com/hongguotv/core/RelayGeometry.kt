// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

/**
 * 伴机 H.264 输出几何策略：TV 端标签与伴机转码命令共用的唯一权威。
 *
 * 背景：MTK AVC 硬解竖屏 H.264 对非 16 倍数宽度按对齐垃圾列重复渲染（2026-11-28 实机确认：
 * 1080 宽=双幅、718 宽=三幅、720=正常）；同时 Sony BRAVIA 4K GB ATV3（Android 9）的 AVC
 * 硬解宽高独立限制约 1088，输出 720×1280 会触发 Media3 4003 解码失败（2026-12-27 实机确认）。
 * 此前钳制逻辑分散在伴机 file 模式、pipe 模式（遗漏导致 2026-12-08 bytevc2 1080P 源双画面回归）
 * 与 TV 端标签复算三处，现统一为本对象显式计算——不依赖 ffmpeg scale 负值参数「向下/就近取整」
 * 的版本语义，标签与实际输出由同一函数保证一致。
 *
 * 规则（竖屏判定 h≥w，正方形源按竖屏做宽度对齐；「就近」平局向下取，不放大）：
 * - 横屏（h<w）：透传不缩放（沿用 9e884fb 结论）；
 * - 竖屏高 >1080：高钳到 1080，宽按比例缩放后就近取 16 倍数；
 * - 竖屏高 ≤1080：高仅做偶数对齐（yuv420p 奇数高编码失败），宽就近取 16 倍数；
 * - 宽高未知（≤0）：返回 null，伴机侧回退自适应表达式（[FALLBACK_FILTER]）。
 */
object RelayGeometry {
    /** 竖屏安全高度上限：兼容 MTK 宽度对齐与 Sony BRAVIA ATV3 的 AVC 硬解约 1088 上限。 */
    const val MAX_HEIGHT = 1080

    /** 宽度对齐基数（MTK 对齐垃圾列的根因维度）与下限保护。 */
    private const val WIDTH_ALIGN = 16
    private const val MIN_WIDTH = 16

    /** 显式输出几何。 */
    data class Size(val width: Int, val height: Int)

    /**
     * 计算输出几何：需要缩放时返回显式目标尺寸；已安全（无需缩放）或源尺寸未知返回 null。
     */
    fun outputSize(width: Int, height: Int): Size? {
        if (width <= 0 || height <= 0) return null
        if (height < width) return null // 横屏透传
        val targetHeight = minOf(height, MAX_HEIGHT).let { it - (it % 2) } // 高钳 1080 且偶数对齐
        val rawWidth = width.toLong() * targetHeight / height // 高被钳时宽随比例缩放
        val targetWidth = alignWidth(rawWidth)
        if (targetWidth == width && targetHeight == height) return null // 已安全，无需缩放
        return Size(targetWidth, targetHeight)
    }

    /** 就近取 16 倍数（平局向下取、不放大），下限 [MIN_WIDTH]。 */
    private fun alignWidth(raw: Long): Int {
        val base = (raw / WIDTH_ALIGN).toInt()
        val down = base * WIDTH_ALIGN
        val up = (base + 1) * WIDTH_ALIGN
        val chosen = if (raw - down <= up - raw) down else up
        return maxOf(MIN_WIDTH, chosen)
    }

    /**
     * ffmpeg scale 兜底表达式：源尺寸未知时由伴机使用（自适应实际解码尺寸，竖屏高钳 1080、
     * 宽度向下 16 对齐）；TV 端不使用。
     */
    const val FALLBACK_FILTER = "scale=-16:min(ih\\,1080)"
}
