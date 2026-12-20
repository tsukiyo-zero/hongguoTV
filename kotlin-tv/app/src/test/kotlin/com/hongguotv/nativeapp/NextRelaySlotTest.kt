// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 下一集伴机预创建槽的匹配、升级、过期与清理测试。 */
class NextRelaySlotTest {
    private fun session(
        episodeId: String = "102",
        maxQuality: Int = 720,
        sessionId: String = "sid-1",
        state: NextRelayState = NextRelayState.PREPARING,
        createdAtMs: Long = 1_000,
    ) = NextRelaySession(
        episodeId = episodeId,
        maxQuality = maxQuality,
        requestId = "req-$sessionId",
        sessionId = sessionId,
        host = "192.168.1.2:46521",
        hlsUrl = "http://192.168.1.2:46521/hls/$sessionId/index.m3u8",
        qualityLabel = "720P源",
        state = state,
        createdAtMs = createdAtMs,
    )

    @Test
    fun `匹配的预创建会话可被取出且按集与清晰度隔离`() {
        val slot = NextRelaySlot({ 2_000 })
        val ticket = slot.begin().first
        val preparing = session()
        assertTrue(slot.store(ticket, preparing).stored)
        assertNull(slot.takeMatching("103", 720))
        assertNull(slot.takeMatching("102", 1080))
        assertNotNull(slot.peekFresh("102", 720))
        assertEquals(preparing, slot.takeMatching("102", 720))
        assertNull(slot.takeMatching("102", 720))
    }

    @Test
    fun `准备中会话可升级为就绪且保留同一接管信息`() {
        val slot = NextRelaySlot({ 2_000 })
        val ticket = slot.begin().first
        val preparing = session()
        assertTrue(slot.store(ticket, preparing).stored)
        val ready = preparing.copy(state = NextRelayState.READY)
        assertTrue(slot.upgradeReady(ticket, ready))
        assertTrue(slot.holds(ticket, preparing.sessionId))
        assertEquals(ready, slot.takeMatching("102", 720))
    }

    @Test
    fun `过期会话不可匹配但可取出清理`() {
        val now = longArrayOf(1_000)
        val slot = NextRelaySlot({ now[0] })
        val ticket = slot.begin().first
        val old = session(createdAtMs = 1_000)
        assertTrue(slot.store(ticket, old).stored)
        now[0] = 121_001
        assertNull(slot.peekFresh("102", 720))
        assertNull(slot.takeMatching("102", 720))
        assertEquals(old, slot.takeExpired())
        assertNull(slot.takeExpired())
    }

    @Test
    fun `取消或接管后旧 ticket 不能写入或升级`() {
        val slot = NextRelaySlot({ 2_000 })
        val firstTicket = slot.begin().first
        val first = session(sessionId = "sid-1")
        assertTrue(slot.store(firstTicket, first).stored)
        val taken = slot.takeMatching("102", 720)
        assertEquals(first, taken)
        val late = session(sessionId = "sid-late", state = NextRelayState.READY)
        val result = slot.store(firstTicket, late)
        assertFalse(result.stored)
        assertNull(result.displaced)
        assertFalse(slot.upgradeReady(firstTicket, first.copy(state = NextRelayState.READY)))
        assertNull(slot.takeMatching("102", 720))
    }

    @Test
    fun `新一轮开始和清空都会返回旧会话供停止`() {
        val slot = NextRelaySlot({ 2_000 })
        val ticket = slot.begin().first
        val old = session(sessionId = "sid-old")
        assertTrue(slot.store(ticket, old).stored)
        val (nextTicket, displaced) = slot.begin()
        assertEquals(old, displaced)
        assertTrue(nextTicket > ticket)
        assertNull(slot.takeMatching("102", 720))
        val newer = session(sessionId = "sid-new")
        assertTrue(slot.store(nextTicket, newer).stored)
        assertEquals(newer, slot.clear())
        assertNull(slot.clear())
    }

    @Test
    fun `替换不同会话时返回被替换项且移除只命中持有项`() {
        val slot = NextRelaySlot({ 2_000 })
        val ticket = slot.begin().first
        val first = session(sessionId = "sid-1")
        assertTrue(slot.store(ticket, first).stored)
        val second = session(sessionId = "sid-2")
        val replaced = slot.store(ticket, second)
        assertTrue(replaced.stored)
        assertEquals(first, replaced.displaced)
        assertNull(slot.removeIfHolds(ticket, "sid-1"))
        assertEquals(second, slot.removeIfHolds(ticket, "sid-2"))
        assertNull(slot.removeIfHolds(ticket, "sid-2"))
    }

    @Test
    fun `takeReady只取走就绪且未过期的匹配会话`() {
        val now = longArrayOf(1_000)
        val slot = NextRelaySlot({ now[0] })
        val ticket = slot.begin().first
        val preparing = session(state = NextRelayState.PREPARING)
        assertTrue(slot.store(ticket, preparing).stored)
        assertNull(slot.takeReady("102", 720))
        assertNotNull(slot.peekFresh("102", 720))
        val ready = preparing.copy(state = NextRelayState.READY)
        assertTrue(slot.upgradeReady(ticket, ready))
        assertNull(slot.takeReady("103", 720))
        assertNull(slot.takeReady("102", 1080))
        assertEquals(ready, slot.takeReady("102", 720))
        assertNull(slot.takeReady("102", 720))
        now[0] = 2_000
        val nextTicket = slot.begin().first
        val expired = session(sessionId = "sid-expired", state = NextRelayState.READY, createdAtMs = 1_000)
        assertTrue(slot.store(nextTicket, expired).stored)
        now[0] = 121_001
        assertNull(slot.takeReady("102", 720))
    }
}
