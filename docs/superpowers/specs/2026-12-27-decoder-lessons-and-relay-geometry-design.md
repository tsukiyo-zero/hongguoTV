# 解码学习记录误杀与竖屏伴机输出几何修复设计

## 背景与实机证据

2026-12-27 在 Sony BRAVIA 4K GB ATV3（Android 9，ADB `192.168.6.161:5555`）上排查「横屏剧集点开立刻跳伴机」与「竖屏剧伴机也播不了」，实机版本为正式版 `0.1.49`（versionCode 90）与 debug 版 `0.1.47`（versionCode 88）。

关键日志与状态：

1. 两部横屏剧在 14:58:45–14:59:06 同一轮 `openStream` 中连续五档全部被拒：`Skipped 1080P/720P/540P/480P/360P bytevc1: coded 1920x1080 / 1280x720 / 960x540 / 854x480 / 640x360 beyond decoder capability`；随后伴机输出 `1920×1080` 并出现 `Relay first frame`，说明横屏伴机链路可用。
2. 用户点击「重置解码学习记录」后，横屏不再直接跳伴机，证实根因是 `failures-AUTO` 中存在一条**无尺寸的 `hvc1` 记录**。`DecoderLessons.fails()`（`kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/DecoderLessons.kt:31`）对无尺寸记录按 `failed.contains(normalized)` 返回 true，导致所有 `track.fourcc=hvc1` 的档位被整个编码屏蔽；而 `supportsRendition` 使用 `bytevc1` 键不受影响，因此五档都能进入 MP4 头复核并逐档打印 `Skipped`。
3. debug 版 `native-decoder-lessons-v1.xml` 存有 6 条 AUTO 记录（含横屏 `hvc1|1280|720` 与 5 条竖屏尺寸）；正式版日志出现过 3 条 HARDWARE 记录（含横屏 `hvc1|1924|1080`）。切换「自动解码」不会清除其他模式的记录，也不会清除 AUTO 自身的 sizeless 记录。
4. 《同学，你未来是我老公》第一集（竖屏 1080×1920）在 15:08:13 新写入 `Learned decoder failure AUTO/hvc1|1080|1920 (static probe claimed support: true)`，说明电视对该竖屏 HEVC 静态探测误报支持、直连必失败；随后伴机输出 `720×1280` 约 0.5 秒后触发 `Relay decode failure (4003)`，重建后仍为 `ERROR_CODE_DECODING_FAILED`。
5. 伴机服务 1.1.7 运行正常（本机 `46521`，`/health` 返回 `ffmpegOk=true`、`caps=["bytevc2","bytevc1"]`）。竖屏失败原因是 `RelayGeometry.MAX_HEIGHT = 1280` 输出高度 1280 超过 Sony BRAVIA ATV3 的 AVC 硬解上限（宽/高独立约 1088）。

## 目标

1. 杜绝无尺寸解码失败记录屏蔽整个编码；避免一次瞬态失败永久屏蔽某个尺寸。
2. 把竖屏伴机输出高度收敛到电视 AVC 硬解安全域，使竖屏剧伴机可起播。
3. 提供可截图的诊断信息，暴露解码模式、命中的学习记录键与伴机触发原因。
4. 播放持续失败时仍能从最外层「设置 → 播放」开关伴机并重置设备能力记录，不依赖进入播放器内的播放设置弹窗。

## 非目标

- 不修改自动伴机总开关与 `relayEligible` 条件。
- 不修改上游取源形态优先级（`preload` / `video_tab`）。
- 不做「TV 端探测 AVC 上限并在创建伴机会话时动态协商输出高度」的协议扩展；固定 1080 上限已覆盖当前实机与既有 MTK 设备。
- 不处理本机代理导致的 `Next episode preparation unavailable: SSLHandshakeException`（独立环境问题）。

## 架构与组件

### 组件 1：`DecoderLessons`（`kotlin-tv/app/.../DecoderLessons.kt`）

职责：按解码模式记忆「ffmpeg 宣称支持但实际解不了」的 `codec|宽|高` 组合，带失败次数与过期时间。

