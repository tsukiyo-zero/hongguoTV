# 伴机输出几何策略统一 实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 修复 bytevc2 1080P 源伴机双画面——把输出几何决策抽到 core（`RelayGeometry`），relay file/pipe 两模式与 TV 标签共用，输出宽度恒 16 对齐、竖屏高 ≤1280。

**Architecture:** `RelayGeometry.outputSize()` 显式计算目标几何（就近 16 对齐、高钳 1280、横屏透传、平局向下取、奇数高取偶），是 TV 端标签与伴机转码命令的唯一权威；relay 端尺寸未知时回退自适应表达式 `scale=-16:min(ih,1280)`。码率改按输出几何取值。

**Tech Stack:** Kotlin JVM（core 双端共享）、JUnit4、ffmpeg HLS 转码、Gradle（`./kotlin-tv/gradlew -p relay`）。

**规格：** `docs/superpowers/specs/2026-12-08-relay-geometry-unify-design.md`（规则矩阵以此为准）
**分支：** `feature-relay-portrait-bytevc1`（当前分支，直接续作）

---

## 背景速读（给零上下文的实施者）

- 现象：《美食：哪个大学校花漂亮就去哪里摆摊》EP11/16 伴机播放双画面（与 2026-11-28「分家」事故同形态）。
- 根因（探针实锤）：EP11/16 最高档是 `1080P bytevc2 1080×1920` → 走 VVC pipe 管道，该管道命令**没有 scale 滤镜**，输出透传源几何 → MTK AVC 硬解宽度非 16 倍数 → 垃圾列重复渲染。file 模式（bytevc1）上次已修（9e884fb），pipe 模式漏了。
- MTK 缺陷实机结论（9e884fb）：宽度非 16 倍数即双幅/三幅（1080 宽=双幅、718 宽=三幅、720=正常）；竖屏高 >1280 也不可用。
- 关键测试环境事实：SessionTest 假 ffmpeg 把命令行写进 `args-{slow,fast}.log`；默认 `fakeTable()` 是 720×1280（新逻辑下不加滤镜，旧断言不受影响）；`/hls/` 路由公开只读（无需令牌）。

---

### Task 1: core 新增 `RelayGeometry`（TDD）

**Files:**
- Test: `kotlin-tv/core/src/test/kotlin/com/hongguotv/core/RelayGeometryTest.kt`（新建）
- Create: `kotlin-tv/core/src/main/kotlin/com/hongguotv/core/RelayGeometry.kt`（新建）

- [ ] **Step 1.1: 写失败测试（完整矩阵穷举）**

```kotlin
// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 伴机输出几何策略矩阵（规格 2026-12-08-relay-geometry-unify-design.md §1）。 */
class RelayGeometryTest {
    private fun size(w: Int, h: Int) = RelayGeometry.Size(w, h)

    @Test
    fun `竖屏高超限钳到 720x1280`() {
        assertEquals(size(720, 1280), RelayGeometry.outputSize(1080, 1920))
        assertEquals(size(720, 1280), RelayGeometry.outputSize(1080, 1924)) // 分家形态：718.4 就近取 720
        assertEquals(size(720, 1280), RelayGeometry.outputSize(1088, 1920)) // w_raw=725.3 就近取 720
    }

    @Test
    fun `已安全几何透传不缩放`() {
        assertNull(RelayGeometry.outputSize(720, 1280))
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
```

- [ ] **Step 1.2: 跑测试确认编译失败**

Run: `cd /Users/skywing/Downloads/hongguoTV-main && ./kotlin-tv/gradlew -p kotlin-tv :core:test --tests '*RelayGeometryTest*' --rerun-tasks -q`
Expected: FAIL — `Unresolved reference: RelayGeometry`

- [ ] **Step 1.3: 实现 `RelayGeometry`**

