# 解码学习记录误杀与竖屏伴机输出几何修复实施计划

> **For Claude:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task.

**Goal:** 消除无尺寸解码失败记录对横屏剧集的全编码误杀，把竖屏伴机输出高度降到 Sony BRAVIA ATV3 可硬解的安全域，并让播放失败时仍可从外层设置开关伴机与重置能力记录。

**Architecture:** 在 app 层把 `DecoderLessons` 改为「仅精确尺寸 + 24 小时内 2 次失败 + 24 小时过期」的持久化模型，并升级 `CodecCapabilities` 到 v2 存储；在 core 层把 `RelayGeometry` 竖屏上限由 1280 降到 1080，TV 端标签与伴机 ffmpeg 转码共用同一函数，无需协议改动；外层「设置 → 播放」复用伴机弹窗与抽出的重置函数。诊断补出解码模式与命中学习记录键。

**Tech Stack:** Kotlin（JVM + Android）、JUnit 4、Gradle 8.14.3、Media3；分支 `fix-decoder-lessons-and-relay-geometry`。

**Spec:** `docs/superpowers/specs/2026-12-27-decoder-lessons-and-relay-geometry-design.md`

---

### Task 1: 竖屏伴机输出上限降到 1080

**Files:**
- Modify: `kotlin-tv/core/src/test/kotlin/com/hongguotv/core/RelayGeometryTest.kt`
- Modify: `kotlin-tv/core/src/main/kotlin/com/hongguotv/core/RelayGeometry.kt`
- Modify: `relay/backend/src/test/kotlin/com/hongguotv/relay/SessionTest.kt`（同步输出几何与码率档位期望）

**Step 1: 写失败测试**

把 `RelayGeometryTest.kt` 中 `竖屏高超限钳到 720x1280` 与 `已安全几何透传不缩放` 改为：

```kotlin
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
```

**Step 2: 运行测试确认失败**

Run: `cd kotlin-tv && ./gradlew :core:test --tests com.hongguotv.core.RelayGeometryTest`
Expected: FAIL，`expected:<608x1080> but was:<720x1280>`

**Step 3: 实现最小修改**

`RelayGeometry.kt`：
- `const val MAX_HEIGHT = 1080`（原 1280）
- 更新类注释：说明 Sony BRAVIA 4K GB ATV3（Android 9）AVC 硬解宽/高独立限制约 1088，720×1280 伴机输出触发 Media3 `ERROR_CODE_DECODING_FAILED (4003)`；1080 为兼容 MTK 与 Sony 的安全上限。
- `FALLBACK_FILTER = "scale=-16:min(ih\\,1080)"`。

**Step 4: 运行测试确认通过**

Run: `cd kotlin-tv && ./gradlew :core:test --tests com.hongguotv.core.RelayGeometryTest`
Expected: PASS

**Step 5: 提交**

```bash
git add kotlin-tv/core/src/main/kotlin/com/hongguotv/core/RelayGeometry.kt kotlin-tv/core/src/test/kotlin/com/hongguotv/core/RelayGeometryTest.kt
git commit -m "fix: 将伴机竖屏输出高度上限降到 1080" -m "Sony BRAVIA ATV3 的 AVC 硬解宽高独立限约 1088，720x1280 伴机输出触发 4003；改为 608x1080 并同步自适应兜底表达式。"
```

---

### Task 2: DecoderLessons 禁止 sizeless、2 次阈值与 24 小时过期

**Files:**
- Modify: `kotlin-tv/app/src/test/kotlin/com/hongguotv/nativeapp/DecoderLessonsTest.kt`
- Modify: `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/DecoderLessons.kt`

**Step 1: 写失败测试**

替换 `DecoderLessonsTest.kt` 中 `sizelessVerdictCoversWholeCodec`、`snapshotRestoresAndResetClears`，并新增阈值/过期用例：