- `remember(codec, width, height, now)`：宽高任一为 null 或 ≤0 时返回 null，不累计也不写入；否则键为 `codec|width|height`，在内存待确认表中累计 `count` 与最近失败时间 `lastFailedAt`。仅当该键在 24 小时窗口内累计失败次数达到 2 次时，才正式加入记录并返回该键供外层持久化；未达阈值时不返回、不屏蔽播放。
- `fails(codec, width, height, now)`：先从正式记录中剔除超过 24 小时的过期键；再按精确 `codec|宽|高` 判定，不查询未达阈值的待确认表。移除「无尺寸键覆盖整个编码」的兜底规则。
- `restore(keys)`：解析持久化记录，忽略无尺寸旧键（不含 `|` 的键）与无法解析的条目，避免升级后继续误杀。
- `keys()`：仅序列化未过期且已达阈值的记录。
- `reset()`：清空全部记录与待累计计数。

说明：使用「24 小时窗口内累计 ≥2 次」而非严格连续失败，避免中间穿插其他剧集导致计数清零、漏记真实不支持的尺寸。

### 组件 2：`CodecCapabilities`（`kotlin-tv/app/.../CodecCapabilities.kt`）

职责：把运行期解码失败学习与静态 `MediaCodecList` 能力判定结合。

- 持久化键从 `native-decoder-lessons-v1` 升级为 `native-decoder-lessons-v2`，仍按 `failures-<mode>` 分开保存，值为 `codec|宽|高|count|lastFailedAt` 的紧凑字符串。
- `init()`：读取 v2；若无 v2 则读取 v1 并调用 `restore()` 过滤无尺寸旧键后写回 v2，随后删除 v1，完成一次性迁移。
- `learnFailure()`：对外签名保持 `(codec, width, height, mode): Boolean` 不变，内部以当前时间调用 `records.remember(...)`；在 `width/height` 缺失或次数未达阈值时直接返回 false，达到阈值时写入 v2 并返回 `overReported`。
- `supports()`：调用 `lessons.getValue(mode).fails(...)` 时传入当前时间，过期记录自动失效。
- `resetLearned()`：清除 v2 并删除遗留 v1，清空内存记录与计数。
- `learnedCount()`：仅统计未过期记录。
- 新增 `activeLessonKeys(mode)`：返回当前模式下未过期记录键的排序列表，供诊断展示（不暴露地址或凭据）。

### 组件 3：播放诊断（`MainActivity.kt`、`QualityDiagnostics.kt`）

- 保持 `playerFailure()` 中 `learnFailure` 的调用点与 `!noPlayableQuality` 条件；保持设置页「重置解码学习记录」入口（`MainActivity.kt:5790`）。
- 在错误页诊断行与画质诊断面板中补充：当前解码模式（`DecoderMode.read`）、命中的学习记录键（`CodecCapabilities.activeLessonKeys`）、伴机触发原因（`NoPlayableQualityException` 或 `PlaybackException.errorCodeName`）。只含类别代号、尺寸与既有脱敏元数据，不含 Cookie、媒体地址或查询凭据。
- 诊断文案沿用现有中文风格，不改错误页主按钮布局。

### 组件 4：`RelayGeometry`（`kotlin-tv/core/.../RelayGeometry.kt`）

职责：TV 端标签与伴机 ffmpeg 转码共用的唯一输出几何策略。

- `MAX_HEIGHT` 从 `1280` 改为 `1080`；`FALLBACK_FILTER` 同步改为 `scale=-16:min(ih\,1080)`。
- 竖屏高 >1080 时高钳到 1080 并做偶数对齐，宽按比例缩放后就近取 16 倍数；1080×1920 → 608×1080，720×1280 → 608×1080，1080×1924 → 608×1080，1088×1920 → 608×1080。
- 竖屏高 ≤1080 仅做偶数对齐与宽度 16 对齐；横屏（`height < width`）仍透传返回 null，1920×1080 与 1280×720 行为不变。
- 更新类注释，说明 Android 9 Sony BRAVIA ATV3 的 AVC 硬解宽/高独立限制约 1088，720×1280 伴机输出会触发 Media3 `ERROR_CODE_DECODING_FAILED (4003)`。

`relay/backend/src/main/kotlin/com/hongguotv/relay/Session.kt:132` 已直接复用 `RelayGeometry.outputSize()` 与 `FALLBACK_FILTER`，无需改动源码；但伴机 1.1.7 需重新构建并重启才能使用新上限。

