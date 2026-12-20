// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 伴机会话 ID、等待超时、倍速提示和可靠停止队列的纯逻辑测试。 */
class RelayPlaybackStateTest {
    @Test fun `会话 ID 为 32 位十六进制且符合伴机路径约束`() {
        val id = newRelaySessionId()
        assertTrue(id.matches(Regex("[A-Za-z0-9-]{8,64}")))
        assertEquals(id, id.lowercase())
    }

    @Test fun `只有低于当前倍速且连续两次才提示性能不足`() {
        assertFalse(relaySpeedWarning(speed = 1.5f, playbackSpeed = 2f, consecutiveLow = 0))
        assertFalse(relaySpeedWarning(speed = 1.5f, playbackSpeed = 1f, consecutiveLow = 1))
        assertTrue(relaySpeedWarning(speed = 1.5f, playbackSpeed = 2f, consecutiveLow = 1))
        assertFalse(relaySpeedWarning(speed = 0.9f, playbackSpeed = 2f, consecutiveLow = 0))
    }

    @Test fun `排队和准备窗口分别为 120 与 60 秒`() {
        val policy = RelayWaitPolicy()
        assertFalse(policy.expired("QUEUED", elapsedMs = 119_999))
        assertTrue(policy.expired("QUEUED", elapsedMs = 120_000))
        assertFalse(policy.expired("PREPARING", elapsedMs = 59_999))
        assertTrue(policy.expired("STARTING", elapsedMs = 60_000))
        assertFalse(policy.expired("RUNNING", elapsedMs = 3_600_000))
    }

    @Test fun `等待文案显示排队位置和准备阶段`() {
        fun status(phase: RelayPhase, position: Int = 0) = RelaySessionStatus(
            phase = phase,
            ready = false,
            queuePosition = position,
            preparedBytes = 0,
            totalBytes = 0,
            speed = Double.NaN,
            failReason = null,
        )
        assertTrue(relayWaitingText(status(RelayPhase.QUEUED, 2)).contains("前面还有 2 个会话"))
        assertEquals("等待伴机空闲…", relayWaitingText(status(RelayPhase.QUEUED)))
        assertEquals("正在准备伴机转码…", relayWaitingText(status(RelayPhase.PREPARING)))
        assertEquals("正在启动伴机转码…", relayWaitingText(status(RelayPhase.STARTING)))
    }

    @Test fun `只有同集同档位可复用超时会话`() {
        val saved = ReusableRelayWait("episode-1", 1080, "sid-1")
        assertEquals(saved, selectReusableRelayWait(saved, "episode-1", 1080))
        assertNull(selectReusableRelayWait(saved, "episode-2", 1080))
        assertNull(selectReusableRelayWait(saved, "episode-1", 720))
        assertNull(selectReusableRelayWait(null, "episode-1", 1080))
    }

    @Test fun `复用会话仅在终态或不存在时废弃`() {
        val failed = RelaySessionStatus(
            phase = RelayPhase.FAILED,
            ready = false,
            queuePosition = 0,
            preparedBytes = 0,
            totalBytes = 0,
            speed = Double.NaN,
            failReason = "取流失败",
        )
        assertTrue(shouldDiscardReusableWait(200, failed))
        assertTrue(shouldDiscardReusableWait(404, null))
        assertTrue(shouldDiscardReusableWait(410, null))
        assertFalse(shouldDiscardReusableWait(0, null))
        assertFalse(shouldDiscardReusableWait(200, failed.copy(phase = RelayPhase.QUEUED)))
        assertFalse(shouldDiscardReusableWait(200, failed.copy(phase = RelayPhase.RUNNING)))
    }

    @Test fun `停止失败保留待删 ID 并可再次重试`() {
        val attempts = mutableListOf<String>()
        var fail = true
        val pending = java.util.concurrent.ConcurrentHashMap<String, String>()
        val queue = RelayStopQueue(
            execute = { it.run() },
            stop = { _, id ->
                attempts += id
                !fail
            },
            maxAttempts = 1,
            retryDelayMs = 0,
            sleep = {},
            pending = pending,
        )
        queue.enqueue("host:1", "sid-1")
        assertTrue(queue.hasPending("sid-1"))
        fail = false
        queue.retryPending()
        assertFalse(queue.hasPending("sid-1"))
        assertEquals(listOf("sid-1", "sid-1"), attempts)
    }