```kotlin
@Test
fun sizelessVerdictIsIgnored() {
    val lessons = DecoderLessons()
    assertNull(lessons.remember("bytevc1", null, null))
    assertNull(lessons.remember("bytevc1", 0, 1080))
    assertFalse(lessons.fails("bytevc1", 1920, 1080))
    assertFalse(lessons.fails("bytevc1", null, null))
}

@Test
fun requiresTwoFailuresWithinWindow() {
    val lessons = DecoderLessons()
    assertNull(lessons.remember("hvc1", 1080, 1920, now = 1_000L))
    assertFalse(lessons.fails("hvc1", 1080, 1920, now = 1_000L))
    assertEquals("hvc1|1080|1920", lessons.remember("hvc1", 1080, 1920, now = 2_000L))
    assertTrue(lessons.fails("hvc1", 1080, 1920, now = 2_000L))
    assertFalse(lessons.fails("hvc1", 1920, 1080, now = 2_000L))
}

@Test
fun expiresAfterTwentyFourHours() {
    val lessons = DecoderLessons()
    val day = 24 * 60 * 60 * 1000L
    lessons.remember("hvc1", 1080, 1920, now = 0L)
    lessons.remember("hvc1", 1080, 1920, now = 1_000L)
    assertTrue(lessons.fails("hvc1", 1080, 1920, now = day - 1L))
    assertFalse(lessons.fails("hvc1", 1080, 1920, now = day + 1L))
    assertFalse(lessons.fails("hvc1", 1080, 1920, now = -1L)) // 时钟回拨视为过期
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
```

同步调整 `remembersExactCodecAndSize`、`codecNamesNormalizeCaseAndWhitespace`、`snapshotRestoresAndResetClears` 中的 `remember(...)` 为连续两次调用（带递增 `now`），`restore` 传 `now = 1_000L`、`fails` 传 `now = 2_000L`。

**Step 2: 运行测试确认失败**

Run: `cd kotlin-tv && ./gradlew :app:testDebugUnitTest --tests com.hongguotv.nativeapp.DecoderLessonsTest`
Expected: FAIL（编译或断言失败：现有签名无 `now` 且 sizeless 仍生效）

**Step 3: 实现**

`DecoderLessons.kt` 完整实现（中文注释）：

```kotlin
// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

/**
 * 运行期解码失败经验：只记录「编解码器宣称支持但实际解不了」的精确 codec + 宽高组合。
 *
 * 一次瞬态失败不永久屏蔽；同一尺寸在 24 小时窗口内累计两次才生效，且过期自动失效。
 * 禁止无尺寸记录，避免一条记录覆盖整个编码、误杀横屏剧集。
 */
internal class DecoderLessons {
    private data class Record(var count: Int, var lastFailedAt: Long)

    private val pending = HashMap<String, Record>()
    private val active = HashMap<String, Record>()

    companion object {
        internal const val WINDOW_MS = 24 * 60 * 60 * 1000L
        private const val THRESHOLD = 2
    }

    fun key(codec: String, width: Int?, height: Int?): String? {
        val normalized = codec.trim().lowercase()
        if (normalized.isEmpty()) return null
        if (width == null || height == null || width <= 0 || height <= 0) return null
        return "$normalized|$width|$height"
    }

    /** 累计一次失败；仅在窗口内达到阈值时返回正式记录键供持久化。 */
    fun remember(codec: String, width: Int?, height: Int?, now: Long = System.currentTimeMillis()): String? {
        val exact = key(codec, width, height) ?: return null
        val target = active[exact] ?: pending.getOrPut(exact) { Record(0, now) }
        if (now - target.lastFailedAt > WINDOW_MS || now < target.lastFailedAt) {
            target.count = 1
        } else {
            target.count++
        }
        target.lastFailedAt = now
        if (target.count < THRESHOLD) return null
        active[exact] = target
        pending.remove(exact)
        return "$exact|${target.count}|${target.lastFailedAt}"
    }

    fun fails(codec: String, width: Int?, height: Int?, now: Long = System.currentTimeMillis()): Boolean {
        val exact = key(codec, width, height) ?: return false
        val record = active[exact] ?: return false
        return now >= record.lastFailedAt && now - record.lastFailedAt <= WINDOW_MS
    }

    /** 序列化未过期记录；格式 codec|宽|高|次数|最近失败毫秒。 */
    fun keys(now: Long = System.currentTimeMillis()): Set<String> =
        active.entries
            .filter { (_, record) -> now >= record.lastFailedAt && now - record.lastFailedAt <= WINDOW_MS }
            .map { (exact, record) -> "$exact|${record.count}|${record.lastFailedAt}" }
            .toSet()

    fun restore(keys: Set<String>, now: Long = System.currentTimeMillis()) {
        active.clear()
        pending.clear()
        for (entry in keys) {
            // 格式 codec|宽|高|次数|最近失败毫秒
            val parts = entry.split("|")
            if (parts.size != 5) continue // 忽略无尺寸或无时间的旧键
            val width = parts[1].toIntOrNull() ?: continue
            val height = parts[2].toIntOrNull() ?: continue
            val count = parts[3].toIntOrNull() ?: continue
            val lastFailedAt = parts[4].toLongOrNull() ?: continue
            if (width <= 0 || height <= 0) continue
            active["${parts[0]}|$width|$height"] = Record(count.coerceAtLeast(THRESHOLD), lastFailedAt)
        }
    }

    fun reset() {
        active.clear()
        pending.clear()
    }

    fun size(now: Long = System.currentTimeMillis()) = keys(now).size
}
```