```kotlin
// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

/**
 * 伴机 H.264 输出几何策略：TV 端标签与伴机转码命令共用的唯一权威。
 *
 * 背景：MTK AVC 硬解竖屏 H.264 对非 16 倍数宽度按对齐垃圾列重复渲染（2026-11-28 实机确认：
 * 1080 宽=双幅、718 宽=三幅、720=正常），竖屏高 >1280 亦超出安全域。此前钳制逻辑分散在
 * 伴机 file 模式、pipe 模式（遗漏导致 2026-12-08 bytevc2 1080P 源双画面回归）与 TV 端标签
 * 复算三处，现统一为本对象显式计算——不依赖 ffmpeg scale 负值参数「向下/就近取整」的版本
 * 语义，标签与实际输出由同一函数保证一致。
 *
 * 规则（竖屏判定 h≥w，正方形源按竖屏做宽度对齐；「就近」平局向下取，不放大）：
 * - 横屏（h<w）：透传不缩放（沿用 9e884fb 结论）；
 * - 竖屏高 >1280：高钳到 1280，宽按比例缩放后就近取 16 倍数；
 * - 竖屏高 ≤1280：高仅做偶数对齐（yuv420p 奇数高编码失败），宽就近取 16 倍数；
 * - 宽高未知（≤0）：返回 null，伴机侧回退自适应表达式（[FALLBACK_FILTER]）。
 */
object RelayGeometry {
    /** 竖屏安全高度上限：bytevc2 时代电视端长期验证的 720P 安全域。 */
    const val MAX_HEIGHT = 1280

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
        val targetHeight = minOf(height, MAX_HEIGHT).let { it - (it % 2) } // 高钳 1280 且偶数对齐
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
     * ffmpeg scale 兜底表达式：源尺寸未知时由伴机使用（自适应实际解码尺寸，竖屏高钳 1280、
     * 宽度向下 16 对齐）；TV 端不使用。
     */
    const val FALLBACK_FILTER = "scale=-16:min(ih\\,1280)"
}
```

- [ ] **Step 1.4: 跑测试确认全绿**

Run: `cd /Users/skywing/Downloads/hongguoTV-main && ./kotlin-tv/gradlew -p kotlin-tv :core:test --tests '*RelayGeometryTest*' --rerun-tasks -q`
Expected: PASS（无输出，exit 0）

- [ ] **Step 1.5: 提交**

```bash
cd /Users/skywing/Downloads/hongguoTV-main
git add kotlin-tv/core/src/main/kotlin/com/hongguotv/core/RelayGeometry.kt kotlin-tv/core/src/test/kotlin/com/hongguotv/core/RelayGeometryTest.kt
git commit -m "feat: core 新增伴机输出几何策略 RelayGeometry 显式计算

就近 16 倍数对齐（平局向下取）、竖屏高钳 1280 且偶数对齐、横屏透传、正方形按竖屏处理，
尺寸未知返回 null 由伴机回退自适应表达式。TV 标签与伴机转码命令共用，消除三处分散维护。"
```

---

### Task 2: relay 两模式命令统一（Session + videoBitrate + SessionTest）

**Files:**
- Modify: `relay/backend/src/main/kotlin/com/hongguotv/relay/TranscodeFeed.kt:97-108`（videoBitrate 签名）
- Modify: `relay/backend/src/main/kotlin/com/hongguotv/relay/Session.kt:123-165`（命令构建）
- Test: `relay/backend/src/test/kotlin/com/hongguotv/relay/SessionTest.kt`（新增 3 用例 + fakeTable 参数化）

- [ ] **Step 2.1: 确认 videoBitrate 无其他调用方**

Run: `cd /Users/skywing/Downloads/hongguoTV-main && grep -rn "videoBitrate" relay/backend/src/main/kotlin relay/backend/src/test/kotlin`
Expected: 仅 `TranscodeFeed.kt` 定义 + `Session.kt` 两处调用 + 无测试引用（若有他处引用，一并按新签名改造）。

- [ ] **Step 2.2: 写失败测试（fakeTable 参数化 + 3 个新用例）**

SessionTest.kt 修改：

```kotlin
    /** 10 样本 × 28 字节（2 个长度前缀 NALU），dts 5fps 步进 200ms；宽高可注入以覆盖几何矩阵。 */
    private fun fakeTable(width: Int = 720, height: Int = 1280) =
        Mp4SampleTable.Table(
            "bvc2", width, height, 10_000,
            (0 until 10).map { Mp4SampleTable.Sample(it * 28L, 28, it * 200_000L, it * 200_000L) },
            listOf(0, 5),
        )
```

`session()` 与 `fileSession()` 增加可选参数 `table: Mp4SampleTable.Table = fakeTable()`，传入构造器（替换原 `fakeTable()` 字面量）。新增用例：