    @Test fun `基准偏移换算与协议门控`() {
        assertEquals(30_000L, relayBaseOffsetMsOf(30.0))
        assertEquals(0L, relayBaseOffsetMsOf(Double.NaN))
        assertEquals(0L, relayBaseOffsetMsOf(-1.0))
        assertEquals(42_000L, relayEpisodePosition(30_000L, 12_000L))
        assertEquals(12_000L, relayPlayerPosition(30_000L, 42_000L))
        assertEquals(0L, relayPlayerPosition(30_000L, 10_000L))
        assertEquals(2_000L, relayTargetPlayerPosition(28_000L, 30_000L))
        assertTrue(relayShouldSendOffset(3, 1_000L))
        assertFalse(relayShouldSendOffset(3, 0L))
        assertFalse(relayShouldSendOffset(2, 1_000L))
    }

    @Test fun `伴机队列切换换算旧集进度并携带旧会话`() {
        val advance =
            relayQueuedAdvance(
                oldPlayerPositionMs = 5_000,
                episodeDurationMs = 30_000,
                oldBaseOffsetMs = 1_000,
                oldSessionId = "sid-old",
                oldHost = "192.168.1.2:46521",
                nextBaseOffsetMs = 0,
            )
        assertEquals(6_000, advance.oldEpisodePositionMs)
        assertEquals(30_000, advance.oldDurationMs)
        assertEquals("sid-old", advance.oldSessionId)
        assertEquals("192.168.1.2:46521", advance.oldHost)
        assertEquals(0, advance.newBaseOffsetMs)
    }

    @Test fun `伴机队列切换钳制非法位置并忽略空白会话`() {
        val advance =
            relayQueuedAdvance(
                oldPlayerPositionMs = -500,
                episodeDurationMs = 1_000,
                oldBaseOffsetMs = -10,
                oldSessionId = "  ",
                oldHost = "host",
                nextBaseOffsetMs = -5,
            )
        assertEquals(0, advance.oldEpisodePositionMs)
        assertEquals(1_000, advance.oldDurationMs)
        assertNull(advance.oldSessionId)
        assertEquals(0, advance.newBaseOffsetMs)
    }

    @Test fun `下一集伴机准备或入队时抑制速度警告`() {
        assertTrue(shouldSuppressRelaySpeedWarning(prefetchActive = true, slotFresh = false, queuedRelay = false))
        assertTrue(shouldSuppressRelaySpeedWarning(prefetchActive = false, slotFresh = true, queuedRelay = false))
        assertTrue(shouldSuppressRelaySpeedWarning(prefetchActive = false, slotFresh = false, queuedRelay = true))
        assertFalse(shouldSuppressRelaySpeedWarning(prefetchActive = false, slotFresh = false, queuedRelay = false))
    }

    @Test fun `手机扫码留空地址或令牌时沿用电视已有值`() {
        assertEquals(
            RelaySettingsInput("192.168.6.231:46521", "12345678"),
            resolveRelaySettingsInput("", "", "192.168.6.231:46521", "12345678"),
        )
        assertEquals(
            RelaySettingsInput("192.168.6.231:46521", "abcd1234"),
            resolveRelaySettingsInput("  ", " abcd1234 ", "192.168.6.231:46521", "12345678"),
        )
        assertEquals(
            RelaySettingsInput("192.168.6.100:46521", "12345678"),
            resolveRelaySettingsInput(" 192.168.6.100 ", "", "192.168.6.231:46521", "12345678"),
        )
        assertNull(resolveRelaySettingsInput("", "12345678", "", ""))
        assertNull(resolveRelaySettingsInput("bad host", "12345678", "192.168.6.231:46521", "12345678"))
    }
}
