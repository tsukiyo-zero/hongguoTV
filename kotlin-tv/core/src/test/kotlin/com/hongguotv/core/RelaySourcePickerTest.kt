// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RelaySourcePickerTest {
    private fun rendition(quality: Int, codec: String) =
        Rendition(quality, codec, 1080, 1920, "https://example.invalid/$codec-$quality", null)

    @Test
    fun `bytevc2 优先于 ladder 其他档`() {
        val raw = listOf(rendition(720, "bytevc2"), rendition(1080, "bytevc1"))
        val ladder = listOf(rendition(1080, "bytevc1"))
        assertEquals("bytevc2", RelaySourcePicker.pick(raw, ladder)?.codec)
    }

    @Test
    fun `无 bytevc2 时回退 ladder 最高档`() {
        val ladder = listOf(rendition(540, "bytevc1"), rendition(1080, "bytevc1"))
        val picked = RelaySourcePicker.pick(emptyList(), ladder)
        assertEquals(1080, picked?.quality)
        assertEquals("bytevc1", picked?.codec)
    }

    @Test
    fun `两级全空返回 null`() {
        assertNull(RelaySourcePicker.pick(emptyList(), emptyList()))
        assertNull(
            RelaySourcePicker.pick(
                listOf(rendition(720, "bytevc2").copy(url = "")),
                listOf(rendition(1080, "bytevc1").copy(url = "")),
            ),
        )
    }

    @Test
    fun `codec 大小写与 bvc2 别名归一`() {
        val raw = listOf(rendition(720, "BVC2"))
        assertEquals("BVC2", RelaySourcePicker.pick(raw, emptyList())?.codec)
    }

    @Test
    fun `caps 缺字段视为仅 bytevc2`() {
        assertTrue(RelaySourcePicker.capsAllow(null, "bytevc2"))
        assertFalse(RelaySourcePicker.capsAllow(null, "bytevc1"))
        // 明确空 caps：ffmpeg 能力探测失败，什么都不支持。
        assertFalse(RelaySourcePicker.capsAllow(emptyList(), "bytevc2"))
        assertTrue(RelaySourcePicker.capsAllow(listOf("bytevc2", "bytevc1"), "ByteVC1"))
    }

    @Test
    fun `caps 按解码家族判定而非标签等值`() {
        // h264/avc* 任何 ffmpeg 均可解，不需要 caps 登记（此前误判「伴机版本过旧」）。
        assertTrue(RelaySourcePicker.capsAllow(listOf("bytevc2"), "h264"))
        assertTrue(RelaySourcePicker.capsAllow(listOf("bytevc2"), "avc1"))
        // hvc1/hev1 与 bytevc1 同属 HEVC 家族，caps=bytevc1 即放行。
        assertTrue(RelaySourcePicker.capsAllow(listOf("bytevc1"), "hvc1"))
        assertTrue(RelaySourcePicker.capsAllow(listOf("bytevc2", "bytevc1"), "hev1"))
        // 只有 VVC 解码器时 HEVC 家族仍拒绝。
        assertFalse(RelaySourcePicker.capsAllow(listOf("bytevc2"), "hvc1"))
        // 只有 HEVC 解码器时 VVC 仍拒绝。
        assertFalse(RelaySourcePicker.capsAllow(listOf("bytevc1"), "bvc2"))
        // 老伴机（caps 缺失）不放行 h264——其仅支持 VVC 管线。
        assertFalse(RelaySourcePicker.capsAllow(null, "h264"))
        // 明确空 caps：探测失败，AVC 也拒绝。
        assertFalse(RelaySourcePicker.capsAllow(emptyList(), "h264"))
    }

    @Test
    fun `会话标签白名单覆盖三家族`() {
        for (label in listOf("bytevc2", "bvc2", "bytevc1", "hvc1", "h264", "avc1"))
            assertTrue(label in RelaySourcePicker.KNOWN_CODEC_LABELS)
        assertFalse("未知标签不放行：", "vp9" in RelaySourcePicker.KNOWN_CODEC_LABELS)
    }
}