**Step 4: 运行测试确认通过**

Run: `cd kotlin-tv && ./gradlew :app:testDebugUnitTest --tests com.hongguotv.nativeapp.DecoderLessonsTest`
Expected: PASS

**Step 5: 提交**

```bash
git add kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/DecoderLessons.kt kotlin-tv/app/src/test/kotlin/com/hongguotv/nativeapp/DecoderLessonsTest.kt
git commit -m "fix: 解码失败学习记录改为精确尺寸加次数阈值与过期" -m "禁止无尺寸记录覆盖整个编码，避免一次瞬态失败永久屏蔽横屏；24 小时窗口内累计两次才生效并自动过期。"
```

---

### Task 3: CodecCapabilities 升级 v2 持久化与迁移

**Files:**
- Modify: `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/CodecCapabilities.kt`
- Create: `kotlin-tv/app/src/test/kotlin/com/hongguotv/nativeapp/CodecCapabilitiesStoreTest.kt`

**Step 1: 写失败测试**

新增纯 JVM 测试覆盖序列化/迁移（不依赖 Android 类）：

```kotlin
package com.hongguotv.nativeapp

import org.junit.Assert.*
import org.junit.Test

class CodecCapabilitiesStoreTest {
    @Test
    fun migratesLegacyV1ByDroppingSizelessKeys() {
        val legacy = setOf("bytevc1", "hvc1|1080|1920")
        val migrated = LessonStorage.migrate(legacy, now = 1_000L)
        assertEquals(setOf(), migrated)
    }

    @Test
    fun serializesV2RecordsAndRestores() {
        val lessons = DecoderLessons()
        lessons.remember("hvc1", 1080, 1920, now = 1_000L)
        val serialized = lessons.remember("hvc1", 1080, 1920, now = 2_000L)!!
        val revived = DecoderLessons().also { it.restore(setOf(serialized), now = 3_000L) }
        assertTrue(revived.fails("hvc1", 1080, 1920, now = 3_000L))
        assertFalse(revived.fails("hvc1", 1920, 1080, now = 3_000L))
    }
}
```

**Step 2: 运行测试确认失败**

Run: `cd kotlin-tv && ./gradlew :app:testDebugUnitTest --tests com.hongguotv.nativeapp.CodecCapabilitiesStoreTest`
Expected: FAIL，`Unresolved reference: LessonStorage`

**Step 3: 实现**

新建 `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/LessonStorage.kt`（抽象与 @salt 无关，纯 Kotlin 对象，便于测试与复用）：