```kotlin
    @Test
    fun `pipe 模式 1080P 源输出钳制 720x1280 且码率归位 5M`() {
        val dir = temp.newFolder("pipe-1080")
        val target = session(fakeFfmpeg(slow = false), dir, table = fakeTable(1080, 1920))
        eventually { target.state == Session.State.COMPLETED }
        val args = File(temp.root, "args-fast.log").readText()
        assertTrue(args.contains("-vf scale=720:1280"))
        assertTrue(args.contains("-b:v 5M"))
        assertFalse(args.contains("8M"))
    }

    @Test
    fun `文件模式 1080P 源显式钳制输出几何`() {
        val dir = temp.newFolder("file-1080")
        val target = fileSession(fakeFfmpeg(slow = false), dir, table = fakeTable(1080, 1920))
        eventually { target.state == Session.State.COMPLETED }
        val args = File(temp.root, "args-fast.log").readText()
        assertTrue(args.contains("-vf scale=720:1280"))
        assertTrue(args.contains("-b:v 5M"))
        assertFalse(args.contains("8M"))
    }

    @Test
    fun `源尺寸未知回退自适应表达式`() {
        val dir = temp.newFolder("pipe-unknown")
        val target = session(fakeFfmpeg(slow = false), dir, table = fakeTable(0, 0))
        eventually { target.state == Session.State.COMPLETED }
        val args = File(temp.root, "args-fast.log").readText()
        assertTrue(args.contains("-vf scale=-16:min(ih\\,1280)"))
    }
```

注意：`session()`/`fileSession()` 的现有调用不传 table（默认 720×1280）→ 行为不变；原 `文件模式走整文件输入且 seek 复用缓存` 用例可追加一行 `assertFalse(firstArgs.contains("-vf"))` 断言已安全几何不缩放。

- [ ] **Step 2.3: 跑测试确认失败**

Run: `cd /Users/skywing/Downloads/hongguoTV-main && ./kotlin-tv/gradlew -p relay :relay:test --tests '*SessionTest*' --rerun-tasks -q`
Expected: FAIL — 新用例断言 `-vf scale=720:1280` 未命中（现 pipe 命令无滤镜），或 videoBitrate 新签名编译失败（Step 2.4 前的预期失败形态取决于是否先改签名；若直接编译失败属预期）。

- [ ] **Step 2.4: 实现 relay 改动**

`TranscodeFeed.kt` videoBitrate 替换为：

```kotlin
    /** 分辨率 → H.264 目标码率：按「输出几何」取值（局域网带宽富余，转码画质尽量无损感）。 */
    fun videoBitrate(width: Int, height: Int): String = when {
        maxOf(width, height) >= 1900 -> "8M"
        maxOf(width, height) >= 1200 -> "5M"
        maxOf(width, height) >= 1000 -> "3M"
        else -> "1500k"
    }
```

`Session.kt` 顶部补 `import com.hongguotv.core.RelayGeometry`；命令构建区改为（file 与 pipe 两分支共用几何参数）：

```kotlin
        startedAtMs = System.currentTimeMillis()
        val index = indexFile.toString()
        // 输出几何统一：显式目标优先（RelayGeometry 与 TV 端标签共用）；源尺寸未知回退自适应
        // 表达式（自适应实际解码尺寸，仍保证 MTK 16 对齐安全）；已安全几何不加滤镜。
        val output = RelayGeometry.outputSize(table.width, table.height)
        val geometryArgs = when {
            output != null -> listOf("-vf", "scale=${output.width}:${output.height}")
            table.width <= 0 || table.height <= 0 -> listOf("-vf", RelayGeometry.FALLBACK_FILTER)
            else -> emptyList()
        }
        val bitrate = if (output != null) {
            TranscodeFeed.videoBitrate(output.width, output.height)
        } else {
            TranscodeFeed.videoBitrate(table.width, table.height)
        }
        val command =
            if (fileMode) {
                // seek 目标吸附到关键帧：音视频落点一致，HLS 分段时间轴才不会出现
                // 重叠/空洞（seek 后音画越播越歪的根因，2026-11-28 实测复现）。
                val seekSec = TranscodeFeed.seekSeconds(table, seekSync, offsetSec)
                positionUs = (seekSec * 1_000_000).toLong()
                listOf(
                    ffmpegPath, "-hide_banner", "-loglevel", "error", "-nostdin",
                    "-ss", seekSec.toString(),
                    "-i", inputFile.toString(),
                    "-map", "0:v:0", "-map", "0:a:0?",
                    *geometryArgs.toTypedArray(),
                    "-c:v", encoder, "-b:v", bitrate, "-g", "50",
                    "-c:a", "aac", "-b:a", "160k",
                    "-progress", progressFile.toString(),
                    "-f", "hls", "-hls_time", "2", "-hls_list_size", "0",
                    "-hls_playlist_type", "event",
                    "-hls_segment_filename", workDir.resolve("seg%05d.ts").toString(),
                    index,
                )
            } else {
                val idx = TranscodeFeed.startIndex(table, (offsetSec * 1_000_000).toLong(), rapIndices)
                startIdx = idx
                positionUs = table.samples.getOrNull(idx)?.dts ?: 0L
                listOf(
                    ffmpegPath, "-hide_banner", "-loglevel", "error", "-nostdin",
                    "-f", "vvc", "-r", TranscodeFeed.frameRate(table), "-i", "pipe:0",
                    "-ignore_unknown", "-i", audioUrl,
                    "-map", "0:v", "-map", "1:a",
                    *geometryArgs.toTypedArray(),
                    "-c:v", encoder, "-b:v", bitrate, "-g", "50",
                    "-c:a", "copy",
                    "-f", "hls", "-hls_time", "2", "-hls_list_size", "0",
                    "-hls_playlist_type", "event",
                    "-hls_segment_filename", workDir.resolve("seg%05d.ts").toString(),
                    index,
                )
            }
```

