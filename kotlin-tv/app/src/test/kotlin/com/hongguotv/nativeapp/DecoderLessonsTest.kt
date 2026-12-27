package com.hongguotv.nativeapp

import org.junit.Assert.*
import org.junit.Test

class DecoderLessonsTest {
    @Test
    fun remembersExactCodecAndSizeAfterTwoFailures() {
        val lessons = DecoderLessons()
        assertNull(lessons.remember("hvc1", 1080, 1920, now = 1_000L))
        assertEquals("hvc1|1080|1920|2|2000", lessons.remember("hvc1", 1080, 1920, now = 2_000L))
        assertTrue(lessons.fails("hvc1", 1080, 1920, now = 2_000L))
        assertFalse(lessons.fails("hvc1", 1920, 1080, now = 2_000L)) // 横屏不受影响
        assertFalse(lessons.fails("avc1", 1080, 1920, now = 2_000L)) // 其他编码不受影响
    }

    @Test
    fun codecNamesNormalizeCaseAndWhitespace() {
        val lessons = DecoderLessons()
        assertNull(lessons.remember(" HVC1 ", 1080, 1920, now = 1_000L))
        assertEquals("hvc1|1080|1920|2|2000", lessons.remember(" HVC1 ", 1080, 1920, now = 2_000L))
        assertTrue(lessons.fails("hvc1", 1080, 1920, now = 2_000L))
    }

    @Test
    fun sizelessVerdictIsIgnored() {
        val lessons = DecoderLessons()
        assertNull(lessons.remember("bytevc1", null, null, now = 1_000L))
        assertNull(lessons.remember("bytevc1", 0, 1080, now = 2_000L))
        assertFalse(lessons.fails("bytevc1", 1920, 1080, now = 2_000L))
        assertFalse(lessons.fails("bytevc1", null, null, now = 2_000L))
    }

    @Test
    fun requiresTwoFailuresWithinWindow() {
        val lessons = DecoderLessons()
        assertNull(lessons.remember("hvc1", 1080, 1920, now = 1_000L))
        assertFalse(lessons.fails("hvc1", 1080, 1920, now = 1_000L))
        assertEquals("hvc1|1080|1920|2|2000", lessons.remember("hvc1", 1080, 1920, now = 2_000L))
        assertTrue(lessons.fails("hvc1", 1080, 1920, now = 2_000L))
        assertFalse(lessons.fails("hvc1", 1920, 1080, now = 2_000L))
    }

    @Test
    fun expiresAfterTwentyFourHours() {
        val lessons = DecoderLessons()
        val day = 24 * 60 * 60 * 1000L
        assertNull(lessons.remember("hvc1", 1080, 1920, now = 0L))
        lessons.remember("hvc1", 1080, 1920, now = 1_000L)
        assertTrue(lessons.fails("hvc1", 1080, 1920, now = 1_000L + day - 1L))
        assertFalse(lessons.fails("hvc1", 1080, 1920, now = 1_000L + day + 1L))
        assertFalse(lessons.fails("hvc1", 1080, 1920, now = -1L)) // 时钟回拨视为过期
    }

    @Test
    fun blankCodecIsIgnored() {
        val lessons = DecoderLessons()
        assertNull(lessons.remember("", 1080, 1920, now = 1_000L))
        assertFalse(lessons.fails("", 1080, 1920, now = 2_000L))
    }

    @Test
    fun restoreFiltersLegacySizelessKeysAndSerializesActive() {
        val lessons = DecoderLessons()
        lessons.restore(setOf("bytevc1", "hvc1|1080|1920|2|1000", "bad|entry"), now = 1_000L)
        assertFalse(lessons.fails("bytevc1", 1920, 1080, now = 2_000L))
        assertTrue(lessons.fails("hvc1", 1080, 1920, now = 2_000L))
        assertEquals(listOf("hvc1|1080|1920|2|1000"), lessons.keys(now = 2_000L).toList())
        lessons.reset()
        assertEquals(0, lessons.size())
    }

    @Test
    fun snapshotRestoresAndResetClears() {
        val lessons = DecoderLessons()
        assertNull(lessons.remember("avc1", 1080, 1920, now = 1_000L))
        lessons.remember("avc1", 1080, 1920, now = 2_000L)
        assertNull(lessons.remember("h264", null, null, now = 3_000L))
        val revived = DecoderLessons().also { it.restore(lessons.keys(now = 3_000L), now = 3_000L) }
        assertTrue(revived.fails("avc1", 1080, 1920, now = 4_000L))
        assertFalse(revived.fails("h264", 720, 1280, now = 4_000L))
        revived.reset()
        assertEquals(0, revived.size())
        assertFalse(revived.fails("avc1", 1080, 1920, now = 4_000L))
    }
}