```kotlin
// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

/** 解码失败学习记录的持久化格式与旧版迁移，集中在这里便于单测。 */
internal object LessonStorage {
    const val STORE_V1 = "native-decoder-lessons-v1"
    const val STORE_V2 = "native-decoder-lessons-v2"
    private fun lessonKey(mode: DecoderMode) = "failures-${mode.name}"

    fun readV2(store: android.content.SharedPreferences, mode: DecoderMode): Set<String> =
        store.getStringSet(lessonKey(mode), emptySet()).orEmpty()

    fun writeV2(store: android.content.SharedPreferences, mode: DecoderMode, keys: Set<String>) {
        store.edit().putStringSet(lessonKey(mode), keys).apply()
    }

    fun removeV1(store: android.content.SharedPreferences, mode: DecoderMode) {
        store.edit().remove(lessonKey(mode)).apply()
    }

    /** v1 记录无次数/时间戳且可能含无尺寸键，一律丢弃后从干净状态重新学习。 */
    fun migrate(legacy: Set<String>, now: Long): Set<String> = emptySet()

    fun activeLessonKeys(store: android.content.SharedPreferences, mode: DecoderMode, now: Long): List<String> =
        readV2(store, mode).filter { entry ->
            val parts = entry.split("|")
            parts.size == 5 && parts[1].toIntOrNull() != null && parts[2].toIntOrNull() != null &&
                parts[3].toIntOrNull() != null &&
                parts[4].toLongOrNull()?.let { now >= it && now - it <= DecoderLessons.WINDOW_MS } == true
        }.sorted()
}
```

把 `DecoderLessons.WINDOW_MS` 改为 `internal const val WINDOW_MS` 供复用（DRY）。

`CodecCapabilities.kt` 修改：
- `init()`：使用 `LessonStorage.STORE_V2`；若 v2 无记录且 v1 存在，调用 `LessonStorage.migrate` 并写回 v2、删除 v1；按模式 `restore(keys, now)`。
- `lessonKey(mode)` 删除，统一委托 `LessonStorage`；`prefs` 仍指向 v2。
- `learnFailure()`：`val key = records.remember(codec, width, height) ?: return false`，持久化 `LessonStorage.writeV2(prefs!!, mode, records.keys())`；日志输出键。
- `supports()`：`lessons.getValue(mode).fails(codec, width, height)` 使用默认当前时间。
- `resetLearned()`：清空内存，删除 v2 与遗留 v1 的 `failures-*` 键及旧 `failures` 键。
- `activeLessonKeys(mode)`：返回 `LessonStorage.activeLessonKeys(prefs ?: return emptyList(), mode, System.currentTimeMillis())`。

**Step 4: 运行测试确认通过**

Run: `cd kotlin-tv && ./gradlew :app:testDebugUnitTest --tests com.hongguotv.nativeapp.CodecCapabilitiesStoreTest --tests com.hongguotv.nativeapp.DecoderLessonsTest`
Expected: PASS

**Step 5: 提交**

```bash
git add kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/LessonStorage.kt kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/CodecCapabilities.kt kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/DecoderLessons.kt kotlin-tv/app/src/test/kotlin/com/hongguotv/nativeapp/CodecCapabilitiesStoreTest.kt
git commit -m "fix: 解码学习记录存储升级到 v2 并丢弃旧版无尺寸记录" -m "统一持久化格式与迁移逻辑，修复升级后旧 sizeless 键继续屏蔽横屏的问题。"
```

---

### Task 4: 诊断行输出解码模式与命中的学习记录

**Files:**
- Modify: `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/CodecCapabilities.kt`
- Modify: `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/MainActivity.kt:5270-5320`
- Modify: `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/QualityDiagnostics.kt:62-96`
- Modify: `kotlin-tv/app/src/test/kotlin/com/hongguotv/nativeapp/QualityDiagnosticsTest.kt`

**Step 1: 写失败测试**

在 `QualityDiagnosticsTest.kt` 增加：