### 组件 5：外层设置入口（`MainActivity.kt`）

问题：播放持续失败时错误页占住播放器，无法打开播放器内的「播放设置」弹窗去开关伴机或重置能力记录。

- 在 `settings(parent)` 的「播放」分组（`MainActivity.kt:2400-2432`）「解码方式」之后增加两项：
  - `伴机代解码  ·  开/关`：点击直接调用现有 `showRelaySettings(view)`，复用开关、地址、令牌、搜索伴机、扫码输入与测试连接；该弹窗关闭时刷新本行状态文案（给 `showRelaySettings` 增加可选 `onClosed: (() -> Unit)? = null` 参数，在 `setOnDismissListener` 中调用，保存或取消都会刷新，零耦合）。
  - `重置设备能力记录`：调用抽出的 `resetDecoderLessons(status: TextView? = null)`，设置页无 `playbackText` 时用 Toast 反馈清除条数。
- 抽出 `private fun resetDecoderLessons(status: TextView? = null): Int`：读 `CodecCapabilities.learnedCount()`、调用 `resetLearned()`、写 `HongguoTV` 日志、按 `status` 是否存在就地显示文案或 Toast，返回清除条数。播放器「播放设置」弹窗第 8 项（`MainActivity.kt:5789-5799`）改为调用该函数并传入 `playbackText`，行为保持不变。
- 两项由 `render()` 的 `entries` / `settingsRows` 自动纳入焦点导航，无需额外焦点代码。

## 数据流

1. **学习记录**：直连解码失败 → `playerFailure()` → `CodecCapabilities.learnFailure(codec, width, height, mode)` → 尺寸有效则累计次数，24 小时内第 2 次失败写入 v2 → 下次 `openStream()` 的 `supportsRendition` / `supportsTrack` 查 `fails()` → 仅精确命中该尺寸时跳过该档，无可用档时抛 `NoPlayableQualityException` → 伴机兜底。
2. **竖屏伴机**：TV 端 `relayOpen` 用 `RelayGeometry.outputSize()` 计算输出尺寸标签 → 伴机 `Session` 用同一函数生成 `-vf scale=608:1080`（或 `FALLBACK_FILTER`）→ 输出 HLS 608×1080 → TV AVC 硬解。

## 错误处理与边界

- 旧数据迁移：v1 中无尺寸键与无时间戳记录全部丢弃；用户可随时手动「重置解码学习记录」。
- 设备时钟异常：`lastFailedAt` 与当前时间差为负或大于 24 小时均视为过期。
- 存储写入失败：与现有实现一致，仅影响持久化，不影响当次播放。
- 横屏透传不受影响；源尺寸未知时 `FALLBACK_FILTER` 使用新上限 1080。
- 竖屏清晰度从 720×1280 降为 608×1080，属预期取舍。

## 测试计划

- 新增 `DecoderLessonsTest`：sizeless 拒绝、旧键过滤、2 次失败阈值、24 小时过期、按模式隔离、重置。
- 更新 `RelayGeometryTest`：竖屏 1080×1920 / 1080×1924 / 1088×1920 / 720×1280 均输出 608×1080；576×1024 与 720×1080 无需缩放；横屏透传；非法尺寸返回 null。
- 本地回归：`:core:test :app:testDebugUnitTest :app:assembleDebug :app:lintDebug`，以及伴机模块构建检查。
- 实机验收（由用户安装与操作）：两部横屏剧直连起播、不再出现 `Skipped ... 1920x1080`；《同学，你未来是我老公》第一集伴机输出 `608×1080` 并出现 `Relay first frame`；播放失败时从「设置 → 播放」打开伴机设置并重置能力记录；由开发侧抓 logcat 核对。

## 交付与文档同步

- 从最新 `main` 开平铺分支 `fix-decoder-lessons-and-relay-geometry`。
- 按项目约定同步 `kotlin-tv/README.md` 与 `kotlin-tv/PLAYBACK_STABILITY.md` 中解码学习记录与伴机竖屏输出说明；如伴机 README 提及输出尺寸一并更新。
- 每次修订立即本地中文 Conventional Commits 提交，不 push。
