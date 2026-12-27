// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 伴机输出几何策略矩阵（规格 2026-12-08-relay-geometry-unify-design.md §1）。 */
class RelayGeometryTest {
    private fun size(w: Int, h: Int) = RelayGeometry.Size(w, h)

    @Test
    fun `竖屏高超限钳到 608x1080`() {
        assertEquals(size(608, 1080), RelayGeometry.outputSize(1080, 1920))
        assertEquals(size(608, 1080), RelayGeometry.outputSize(1080, 1924)) // 分家形态：607.5 就近取 608
        assertEquals(size(608, 1080), RelayGeometry.outputSize(1088, 1920)) // w_raw=612 就近取 608
        assertEquals(size(608, 1080), RelayGeometry.outputSize(720, 1280)) // 720*1080/1280=607.5
    }

    @Test
    fun `已安全几何透传不缩放`() {
        assertNull(RelayGeometry.outputSize(608, 1080))
        assertNull(RelayGeometry.outputSize(720, 1080))
        assertNull(RelayGeometry.outputSize(576, 1024))
    }

    @Test
    fun `低档宽未对齐就近取整`() {
        assertEquals(size(544, 960), RelayGeometry.outputSize(540, 960)) // 528 距 12 vs 544 距 4
        assertEquals(size(352, 640), RelayGeometry.outputSize(360, 640)) // 平局向下取，不放大
    }

    @Test
    fun `奇数高取偶`() {
        assertEquals(size(608, 1080), RelayGeometry.outputSize(607, 1081)) // 高取偶 + 宽就近
        assertEquals(size(720, 1080), RelayGeometry.outputSize(720, 1081)) // 宽已对齐仅高取偶
    }

    @Test
    fun `正方形按竖屏做宽度对齐`() {
        assertEquals(size(1072, 1080), RelayGeometry.outputSize(1080, 1080)) // 1072/1088 等距平局向下
    }

    @Test
    fun `横屏透传`() {
        assertNull(RelayGeometry.outputSize(1920, 1080))
        assertNull(RelayGeometry.outputSize(1280, 720))
    }

    @Test
    fun `尺寸未知返回 null`() {
        assertNull(RelayGeometry.outputSize(0, 0))
        assertNull(RelayGeometry.outputSize(1080, 0))
        assertNull(RelayGeometry.outputSize(-1, 1920))
    }

    @Test
    fun `目标宽下限保护`() {
        assertEquals(size(16, 8), RelayGeometry.outputSize(4, 8))
    }
}