```kotlin
@Test
fun decoderDiagnosticLineIncludesModeAndLessonKeys() {
    val line = QualityDiagnostics.decoderLine(DecoderMode.AUTO, listOf("hvc1|1080|1920|2|1000"))
    assertEquals("解码 自动 · 失败经验 hvc1|1080|1920", line)
    assertNull(QualityDiagnostics.decoderLine(DecoderMode.AUTO, emptyList()))
}
```

**Step 2: 运行测试确认失败**

Run: `cd kotlin-tv && ./gradlew :app:testDebugUnitTest --tests com.hongguotv.nativeapp.QualityDiagnosticsTest`
Expected: FAIL，`Unresolved reference: decoderLine`

**Step 3: 实现**

`QualityDiagnostics.kt` 增加纯函数：

```kotlin
/** 只读诊断行：解码模式与当前生效的失败经验键，不含地址或凭据。 */
fun decoderLine(mode: DecoderMode, lessonKeys: List<String>): String? {
    if (lessonKeys.isEmpty()) return null
    val keys = lessonKeys.map { it.substringBeforeLast("|").substringBeforeLast("|") }.distinct().take(3)
    return "解码 ${mode.label} · 失败经验 ${keys.joinToString(",")}"
}
```

`MainActivity.playerFailure()` 在 `lastPlaybackDetail = diagnosticDetail(problem)` 后拼接：

```kotlin
val decoderLine = QualityDiagnostics.decoderLine(
    DecoderMode.read(decoderPrefs),
    CodecCapabilities.activeLessonKeys(DecoderMode.read(decoderPrefs)),
)
lastPlaybackDetail = listOfNotNull(diagnosticDetail(problem), decoderLine).joinToString(" · ").ifEmpty { null }
```

`QualityDiagnostics.snapshot()` 的 `sources` 末尾追加 `decoderLine(DecoderMode.read(...), CodecCapabilities.activeLessonKeys(...))` 非空时的一行（调用方已有 `decoder` 参数时仅在右侧面板重复提示失败经验，避免重复显示模式）。

**Step 4: 运行测试确认通过**

Run: `cd kotlin-tv && ./gradlew :app:testDebugUnitTest --tests com.hongguotv.nativeapp.QualityDiagnosticsTest`
Expected: PASS

**Step 5: 提交**

```bash
git add kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/QualityDiagnostics.kt kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/MainActivity.kt kotlin-tv/app/src/test/kotlin/com/hongguotv/nativeapp/QualityDiagnosticsTest.kt
git commit -m "feat: 诊断面板展示解码模式与生效的失败经验" -m "让错误页截图可直接看出是否命中学习记录，便于定位横屏误跳伴机。"
```

---

### Task 5: 外层设置入口（设置 → 播放）

**Files:**
- Modify: `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/MainActivity.kt:2400-2432`
- Modify: `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/MainActivity.kt:5104-5258`
- Modify: `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/MainActivity.kt:5723-5800`

说明：该项为 Activity UI 组装，无独立 JVM 单测；以编译、lint 与 Task 7 实机验收为准。

**Step 1: 抽出重置函数并让伴机弹窗支持关闭回调**

在 `MainActivity` 内新增（紧邻 `showRelaySettings`）：

```kotlin
/** 清除解码失败经验；设置页传入 null 时用 Toast 反馈，播放器内就地更新状态文本。 */
private fun resetDecoderLessons(status: TextView? = null): Int {
    val count = CodecCapabilities.learnedCount()
    CodecCapabilities.resetLearned()
    android.util.Log.i("HongguoTV", "Decoder capability lessons reset ($count entries)")
    val message =
        if (count > 0) "已清除 $count 条设备能力记录，重新按解码器实际能力选流"
        else "暂无设备能力记录"
    if (status != null) status.text = message
    else Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    return count
}
```

修改 `showRelaySettings(anchor: TextView)` 签名为 `showRelaySettings(anchor: TextView, onClosed: (() -> Unit)? = null)`，并在 `setOnDismissListener` 末尾追加 `onClosed?.invoke()`（原 `anchor.requestFocus()` 保留）。

