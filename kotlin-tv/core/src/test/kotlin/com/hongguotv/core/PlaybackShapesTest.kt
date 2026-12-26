// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 形态（路径 × 签名）记忆：顺序、恢复、成功与失败降级。 */
class PlaybackShapesTest {
    private val getV5 = PlaybackShape(PlaybackPath.GET_VIDEO_TAB, PlaybackSigner.V5)
    private val playerV5 = PlaybackShape(PlaybackPath.POST_PLAYER, PlaybackSigner.V5)
    private val v1Argus = PlaybackShape(PlaybackPath.POST_V1, PlaybackSigner.ARGUS)

    @After
    fun reset() {
        PlaybackShapeMemory.restore(null)
        PlaybackShapeMemory.onChange = null
    }

    @Test
    fun coversAllPathAndSignerCombinations() {
        // 5 种形态：preload 只用 v5，其余 4 条路径各有 v5/argus 两版。
        assertEquals(9, PlaybackShape.all.size)
        assertEquals(PlaybackShape.all.size, PlaybackShape.all.map { it.label }.toSet().size)
        PlaybackPath.entries.forEach { path ->
            PlaybackSigner.entries.forEach { signer ->
                // preload 形态只走 v5 签名器，其余路径两种签名都保留。
                if (path == PlaybackPath.POST_PRELOAD && signer == PlaybackSigner.ARGUS) return@forEach
                assertTrue(
                    "missing ${path.label}-${signer.label}",
                    PlaybackShape.all.contains(PlaybackShape(path, signer)),
                )
            }
        }
    }

    @Test
    fun defaultOrderStartsWithRecentlyVerifiedCombination() {
        PlaybackShapeMemory.restore(null)
        val order = PlaybackShapeMemory.order()
        // 优先能返回完整清晰度阶梯的 preload / video_tab，单集 video_model 仅作兜底。
        assertEquals(PlaybackShape(PlaybackPath.POST_PRELOAD, PlaybackSigner.V5), order.first())
        assertEquals(PlaybackShape(PlaybackPath.GET_VIDEO_TAB, PlaybackSigner.V5), order[1])
        assertEquals(PlaybackShape.all.size, order.size)
    }

    @Test
    fun preferredShapeMovesToFront() {
        PlaybackShapeMemory.restore(v1Argus)
        assertEquals(v1Argus, PlaybackShapeMemory.order().first())
    }

    @Test
    fun limitedSinglePreferenceYieldsToFullLadderShapes() {
        val limited = PlaybackShape(PlaybackPath.POST_VIDEO_MODEL, PlaybackSigner.V5)
        PlaybackShapeMemory.restore(limited)
        val order = PlaybackShapeMemory.order()
        assertEquals(PlaybackShape(PlaybackPath.POST_PRELOAD, PlaybackSigner.V5), order.first())
        assertEquals(PlaybackShape(PlaybackPath.GET_VIDEO_TAB, PlaybackSigner.V5), order[1])
        assertTrue(order.indexOf(limited) > 1)
    }

    @Test
    fun successUpdatesPreferenceAndNotifiesOnce() {
        var changes = 0
        PlaybackShapeMemory.onChange = { changes++ }
        PlaybackShapeMemory.success(playerV5)
        PlaybackShapeMemory.success(playerV5)
        assertEquals(1, changes)
        assertEquals(playerV5, PlaybackShapeMemory.current())
    }

    @Test
    fun repeatedFailureClearsPreference() {
        PlaybackShapeMemory.restore(playerV5)
        PlaybackShapeMemory.failure(playerV5)
        assertEquals(playerV5, PlaybackShapeMemory.current())
        PlaybackShapeMemory.failure(playerV5)
        assertNull(PlaybackShapeMemory.current())
    }

    @Test
    fun successResetsFailureCounters() {
        PlaybackShapeMemory.restore(playerV5)
        PlaybackShapeMemory.failure(playerV5)
        PlaybackShapeMemory.success(playerV5)
        PlaybackShapeMemory.failure(playerV5)
        assertEquals(playerV5, PlaybackShapeMemory.current())
    }

    @Test
    fun parseRoundTripsLabels() {
        PlaybackShape.all.forEach { assertEquals(it, PlaybackShape.parse(it.label)) }
        assertNull(PlaybackShape.parse("unknown"))
        assertNull(PlaybackShape.parse(null))
        // 旧版只存了路径名，解析不出来的按「无记忆」处理。
        assertNull(PlaybackShape.parse("POST_PLAYER"))
    }
}
