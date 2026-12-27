package com.hongguotv.nativeapp

import org.junit.Assert.*
import org.junit.Test

/** 解码失败经验持久化格式与迁移测试（不含 Android 依赖）。 */
class CodecCapabilitiesStoreTest {
    @Test
    fun migratesLegacyV1ByDroppingSizelessKeys() {
        val legacy = setOf("bytevc1", "hvc1|1080|1920")
        assertEquals(setOf<String>(), LessonStorage.migrate(legacy, now = 1_000L))
    }

    @Test
    fun serializesV2RecordsAndRestores() {
        val lessons = DecoderLessons()
        assertNull(lessons.remember("hvc1", 1080, 1920, now = 1_000L))
        val serialized = lessons.remember("hvc1", 1080, 1920, now = 2_000L)!!
        assertEquals("hvc1|1080|1920|2|2000", serialized)
        val revived = DecoderLessons().also { it.restore(setOf(serialized), now = 3_000L) }
        assertTrue(revived.fails("hvc1", 1080, 1920, now = 3_000L))
        assertFalse(revived.fails("hvc1", 1920, 1080, now = 3_000L))
        assertEquals(setOf(serialized), revived.keys(now = 3_000L))
    }
}