（原 file 分支内嵌的「输出几何钳制」注释块删除——策略已上移 core，此处注释只说明统一逻辑。）

- [ ] **Step 2.5: 跑 relay 全量测试确认全绿**

Run: `cd /Users/skywing/Downloads/hongguoTV-main && ./kotlin-tv/gradlew -p relay :relay:test --rerun-tasks -q`
Expected: PASS（含新增 3 用例 + 既有全部用例）

- [ ] **Step 2.6: 提交**

```bash
cd /Users/skywing/Downloads/hongguoTV-main
git add relay/backend/src/main/kotlin/com/hongguotv/relay/Session.kt relay/backend/src/main/kotlin/com/hongguotv/relay/TranscodeFeed.kt relay/backend/src/test/kotlin/com/hongguotv/relay/SessionTest.kt
git commit -m "fix: 伴机两模式统一输出几何钳制，修复 bytevc2 1080P 源双画面

pipe 模式（VVC 管道）此前无任何几何钳制，bytevc2 1080×1920 档输出透传踩 MTK AVC
宽度非 16 倍数缺陷（EP11/16 实锤）。现 file/pipe 共用 RelayGeometry 显式目标几何，
源尺寸未知回退自适应表达式；码率按输出几何取值（pipe 1080 源 8M→5M 与 file 对齐，
横屏透传 8M 实义化）。"
```

---

### Task 3: selftest 打印输出几何

**Files:**
- Modify: `relay/backend/src/main/kotlin/com/hongguotv/relay/RelayMain.kt:301-303`（自测打印）

- [ ] **Step 3.1: 修改自测打印**

```kotlin
        println(
            "所选档位：${picked.quality}P ${picked.codec}（${picked.width}x${picked.height}）" +
                RelayGeometry.outputSize(picked.width ?: 0, picked.height ?: 0)
                    ?.let { " → 输出 ${it.width}×${it.height}" } ?: " → 输出透传",
        )
```

（`RelayMain.kt` 若未 import `RelayGeometry` 则补 `import com.hongguotv.core.RelayGeometry`。）

- [ ] **Step 3.2: 编译验证**

Run: `cd /Users/skywing/Downloads/hongguoTV-main && ./kotlin-tv/gradlew -p relay :relay:compileKotlin -q`
Expected: exit 0

- [ ] **Step 3.3: 提交**

```bash
cd /Users/skywing/Downloads/hongguoTV-main
git add relay/backend/src/main/kotlin/com/hongguotv/relay/RelayMain.kt
git commit -m "feat: 伴机自测打印目标输出几何，实流冒烟可直接核对钳制结果"
```

---

### Task 4: TV 端标签改用 RelayGeometry

**Files:**
- Modify: `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/MainActivity.kt:3851-3858`（标签构建）

- [ ] **Step 4.1: 替换手写复算**

原代码：

```kotlin
        val label =
            buildString {
                append(if (pick.quality > 0) "${pick.quality}P源" else "自动源")
                // 实际输出几何：伴机把竖屏高钳制到 1280（720P 安全域），源≤1280 原样透传。
                val sourceH = pick.height ?: 0
                if (sourceH > 1280) append(" · 输出 720×1280")
                else if (sourceH > 0 && (pick.width ?: 0) > 0) append(" · 输出 ${pick.width}×$sourceH")
            }
```