**Step 2: 在「设置 → 播放」分组增加两项**

在 `settings(parent)` 的 `0 -> { ... }` 中「解码方式」块之后、「快进快退」之前插入：

```kotlin
lateinit var relayEntry: TextView
relayEntry = setting("伴机代解码  ·  ${if (relayStore.enabled) "开" else "关"}") {
    showRelaySettings(relayEntry) {
        relayEntry.text = "伴机代解码  ·  ${if (relayStore.enabled) "开" else "关"}"
    }
}
setting("重置设备能力记录") { resetDecoderLessons() }
```

`render()` 的 `entries` / `settingsRows` 自动包含新行，焦点导航无需改动。

**Step 3: 播放器「播放设置」弹窗复用同一抽象**

把 `MainActivity.kt:5789-5799` 的第 8 分支替换为：

```kotlin
8 -> resetDecoderLessons(playbackText)
```

其余分支不变。

**Step 4: 运行回归确认通过**

Run: `cd kotlin-tv && ./gradlew :app:testDebugUnitTest :app:assembleDebug :app:lintDebug`
Expected: BUILD SUCCESSFUL

**Step 5: 提交**

```bash
git add kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/MainActivity.kt
git commit -m "feat: 在外层设置播放分组提供伴机与重置能力入口" -m "播放失败时无需进入播放器播放设置即可开关伴机、重置解码能力记录；两处复用同一弹窗与重置函数。"
```

---

### Task 6: 文档同步与全量回归

**Files:**
- Modify: `kotlin-tv/README.md`
- Modify: `kotlin-tv/PLAYBACK_STABILITY.md`
- Modify: `relay/README.md`（若提及竖屏输出尺寸）

**Step 1: 同步文档**

- `kotlin-tv/README.md` 画质诊断段：补充「失败经验仅记录精确尺寸，24 小时内两次失败后生效并过期」、诊断行展示，以及「设置 → 播放」中的伴机与重置入口。
- `kotlin-tv/PLAYBACK_STABILITY.md`：补充解码学习记录阈值/过期与竖屏伴机输出 608×1080 上限说明。
- `relay/README.md`：如提及 720×1280 输出，全部改为 608×1080；无提及则不改。

**Step 2: 全量本地检查**

Run:
```bash
cd kotlin-tv && ./gradlew :core:test :app:testDebugUnitTest :app:assembleDebug :app:lintDebug
```
Expected: BUILD SUCCESSFUL

**Step 3: 提交**

```bash
git add kotlin-tv/README.md kotlin-tv/PLAYBACK_STABILITY.md relay/README.md
git commit -m "docs: 同步解码学习记录与竖屏伴机输出说明" -m "与主代码改动同次交付，保持用户可见行为描述一致。"
```

---

### Task 7: 实机验收清单（由用户操作，开发侧抓日志）

1. 打包 debug APK 交付，用户安装到电视 `192.168.6.161` 并重启本机伴机 1.1.7+（需重新构建伴机以应用 `RelayGeometry` 新上限）。
2. 用户先点一次「设置 → 播放 → 重置设备能力记录」，再依次播放：两部横屏剧（14:58 样本）与《同学，你未来是我老公》第一集。
3. 开发侧只读抓取 `logcat` 核对：
   - 横屏不再出现 `Skipped ... 1920x1080` / `1280x720`，走本机直连；
   - 竖屏仍拒绝直连 1080×1920（真实不支持），伴机显示 `输出 608×1080` 并出现 `Relay first frame`，无 `Relay decode failure (4003)`；
   - `Learned decoder failure` 仅出现精确尺寸键，无 sizeless 键。
4. 在播放失败的错误页按返回进入「设置 → 播放」，确认「伴机代解码」可打开弹窗并开关/保存、「重置设备能力记录」有 Toast 反馈。
5. 验收通过后走正常 PR 流程合入 `main`，不直接 push 新功能到 `main`。
