// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.SharedPreferences

/** 解码失败学习记录的持久化格式与旧版迁移，集中在这里便于单测。 */
internal object LessonStorage {
    const val STORE_V1 = "native-decoder-lessons-v1"
    const val STORE_V2 = "native-decoder-lessons-v2"

    private fun lessonKey(mode: DecoderMode) = "failures-${mode.name}"

    fun readV2(store: SharedPreferences, mode: DecoderMode): Set<String> =
        store.getStringSet(lessonKey(mode), emptySet()).orEmpty()

    fun readV1(store: SharedPreferences, mode: DecoderMode): Set<String> =
        store.getStringSet(lessonKey(mode), emptySet()).orEmpty()

    fun writeV2(store: SharedPreferences, mode: DecoderMode, keys: Set<String>) {
        store.edit().putStringSet(lessonKey(mode), keys).apply()
    }

    fun removeV1(store: SharedPreferences, mode: DecoderMode) {
        store.edit().remove(lessonKey(mode)).apply()
    }

    /** v1 记录无次数/时间戳且可能含无尺寸键，一律丢弃后从干净状态重新学习。 */
    @Suppress("UNUSED_PARAMETER")
    fun migrate(legacy: Set<String>, now: Long): Set<String> = emptySet()

    fun activeLessonKeys(store: SharedPreferences, mode: DecoderMode, now: Long): List<String> =
        readV2(store, mode).filter { entry ->
            val parts = entry.split("|")
            parts.size == 5 && parts[1].toIntOrNull() != null && parts[2].toIntOrNull() != null &&
                parts[3].toIntOrNull() != null &&
                parts[4].toLongOrNull()?.let { now >= it && now - it <= DecoderLessons.WINDOW_MS } == true
        }.sorted()
}