改为：

```kotlin
        val label =
            buildString {
                append(if (pick.quality > 0) "${pick.quality}P源" else "自动源")
                // 实际输出几何：与伴机转码共用 RelayGeometry，显示值与实际输出同源一致。
                val sourceW = pick.width ?: 0
                val sourceH = pick.height ?: 0
                val output = RelayGeometry.outputSize(sourceW, sourceH)
                when {
                    output != null -> append(" · 输出 ${output.width}×${output.height}")
                    sourceH > 0 && sourceW > 0 -> append(" · 输出 $sourceW×$sourceH")
                }
            }
```

（`MainActivity.kt` 若未 import `com.hongguotv.core.RelayGeometry` 则补充；该文件已用 `RelaySourcePicker`，import 区在同包风格下确认即可。）

- [ ] **Step 4.2: 编译与单测验证**

Run: `cd /Users/skywing/Downloads/hongguoTV-main && ./kotlin-tv/gradlew -p kotlin-tv :app:compileDebugKotlin :core:test -q`
Expected: exit 0

- [ ] **Step 4.3: 提交**

```bash
cd /Users/skywing/Downloads/hongguoTV-main
git add kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/MainActivity.kt
git commit -m "fix: TV 伴机标签输出几何改用 RelayGeometry 与伴机同源计算

删除手写高度钳制复算（只覆盖 h>1280、缺宽度 16 对齐），显示值与伴机实际输出由
同一函数保证，杜绝「显示源元数据与实际输出不符」类漂移。"
```

---

### Task 5: 文档同步 + 删除临时探针

**Files:**
- Modify: `relay/README.md`（几何钳制说明段落）
- Modify: `relay/CHANGELOG.md`（追加 1.1.6 条目说明）
- Modify: `README.md`（播放节如有「伴机输出/720×1280」表述则同步；无则跳过并在提交说明注明）
- Delete: `relay/backend/src/test/kotlin/com/hongguotv/relay/TempLadderProbe.kt`（临时探针，诊断数据已录入规格）

- [ ] **Step 5.1: relay/README.md 找到转码/几何相关段落，更新为两模式统一表述**

替换（或改写）任何「file 模式钳制/scale」单侧描述为：

```markdown
- 输出几何由 `RelayGeometry`（core，TV 与伴机共用）统一决策：竖屏高钳 1280、宽度就近 16
  倍数对齐（平局向下取）、横屏透传；file/pipe 两模式命令同源构建，源尺寸未知时回退自适应
  表达式。码率按输出几何取值。
```

- [ ] **Step 5.2: relay/CHANGELOG.md 顶部追加**

```markdown
## 1.1.6（待发布）
- 修复 bytevc2 1080P 源（如《美食：哪个大学校花漂亮就去哪里摆摊》EP11/16）伴机双画面：
  pipe 管道补上输出几何钳制，两模式与 TV 标签统一由 core `RelayGeometry` 计算。
- 码率按输出几何取值：竖屏 1080 源 8M→5M；横屏透传维持 8M。
```

- [ ] **Step 5.3: 主 README 检查**

Run: `cd /Users/skywing/Downloads/hongguoTV-main && grep -n "720×1280\|输出几何\|伴机转码" README.md`
若命中描述与现状不符的句子则改为两模式统一表述；无命中则本步零改动（提交说明注明「主 README 无相关表述」）。

- [ ] **Step 5.4: 删除临时探针并提交**

```bash
cd /Users/skywing/Downloads/hongguoTV-main
rm relay/backend/src/test/kotlin/com/hongguotv/relay/TempLadderProbe.kt
git add relay/README.md relay/CHANGELOG.md README.md relay/backend/src/test/kotlin/com/hongguotv/relay/TempLadderProbe.kt
git commit -m "docs: 同步伴机输出几何统一说明并移除临时档位探针

诊断数据已录入规格 2026-12-08-relay-geometry-unify-design.md；CHANGELOG 记录 1.1.6
修复内容。"
```

（若 `rm` 后 git 显示 README.md 无改动，对应路径从 add 列表去掉。）

---

### Task 6: 实流冒烟 + 本地全量检查

**Files:** 无代码改动（验证任务）

- [ ] **Step 6.1: 准备捆绑 ffmpeg（含 VVC 解码器，EP11 是 bytevc2 必需）**

Run: `cd /Users/skywing/Downloads/hongguoTV-main && ./kotlin-tv/gradlew -p relay :relay:bundleFfmpeg -q`
Expected: `relay/backend/build/ffmpeg-bundle/ffmpeg` 就绪（已缓存则跳过下载）。

- [ ] **Step 6.2: EP11（bytevc2 1080×1920，本缺陷主样本）实流自测**

Run: `cd /Users/skywing/Downloads/hongguoTV-main && ./kotlin-tv/gradlew -p relay :relay:run --args="--selftest 7702108053411220504 --ffmpeg $(pwd)/relay/backend/build/ffmpeg-bundle/ffmpeg"`
Expected: 打印 `所选档位：1080P bytevc2（1080x1920） → 输出 720×1280`，随后服务启动（进程驻留）。保持运行，另开终端执行 Step 6.3。

- [ ] **Step 6.3: 用 ffmpeg 读 HLS 确认实际输出几何**

Run: `relay/backend/build/ffmpeg-bundle/ffmpeg -hide_banner -i http://127.0.0.1:<端口>/hls/<自测会话id>/index.m3u8`（端口与会话 id 取自 Step 6.2 输出）
Expected: stderr 的 Stream 行显示 `720x1280`；Ctrl-C 退出自测进程。

- [ ] **Step 6.4: EP1（bytevc1 file 模式）回归**

Run: 同 Step 6.2 换 `--selftest 7702108049187539992`
Expected: `所选档位：1080P bytevc1（1080x1920） → 输出 720×1280`，HLS Stream 行 `720x1280`（file 模式行为不变）。

- [ ] **Step 6.5: 本地全量检查（TV 四任务 + relay）**

Run: `cd /Users/skywing/Downloads/hongguoTV-main && ./kotlin-tv/gradlew -p kotlin-tv :core:test :app:testDebugUnitTest :app:assembleDebug :app:lintDebug -q && ./kotlin-tv/gradlew -p relay :relay:test -q`
Expected: 全部 exit 0；TV debug APK 产出 `kotlin-tv/app/build/outputs/apk/debug/app-debug.apk`（验收用）。

---

### Task 7: 验收交付与 PR

**Files:** 无代码改动（交付任务）

- [ ] **Step 7.1: 伴机测试构建**

Run: `cd /Users/skywing/Downloads/hongguoTV-main && ./kotlin-tv/gradlew -p relay :relay:jpackageCompanion -q -PrelayVersion=1.1.6-test`
Expected: `relay/backend/build/jpackage/` 下 dmg（macOS）/msi（Windows）测试制品；正式发布仍走既有流程与版本（不发布 Latest）。

- [ ] **Step 7.2: 推分支 + 建 PR**

```bash
cd /Users/skywing/Downloads/hongguoTV-main
git push fork feature-relay-portrait-bytevc1
```

用 gh 建 PR（base `main`，标题 `fix: 伴机输出几何统一，修复 bytevc2 1080P 源双画面`，正文链接规格与本计划、探针证据表、验收清单）。按仓库规则：本地检查通过即交付测试包并推送 PR，不等 GitHub Actions；远端检查若有问题单独排查。

- [ ] **Step 7.3: 交付用户实机验收**

交付物：TV debug APK（versionName/versionCode 不动，文件名区分 debug）+ 伴机测试制品。验收点：
1. 《美食》EP11/16 伴机播放无双画面，标签显示「1080P源 · 输出 720×1280」；
2. bytevc1 集（EP1/2/17）伴机播放回归正常；
3. 任一 720×1280 老供给剧与横屏源行为不变。

---

## 自审记录

- **规格覆盖**：§1 矩阵→Task 1；§2 两模式+码率+回退→Task 2；selftest 打印→Task 3；§3 TV 标签→Task 4；§4 冒烟/五项检查/探针删除/文档/验收→Task 5-7。规格「边界与不做」均未引入实现。
- **占位符扫描**：无 TBD/TODO；所有代码步骤含完整代码；文档步骤含具体文案。
- **类型一致性**：`RelayGeometry.Size(width/height)`、`outputSize(Int,Int): Size?`、`FALLBACK_FILTER`、`videoBitrate(Int,Int)` 在 Task 1-4 间一致；SessionTest `session()/fileSession()` 增加 `table` 具名参数与 Task 2 调用一致。
- **已知行为变化**（规格 §2 已声明）：file 模式横屏源码率 5M→8M（按输出几何实义化）。
