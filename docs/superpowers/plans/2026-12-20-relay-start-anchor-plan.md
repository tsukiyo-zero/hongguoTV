# 伴机起播锚定与起始偏移协议实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 消除伴机起播等待后随机跳到几秒后的问题，并让续播/重试时伴机直接从目标位置开始转码。

**Architecture:** 伴机侧新增 protocolVersion=3 的 `offsetSec` 创建参数与 `startOffsetSec` 状态字段，并在 HLS 播放列表响应中注入 `EXT-X-START` 固定默认起点；TV 侧维护 `relayBaseOffsetMs` 统一换算集内时间轴，并在时间轴就绪后一次性锚定起播位置。老伴机保持原协议与请求形态。

**Tech Stack:** Kotlin、Media3 1.11.1（ExoPlayer HLS）、OkHttp、org.json、JUnit4、Gradle。

---

## 文件结构

- `relay/backend/src/main/kotlin/com/hongguotv/relay/SessionEntry.kt`：`SessionBackendStatus` 增加 `startOffsetSec`。
- `relay/backend/src/main/kotlin/com/hongguotv/relay/Session.kt`：支持初始偏移、钳制偏移、记录并上报 `baseOffsetSec`。
- `relay/backend/src/main/kotlin/com/hongguotv/relay/RelayServer.kt`：解析 `offsetSec`、protocolVersion 升 3、状态返回 `startOffsetSec`、HLS 注入 `EXT-X-START`。
- `relay/backend/src/test/kotlin/com/hongguotv/relay/SessionTest.kt`：偏移与基准位置单测。
- `relay/backend/src/test/kotlin/com/hongguotv/relay/RelayServerTest.kt`：协议与播放列表注入单测。
- `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/RelayPlaybackState.kt`：状态字段与基准偏移纯函数。
- `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/RelayClient.kt`：发送 `offsetSec`、解析 `startOffsetSec`、`RelayPlayback` 携带 `baseOffsetMs`。
- `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/MainActivity.kt`：TV 基准偏移换算、一次性起播锚定、协议门控发送偏移。
- `kotlin-tv/app/src/test/kotlin/com/hongguotv/nativeapp/RelayClientTest.kt`：客户端协议单测。
- `kotlin-tv/app/src/test/kotlin/com/hongguotv/nativeapp/RelayPlaybackStateTest.kt`：基准偏移纯函数单测。
- `docs/superpowers/specs/2026-12-20-relay-start-anchor-design.md`：同步偏移钳制细节。
- `relay/README.md`、`relay/CHANGELOG.md`、`README.md`、`kotlin-tv/README.md`：文档同步。

---

### Task 1: 伴机会话支持初始偏移并上报基准位置

**Files:**
- Modify: `relay/backend/src/main/kotlin/com/hongguotv/relay/SessionEntry.kt:10-15`
- Modify: `relay/backend/src/main/kotlin/com/hongguotv/relay/Session.kt:23-80, 96-176, 224-228`
- Test: `relay/backend/src/test/kotlin/com/hongguotv/relay/SessionTest.kt:106-134, 251-262`

- [ ] **Step 1: 写失败测试**

在 `SessionTest.kt` 的 `session` 和 `fileSession` 辅助函数中增加 `initialOffsetSec` 参数并传给 `Session`：

```kotlin
    private fun session(
        script: File,
        dir: File,
        table: Mp4SampleTable.Table = fakeTable(),
        onStarting: () -> Unit = {},
        onTerminal: (Session.State) -> Unit = {},
        initialOffsetSec: Double = 0.0,
    ) = Session(
        "t1", FakeSource(280), FakeSource(280), table, emptyList(), dir.toPath(),
        "http://127.0.0.1:9/a/t1/audio.mp4", script.absolutePath, "libx264",
        onStarting = onStarting, onTerminal = onTerminal,
        initialOffsetSec = initialOffsetSec,
    )

    /** 文件模式会话：bytevc1 标签 + 2MB 假源（ensureInput 落盘 input.mp4）。 */
    private fun fileSession(
        script: File,
        dir: File,
        table: Mp4SampleTable.Table = fakeTable(),
        total: Long = 2L * (1 shl 20),
        limit: Long = Session.MAX_INPUT_BYTES,
        source: VideoSource = FakeSource(total),
        cancelled: () -> Boolean = { false },
        onProgress: (read: Long, total: Long) -> Unit = { _, _ -> },
        onStarting: () -> Unit = {},
        onTerminal: (Session.State) -> Unit = {},
        initialOffsetSec: Double = 0.0,
    ) = Session(
        "t1", source, source, table, emptyList(), dir.toPath(),
        "http://127.0.0.1:9/a/t1/audio.mp4", script.absolutePath, "libx264", "bytevc1", limit,
        cancelled, onProgress, onStarting, onTerminal,
        initialOffsetSec = initialOffsetSec,
    )
```

在 `SessionTest.kt` 末尾（`文件模式超限源按失败处理不起转码` 之后、类结束前）追加三个测试，并在 `seek 重启转码进程并定位目标样本` 的 `target.stop()` 前追加基准偏移断言：

```kotlin
    @Test
    fun `pipe 模式初始偏移从对应 RAP 开始并上报基准偏移`() {
        val dir = temp.newFolder("pipe-offset")
        val target = session(fakeFfmpeg(slow = true), dir, initialOffsetSec = 1.0)
        eventually { File(temp.root, "args-slow.log").readLines().size >= 2 }
        assertEquals(5, target.startIdx)
        assertEquals(1.0, target.status().startOffsetSec, 1e-9)
        target.stop()
    }

    @Test
    fun `文件模式初始偏移吸附关键帧并上报基准偏移`() {
        val dir = temp.newFolder("file-offset")
        val target = fileSession(fakeFfmpeg(slow = true), dir, initialOffsetSec = 1.5)
        eventually { File(temp.root, "args-slow.log").readLines().size >= 2 }
        val args = File(temp.root, "args-slow.log").readLines().last()
        assertTrue(args.contains("-ss 1.0"))
        assertEquals(1.0, target.status().startOffsetSec, 1e-9)
        target.stop()
    }

    @Test
    fun `超长初始偏移钳制在片长内`() {
        val dir = temp.newFolder("offset-clamp")
        val target = session(fakeFfmpeg(slow = true), dir, initialOffsetSec = 99.0)
        eventually { File(temp.root, "args-slow.log").readLines().size >= 2 }
        val base = target.status().startOffsetSec
        assertTrue("基准偏移应小于片长：$base", base in 0.0..2.0)
        assertEquals(5, target.startIdx)
        target.stop()
    }
```

`seek 重启转码进程并定位目标样本` 中追加：

```kotlin
        assertEquals(1.0, target.status().startOffsetSec, 1e-9)
```

- [ ] **Step 2: 运行测试确认失败**

Run: `./kotlin-tv/gradlew -p relay :relay:test --tests "com.hongguotv.relay.SessionTest"`

Expected: 编译失败，提示 `Session` 没有 `initialOffsetSec` 参数或 `SessionBackendStatus` 没有 `startOffsetSec`。

- [ ] **Step 3: 实现最小改动**

修改 `SessionEntry.kt`：

```kotlin
data class SessionBackendStatus(
    val positionSec: Double = 0.0,
    val speed: Double? = null,
    val failReason: String? = null,
    /** 当前 HLS 时间轴 0 对应的集内起始秒（已按关键帧吸附）；用于 TV 进度换算。 */
    val startOffsetSec: Double = 0.0,
)
```

修改 `Session.kt` 构造参数末尾增加：

```kotlin
    /** 会话首次转码的起始偏移秒；默认 0 保持老伴机与 selftest 行为。 */
    initialOffsetSec: Double = 0.0,
```

在 `positionUs` 附近增加：

```kotlin
    /** 当前 HLS 时间轴 0 对应的集内秒数；与 `-progress` 的 `positionUs` 分离，不被其覆盖。 */
    @Volatile var baseOffsetSec = 0.0
        private set
```

将 `init { start(0.0) }` 改为：

```kotlin
    init {
        start(initialOffsetSec)
    }
```

在 `start(offsetSec: Double)` 中、`if (fileMode)` 之前增加钳制结果，并用它替换后续两处 `offsetSec`：

```kotlin
        val requestedOffsetSec = clampOffset(offsetSec)
        if (fileMode) {
            // 首次起播在会话创建线程上同步下载（与 VVC 路径的 readHeader/RAP 扫描同为秒级阻塞）；
            // seek 直接复用缓存文件，此处即时返回。
            val inputReady = try {
                ensureInput()
            } catch (problem: Exception) {
                // 取消可能表现为 source.close 引发的 IOException，统一还原为取消语义。
                if (cancelled()) throw SessionCancelledException()
                finish(State.FAILED, "输入缓存失败：${problem.message?.take(120)}")
                throw problem
            }
            if (!inputReady) {
                finish(
                    State.FAILED,
                    "源体积超限（>${inputLimitBytes / (1 shl 20)}MB），伴机不缓存该集",
                )
                return
            }
            // 保留 input.mp4（seek 复用），仅清理上一轮 HLS/日志/进度产物。
            workDir.toFile().listFiles()
                ?.filter { it.name != INPUT_FILE }
                ?.forEach { it.deleteRecursively() }
        } else {
            workDir.toFile().deleteRecursively()
            workDir.toFile().mkdirs()
        }
```

文件模式命令构建中的 `seekSec` 与 `baseOffsetSec`：

```kotlin
                val seekSec = TranscodeFeed.seekSeconds(table, seekSync, requestedOffsetSec)
                positionUs = (seekSec * 1_000_000).toLong()
                baseOffsetSec = seekSec
```

VVC 模式命令构建中的索引与 `baseOffsetSec`：

```kotlin
                val idx = TranscodeFeed.startIndex(table, (requestedOffsetSec * 1_000_000).toLong(), rapIndices)
                startIdx = idx
                positionUs = table.samples.getOrNull(idx)?.dts ?: 0L
                baseOffsetSec = positionUs / 1_000_000.0
```

在 `status()` 中增加：

```kotlin
    override fun status(): SessionBackendStatus = SessionBackendStatus(
        positionSec = positionUs / 1_000_000.0,
        failReason = failReason,
        startOffsetSec = baseOffsetSec,
    )
```

在 `Session` 类内增加私有钳制函数：

```kotlin
    /** 把起始偏移钳制在估算片长内，避免超过末尾导致 ffmpeg 空输出；非法值按 0 处理。 */
    private fun clampOffset(offsetSec: Double): Double {
        if (!offsetSec.isFinite() || offsetSec <= 0.0) return 0.0
        val samples = table.samples
        val last = samples.lastOrNull() ?: return 0.0
        val step =
            if (samples.size >= 2) {
                (last.dts - samples[samples.size - 2].dts).coerceAtLeast(0L)
            } else {
                0L
            }
        val durationSec = (last.dts + step) / 1_000_000.0
        val maxOffset = (durationSec - 0.001).coerceAtLeast(0.0)
        return offsetSec.coerceAtMost(maxOffset)
    }
```

- [ ] **Step 4: 运行测试确认通过**

Run: `./kotlin-tv/gradlew -p relay :relay:test --tests "com.hongguotv.relay.SessionTest"`

Expected: `BUILD SUCCESSFUL`，所有 `SessionTest` 用例通过。

- [ ] **Step 5: 提交**

```bash
git add relay/backend/src/main/kotlin/com/hongguotv/relay/SessionEntry.kt relay/backend/src/main/kotlin/com/hongguotv/relay/Session.kt relay/backend/src/test/kotlin/com/hongguotv/relay/SessionTest.kt
git commit -m "feat: 伴机会话支持起始偏移并上报基准位置"
```

---

### Task 2: 伴机协议 v3 与 HLS 起播提示

**Files:**
- Modify: `relay/backend/src/main/kotlin/com/hongguotv/relay/RelayServer.kt:35-40, 52-58, 83-89, 97-102, 151-156, 262-270, 282-285, 342-364, 366-407, 460-481, 572`
- Test: `relay/backend/src/test/kotlin/com/hongguotv/relay/RelayServerTest.kt:72-102, 175-191, 335-350`

- [ ] **Step 1: 写失败测试**

在 `RelayServerTest.kt` 中：

1. 将健康检查测试的 `assertEquals(2, json.getInt("protocolVersion"))` 改为 `assertEquals(3, json.getInt("protocolVersion"))`。
2. 在异步创建测试的状态断言中追加：

```kotlin
            assertTrue("缺少 startOffsetSec 字段：$json", json.has("startOffsetSec"))
```

3. 在 `createBody` 辅助函数增加 `offsetSec` 参数并写入 JSON：

```kotlin
    private fun createBody(
        sessionId: String? = null,
        async: Boolean? = null,
        url: String = "https://example.test/video.mp4",
        codec: String = "bytevc1",
        keyB64: String = "",
        offsetSec: Double? = null,
    ): String {
        val json = JSONObject()
            .put("url", url)
            .put("keyB64", keyB64)
            .put("quality", "1080P")
            .put("codec", codec)
        if (sessionId != null) json.put("sessionId", sessionId)
        if (async != null) json.put("async", async)
        if (offsetSec != null) json.put("offsetSec", offsetSec)
        return json.toString()
    }
```

4. 在 `RelayServerTest` 类末尾（`FakeSource` 之前）追加两个测试：

```kotlin
    @Test
    fun `创建会话校验起始偏移并返回状态基准位置`() {
        assertEquals(
            400,
            request("POST", "/session", createBody(sessionId = "bad-off1", async = true, offsetSec = -1.0)).status,
        )
        assertEquals(
            400,
            request(
                "POST", "/session",
                """{"url":"https://example.test/video.mp4","quality":"1080P","codec":"bytevc1","sessionId":"bad-off2","async":true,"offsetSec":"abc"}""",
            ).status,
        )
        val created = request(
            "POST", "/session",
            createBody(sessionId = "offset01", async = true, offsetSec = 1.0),
        )
        assertEquals(created.body, 202, created.status)
        eventually {
            val status = request("GET", "/session/offset01")
            assertEquals(status.body, 200, status.status)
            val json = JSONObject(status.body)
            assertTrue("缺少 startOffsetSec：$json", json.has("startOffsetSec"))
            // 测试样本表只有单个 0 秒样本，偏移钳制后基准为 0。
            assertEquals(0.0, json.getDouble("startOffsetSec"), 1e-9)
        }
    }

    @Test
    fun `HLS 播放列表注入起播提示且分段不受影响`() {
        val created = request("POST", "/session", createBody())
        assertEquals(created.body, 200, created.status)
        val id = JSONObject(created.body).getString("sessionId")
        eventually {
            val playlist = request("GET", "/hls/$id/index.m3u8")
            assertEquals(playlist.body, 200, playlist.status)
            assertTrue(playlist.body.contains("#EXT-X-START:TIME-OFFSET=0.0"))
        }
        val segment = request("GET", "/hls/$id/seg00000.ts")
        assertEquals(segment.body, 200, segment.status)
        assertEquals("fake-segment", segment.body)
    }
```

- [ ] **Step 2: 运行测试确认失败**

Run: `./kotlin-tv/gradlew -p relay :relay:test --tests "com.hongguotv.relay.RelayServerTest"`

Expected: 失败，`protocolVersion` 仍为 2、缺少 `startOffsetSec`、播放列表无 `EXT-X-START`。

- [ ] **Step 3: 实现 RelayServer 改动**

`RelayServer.kt` 中：

1. `StartRequest` 增加 `offsetSec`：

```kotlin
    private data class StartRequest(
        val info: StreamInfo,
        val codec: String,
        /** 仅用于异常信息精确脱敏；启动上下文读取后立即随引用一起释放。 */
        val keyB64: String,
        /** 会话首次转码的起始偏移秒；缺省 0 保持旧协议行为。 */
        val offsetSec: Double = 0.0,
    )
```

2. `installStart` 中调用改为：

```kotlin
            startSession(entry, request.info, request.codec, request.keyB64, request.offsetSec)
```

3. `buildSession` 中 `StartRequest` 改为：

```kotlin
        val request = StartRequest(info, codec, keyB64, 0.0)
```

4. `startSession` 签名增加 `offsetSec: Double`，并在 `Session(...)` 末尾传入：

```kotlin
    private fun startSession(
        entry: SessionEntry,
        info: StreamInfo,
        codec: String,
        keyB64: String,
        offsetSec: Double,
    ): Session {
```

```kotlin
            return Session(
                entry.id, source, audioSource, table, rapIndices, entry.workDir,
                "http://127.0.0.1:$listenPort/a/${entry.id}/audio.mp4",
                ffmpegPath, encoder, codec,
                cancelled = entry::isCancelled,
                onProgress = { read, total ->
                    entry.preparedBytes = read
                    entry.totalBytes = total
                },
                onStarting = {
                    // seek 重启也会经过这里，清掉上一轮失败原因，避免 RUNNING 状态仍显示旧错误。
                    entry.failReason = null
                    entry.updatePhase(SessionPhase.STARTING)
                },
                onTerminal = { terminalState ->
                    if (!entry.isCancelled()) {
                        val reason = runCatching { entry.session?.status()?.failReason }.getOrNull()
                        if (terminalState == Session.State.COMPLETED) {
                            entry.failReason = null
                            entry.updatePhase(SessionPhase.COMPLETED)
                        } else {
                            val safeReason = reason?.let {
                                sanitizeText(it, listOfNotNull(entry.redactionKeyB64))
                            } ?: "转码失败（详见会话目录 ffmpeg.log）"
                            entry.updatePhase(SessionPhase.FAILED, safeReason)
                        }
                    }
                    // 终态回调只释放名额并调度 FIFO；不能在 Session 的进程守望线程里等待管理锁或删目录。
                    manager.onSessionTerminal(entry)
                },
                initialOffsetSec = offsetSec,
            )
```

5. `CreateParameters` 增加字段：

```kotlin
    private data class CreateParameters(
        val id: String,
        val async: Boolean,
        val info: StreamInfo,
        val codec: String,
        val fingerprint: String,
        val keyB64: String,
        val offsetSec: Double,
    )
```

6. `createSession` 中 `StartRequest` 改为：

```kotlin
        val request = StartRequest(parameters.info, parameters.codec, parameters.keyB64, parameters.offsetSec)
```

7. `parseCreateParameters` 末尾解析并校验：

```kotlin
        val async = body.optBoolean("async", false)
        val offsetSec =
            if (body.has("offsetSec")) body.optDouble("offsetSec", Double.NaN) else 0.0
        require(offsetSec.isFinite() && offsetSec >= 0.0) { "offsetSec 无效" }
        val fingerprint = fingerprint(url, keyB64, codec, quality)
        return CreateParameters(id, async, StreamInfo(url, key, quality), codec, fingerprint, keyB64, offsetSec)
```

8. `PROTOCOL_VERSION` 改为 `3`：

```kotlin
        private const val PROTOCOL_VERSION = 3
```

9. `sessionStatus` 的 payload 增加：

```kotlin
                .put("startOffsetSec", status?.startOffsetSec ?: 0.0)
```

10. `serveHls` 中对 `.m3u8` 响应注入起播提示（TS 字节保持原样）：

```kotlin
        val bytes = file.readBytes()
        val responseBytes =
            if (name.endsWith(".m3u8")) {
                val text = String(bytes, Charsets.UTF_8)
                val injected =
                    if (text.startsWith("#EXTM3U")) {
                        val lineEnd = text.indexOf('\n')
                        if (lineEnd >= 0) {
                            text.substring(0, lineEnd + 1) +
                                "#EXT-X-START:TIME-OFFSET=0.0\n" +
                                text.substring(lineEnd + 1)
                        } else {
                            text + "\n#EXT-X-START:TIME-OFFSET=0.0\n"
                        }
                    } else {
                        text
                    }
                injected.toByteArray(Charsets.UTF_8)
            } else {
                bytes
            }
        // 成功读取才刷新该 ID，不能让其他会话的 HLS 请求间接续期当前会话。
        entry.touch()
        exchange.responseHeaders.set(
            "Content-Type",
            if (name.endsWith(".m3u8")) "application/vnd.apple.mpegurl" else "video/mp2t",
        )
        exchange.responseHeaders.set("Cache-Control", "no-store")
        exchange.sendResponseHeaders(200, responseBytes.size.toLong())
        exchange.responseBody.use { it.write(responseBytes) }
```

- [ ] **Step 4: 运行伴机全部测试**

Run: `./kotlin-tv/gradlew -p relay :relay:test`

Expected: `BUILD SUCCESSFUL`。

- [ ] **Step 5: 提交**

```bash
git add relay/backend/src/main/kotlin/com/hongguotv/relay/RelayServer.kt relay/backend/src/test/kotlin/com/hongguotv/relay/RelayServerTest.kt
git commit -m "feat: 伴机协议 v3 支持起始偏移并在 HLS 注入起播提示"
```

---

### Task 3: TV 客户端协议字段与基准偏移纯函数

**Files:**
- Modify: `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/RelayPlaybackState.kt:18-27, 94-100`
- Modify: `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/RelayClient.kt:15-16, 109-119, 130-143`
- Test: `kotlin-tv/app/src/test/kotlin/com/hongguotv/nativeapp/RelayClientTest.kt`
- Test: `kotlin-tv/app/src/test/kotlin/com/hongguotv/nativeapp/RelayPlaybackStateTest.kt`

- [ ] **Step 1: 写失败测试**

`RelayPlaybackStateTest.kt` 末尾追加：

```kotlin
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
```

`RelayClientTest.kt` 中：

1. 在 `旧 200 同步创建响应仍返回会话与播放地址` 的 `assertFalse("同步创建不应显式发送 async", body.has("async"))` 后追加：

```kotlin
        assertFalse("未传偏移时不应发送 offsetSec", body.has("offsetSec"))
```

2. 在 `sessionStatus 对未知阶段和缺失字段安全降级` 末尾追加：

```kotlin
        assertEquals(0.0, status.startOffsetSec, 1e-9)
```

3. 在类末尾追加测试：

```kotlin
    @Test
    fun `创建会话按需发送起始偏移且状态解析基准位置`() {
        server.enqueue(
            MockResponse().setResponseCode(202).setBody(
                JSONObject()
                    .put("sessionId", "tv000002")
                    .put("hlsUrl", "http://x/hls/tv000002/index.m3u8")
                    .toString(),
            ),
        )
        val created = client().createSession(
            "https://cdn/x", null, "720P", "bytevc2", "tv000002", true, offsetSec = 12.5,
        )
        assertEquals(202, created.code)
        val body = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals(12.5, body.getDouble("offsetSec"), 1e-9)

        server.enqueue(
            MockResponse().setBody(
                JSONObject()
                    .put("state", "RUNNING")
                    .put("ready", true)
                    .put("startOffsetSec", 11.8)
                    .toString(),
            ),
        )
        val status = client().sessionStatus("tv000002").status!!
        assertEquals(11.8, status.startOffsetSec, 1e-9)
    }
```

- [ ] **Step 2: 运行测试确认失败**

Run: `./kotlin-tv/gradlew -p kotlin-tv :app:testDebugUnitTest --tests "com.hongguotv.nativeapp.RelayPlaybackStateTest" --tests "com.hongguotv.nativeapp.RelayClientTest"`

Expected: 编译失败，缺少 `startOffsetSec`、`relayBaseOffsetMs` 等定义。

- [ ] **Step 3: 实现纯函数与客户端字段**

`RelayPlaybackState.kt` 的 `RelaySessionStatus` 增加字段：

```kotlin
internal data class RelaySessionStatus(
    val phase: RelayPhase,
    val ready: Boolean,
    val queuePosition: Int,
    val preparedBytes: Long,
    val totalBytes: Long,
    val speed: Double,
    val failReason: String?,
    /** 当前 HLS 时间轴 0 对应的集内起始秒；老伴机缺失时按 0。 */
    val startOffsetSec: Double = 0.0,
)
```

在 `relaySpeedWarning` 后追加纯函数：

```kotlin
/** 伴机状态里的起始秒换算为 HLS 时间轴 0 对应的集内毫秒；非法值按 0。 */
internal fun relayBaseOffsetMsOf(startOffsetSec: Double): Long =
    if (!startOffsetSec.isFinite() || startOffsetSec <= 0.0) 0L
    else (startOffsetSec * 1000.0).toLong()

/** 播放器 HLS 时间轴位置换算为集内绝对位置。 */
internal fun relayEpisodePosition(baseOffsetMs: Long, playerPositionMs: Long): Long =
    baseOffsetMs.coerceAtLeast(0L) + playerPositionMs.coerceAtLeast(0L)

/** 集内绝对位置换算为当前伴机播放器的 HLS 时间轴位置，不早于 0。 */
internal fun relayPlayerPosition(baseOffsetMs: Long, episodePositionMs: Long): Long =
    (episodePositionMs - baseOffsetMs.coerceAtLeast(0L)).coerceAtLeast(0L)

/** 起播锚定的目标相对位置：把请求的集内位置换算到当前会话的 HLS 时间轴。 */
internal fun relayTargetPlayerPosition(baseOffsetMs: Long, requestedEpisodeMs: Long): Long =
    relayPlayerPosition(baseOffsetMs, requestedEpisodeMs)

/** 仅 protocolVersion>=3 且目标位置大于 0 时发送 offsetSec，老伴机保持原请求形态。 */
internal fun relayShouldSendOffset(protocolVersion: Int, positionMs: Long): Boolean =
    protocolVersion >= 3 && positionMs > 0L
```

`RelayClient.kt`：

1. `RelayPlayback` 增加默认字段：

```kotlin
internal data class RelayPlayback(
    val sessionId: String,
    val hlsUrl: String,
    val qualityLabel: String,
    /** 当前 HLS 时间轴 0 对应的集内毫秒；老伴机为 0。 */
    val baseOffsetMs: Long = 0L,
)
```

2. `toRelaySessionStatus` 增加解析：

```kotlin
    private fun JSONObject.toRelaySessionStatus(): RelaySessionStatus =
        RelaySessionStatus(
            phase = RelayPhase.parse(optNonBlankString("state")),
            ready = optBoolean("ready", false),
            queuePosition = optDouble("queuePosition", 0.0).toInt(),
            preparedBytes = optDouble("preparedBytes", 0.0).toLong(),
            totalBytes = optDouble("totalBytes", 0.0).toLong(),
            speed = optDouble("speed", Double.NaN),
            failReason = optNonBlankString("failReason"),
            startOffsetSec = optDouble("startOffsetSec", 0.0),
        )
```

3. `createSession` 签名与 payload 修改：

```kotlin
    fun createSession(
        videoUrl: String,
        keyB64: String?,
        quality: String,
        codec: String,
        sessionId: String? = null,
        async: Boolean = false,
        offsetSec: Double? = null,
    ): RelayCreateResult {
        val payload = JSONObject().put("url", videoUrl).put("quality", quality).put("codec", codec)
        if (keyB64 != null) payload.put("keyB64", keyB64)
        // 老伴机不识别新字段时保持原请求形态；显式 async=false 也不发送该字段。
        if (!sessionId.isNullOrBlank()) payload.put("sessionId", sessionId)
        if (async) payload.put("async", true)
        if (offsetSec != null) payload.put("offsetSec", offsetSec)
```

- [ ] **Step 4: 运行测试确认通过**

Run: `./kotlin-tv/gradlew -p kotlin-tv :app:testDebugUnitTest --tests "com.hongguotv.nativeapp.RelayPlaybackStateTest" --tests "com.hongguotv.nativeapp.RelayClientTest"`

Expected: `BUILD SUCCESSFUL`。

- [ ] **Step 5: 提交**

```bash
git add kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/RelayPlaybackState.kt kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/RelayClient.kt kotlin-tv/app/src/test/kotlin/com/hongguotv/nativeapp/RelayPlaybackStateTest.kt kotlin-tv/app/src/test/kotlin/com/hongguotv/nativeapp/RelayClientTest.kt
git commit -m "feat: TV 伴机客户端支持起始偏移与基准位置换算"
```

---

### Task 4: TV 播放器接入基准偏移与一次性起播锚定

**Files:**
- Modify: `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/MainActivity.kt:68-85, 398-401, 3002-3017, 3588-3589, 3824-3840, 3934-3947, 3954-4002, 4034-4070, 4098-4109, 4127-4134, 4704-4717, 4748-4757, 4785-4790, 4858-4873, 5093-5106, 5186-5225`

- [ ] **Step 1: 修改字段与协议发送**

在 `MainActivity.kt` 伴机状态字段（`relaySlowCount` 附近）增加：

```kotlin
    // 伴机 HLS 时间轴 0 对应的集内毫秒（直接播放或老伴机为 0），统一进度换算基准。
    private var relayBaseOffsetMs = 0L
    // 伴机起播一次性锚定：时间轴就绪后跳到目标相对位置，避免直播默认起播跳秒。
    private var relayAnchorPending = false
    private var relayAnchorTargetMs = 0L
```

`relayOpen` 签名增加 `startPositionMs: Long`，并在协议判断处改为：

```kotlin
    private fun relayOpen(
        episodeId: String,
        requestId: String,
        reuse: ReusableRelayWait?,
        ticket: Int,
        startPositionMs: Long,
    ): RelayPlayback {
```

```kotlin
        val protocolVersion = health.optInt("protocolVersion", 0)
        val newProtocol = protocolVersion >= 2
```

`createSession` 调用增加偏移参数：

```kotlin
        val created =
            client.createSession(
                pick.url,
                keyB64,
                if (pick.quality > 0) "${pick.quality}P" else "自动",
                pick.codec,
                sessionId = if (newProtocol) requestId else null,
                async = newProtocol,
                offsetSec =
                    if (relayShouldSendOffset(protocolVersion, startPositionMs)) {
                        startPositionMs / 1000.0
                    } else {
                        null
                    },
            )
```

`awaitRelayReady` 的 ready 返回改为携带基准偏移：

```kotlin
                // ready 是起播的唯一依据；RUNNING 但没有分段时仍继续等待。
                if (status.ready) {
                    return RelayPlayback(
                        sessionId,
                        hlsUrl,
                        qualityLabel,
                        relayBaseOffsetMsOf(status.startOffsetSec),
                    )
                }
```

- [ ] **Step 2: 接入起播回调与锚定**

`attemptRelayPlayback` 中调用 `relayOpen` 时传入位置：

```kotlin
        work(
            { relayOpen(requestedId, requestId, reuse, ticket, position) },
            { result ->
```

成功回调中在 `startRelaySource` 前设置基准偏移：

```kotlin
                // 成功以服务端返回的实际 ID 为准；老伴机 200 的 ID 可能与预生成意图不同。
                registerCreatedRelaySession(requestId, result.sessionId, relayStore.host)
                reusableRelayWait = null
                relayReuseForFailure = null
                relayBaseOffsetMs = result.baseOffsetMs
```

`startRelaySource` 中改为先换算相对位置并登记锚定：

```kotlin
    private fun startRelaySource(
        p: ExoPlayer,
        hlsUrl: String,
        id: String,
        position: Long,
        qualityLabel: String,
    ) {
        p.stop()
        p.clearMediaItems()
        playbackReady = false
        playError = false
        panel = false
        relayWaiting = false
        quality = "伴机转码 $qualityLabel"
        progressBar.visibility = View.VISIBLE
        playbackText.text = "正在由伴机转码…"
        controls.removeAllViews()
        controls.visibility = View.GONE
        val relativeTarget = relayPlayerPosition(relayBaseOffsetMs, position)
        relayAnchorTargetMs = relativeTarget
        relayAnchorPending = true
        val source =
            androidx.media3.exoplayer.hls.HlsMediaSource.Factory(
                androidx.media3.datasource.DefaultDataSource.Factory(this),
            )
                .createMediaSource(
                    MediaItem.Builder()
                        .setMediaId(id)
                        .setUri(hlsUrl)
                        .setMimeType(MimeTypes.APPLICATION_M3U8)
                        .build(),
                )
        p.setMediaSource(source)
        p.seekTo(relativeTarget)
        p.prepare()
        // 倍速偏好对伴机源同样生效：此前切换伴机后会回落 1 倍速，需手动重按倍速。
        p.setPlaybackSpeed(library.playbackSpeed)
        p.playWhenReady = foreground && requestedAutoplay && !pausedForLifecycle
    }
```

在伴机专用 `relayListener` 中增加锚定函数与时间轴回调，并在 `onPlaybackStateChanged` 开头调用：

```kotlin
                        private fun anchorRelayStartIfNeeded() {
                            if (!relayAnchorPending || p.currentTimeline.isEmpty) return
                            relayAnchorPending = false
                            p.seekTo(relayAnchorTargetMs)
                        }

                        override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                            if (active()) anchorRelayStartIfNeeded()
                        }
```

`onPlaybackStateChanged` 中：

```kotlin
                        override fun onPlaybackStateChanged(state: Int) {
                            if (!active()) return
                            anchorRelayStartIfNeeded()
                            if (state == Player.STATE_READY) {
                                playbackReady = true
                                episodeDuration = relayEpisodePosition(relayBaseOffsetMs, p.duration.coerceAtLeast(0))
                                if (hud.visibility == View.VISIBLE) updatePlaybackText()
                            }
```

- [ ] **Step 3: 重置与统一进度换算**

`playEpisode` 中 `relaySourceStartedRequest = null` 后追加：

```kotlin
        relayBaseOffsetMs = 0L
        relayAnchorPending = false
        relayAnchorTargetMs = 0L
```

`releasePlayer` 中 `pendingSeek = null` 后追加：

```kotlin
        relayBaseOffsetMs = 0L
        relayAnchorPending = false
        relayAnchorTargetMs = 0L
```

`seekRunnable` 改为：

```kotlin
    private val seekRunnable = Runnable {
        pendingSeek?.let { player?.seekTo(relayPlayerPosition(relayBaseOffsetMs, it)) }
        pendingSeek = null
    }
```

`currentPosition()` 改为：

```kotlin
    private fun currentPosition(): Long =
        pendingSeek ?: player?.currentPosition?.takeIf { playbackReady }
            ?.let { relayEpisodePosition(relayBaseOffsetMs, it) } ?: startPosition
```

`updatePlaybackText()` 中位置与时长改为：

```kotlin
        val duration = relayEpisodePosition(relayBaseOffsetMs, p.duration.coerceAtLeast(0))
        val position = pendingSeek ?: relayEpisodePosition(relayBaseOffsetMs, p.currentPosition)
```

`seekTo(position: Long)` 改为：

```kotlin
    private fun seekTo(position: Long) {
        val p = player ?: return
        if (!playbackReady || p.duration <= 0) return
        main.removeCallbacks(seekRunnable)
        pendingSeek = null
        val relative = relayPlayerPosition(relayBaseOffsetMs, position)
        p.seekTo(relative.coerceIn(0, (p.duration - 500).coerceAtLeast(0)))
        updatePlaybackText()
        syncMediaSession()
        showHud()
    }
```

`syncMediaSession()` 中媒体时长改为：

```kotlin
            relayEpisodePosition(relayBaseOffsetMs, p?.duration?.coerceAtLeast(0) ?: 0),
```

`seek(direction: Int, repeat: Int)` 改为：

```kotlin
    private fun seek(direction: Int, repeat: Int) {
        val p = player ?: return
        if (!playbackReady) return
        val duration = relayEpisodePosition(relayBaseOffsetMs, p.duration)
        if (duration <= 0) return
        val step = if (repeat > 4) 30000 else 10000
        val basePosition = pendingSeek ?: relayEpisodePosition(relayBaseOffsetMs, p.currentPosition)
        pendingSeek =
            (basePosition + direction * step).coerceIn(
                0,
                (duration - 500).coerceAtLeast(0),
            )
        main.removeCallbacks(seekRunnable)
        main.postDelayed(seekRunnable, 250)
        updatePlaybackText()
        showHud()
    }
```

`saveProgress()` 中进度与时长改为：

```kotlin
                relayEpisodePosition(relayBaseOffsetMs, p.currentPosition.coerceAtLeast(0)),
                relayEpisodePosition(relayBaseOffsetMs, p.duration.coerceAtLeast(0)),
```

- [ ] **Step 4: 编译并运行 TV 测试**

Run: `./kotlin-tv/gradlew -p kotlin-tv :app:compileDebugKotlin :app:testDebugUnitTest`

Expected: `BUILD SUCCESSFUL`。

- [ ] **Step 5: 提交**

```bash
git add kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/MainActivity.kt
git commit -m "fix: TV 伴机起播锚定并按基准偏移换算进度"
```

---

### Task 5: 同步设计文档与用户文档

**Files:**
- Modify: `docs/superpowers/specs/2026-12-20-relay-start-anchor-design.md`
- Modify: `relay/README.md`
- Modify: `relay/CHANGELOG.md`
- Modify: `README.md`
- Modify: `kotlin-tv/README.md`

- [ ] **Step 1: 修正设计文档钳制细节**

将 §4.1 中“偏移超过片长时在 `Session` 内钳制到有效范围（不超过最后样本时间并留 1 秒余量），避免 ffmpeg 空输出”改为：

```markdown
- 偏移超过片长时在 `Session` 内钳制到有效范围（估算片长 = 最后样本 dts 加一帧步长，保留 1ms 余量），避免 ffmpeg 空输出。
```

- [ ] **Step 2: 同步伴机文档**

在 `relay/README.md` 的协议表与说明中：

- `GET /health` 的 `protocolVersion=2` 改为 `protocolVersion=3`。
- `POST /session` 说明增加可选 `offsetSec`（Double，缺省 0，必须有限且 ≥ 0；会话从该偏移开始转码，HLS 时间轴从 0 重新计时）。
- `GET /session/{id}` 字段说明增加 `startOffsetSec`（实际吸附后的起始秒）。
- HLS 说明补充：返回 `.m3u8` 时注入 `#EXT-X-START:TIME-OFFSET=0.0`，让播放器默认从播放列表起点起播。

在 `relay/CHANGELOG.md` 顶部当前版本下追加：

```markdown
- 协议 v3：`POST /session` 支持可选 `offsetSec` 起始偏移，`GET /session/{id}` 返回 `startOffsetSec`；HLS 播放列表响应注入 `#EXT-X-START:TIME-OFFSET=0.0`，避免 TV 加载期间伴机提前转码导致起播跳秒。
```

- [ ] **Step 3: 同步主文档**

在 `README.md` 和 `kotlin-tv/README.md` 的伴机播放说明处补充一句用户可见行为：

```markdown
伴机起播会从本次期望的观看位置开始（新伴机支持按起始偏移直接转码），避免等待加载后跳过开头几秒；老版本伴机保持兼容。
```

- [ ] **Step 4: 提交文档**

```bash
git add docs/superpowers/specs/2026-12-20-relay-start-anchor-design.md relay/README.md relay/CHANGELOG.md README.md kotlin-tv/README.md
git commit -m "docs: 同步伴机起播锚定与协议 v3 说明"
```

---

### Task 6: 全量本地检查与测试包交付

**Files:**
- Verify: `relay/backend`, `kotlin-tv/core`, `kotlin-tv/app`

- [ ] **Step 1: 运行伴机全部测试**

Run: `./kotlin-tv/gradlew -p relay :relay:test`

Expected: `BUILD SUCCESSFUL`。

- [ ] **Step 2: 运行 TV 检查与构建**

Run: `./kotlin-tv/gradlew -p kotlin-tv :core:test :app:testDebugUnitTest :app:assembleDebug :app:lintDebug`

Expected: `BUILD SUCCESSFUL`，生成 debug APK。

- [ ] **Step 3: 构建伴机测试包**

Run: `./kotlin-tv/gradlew -p relay :relay:jpackageCompanion`

Expected: `BUILD SUCCESSFUL`，产物位于 `relay/backend/build/jpackage/` 或既有输出目录；不修改正式版本号。

- [ ] **Step 4: 检查提交与工作区**

Run: `git status --short && git log --oneline -6`

Expected: 工作区干净（除构建产物被忽略外无未跟踪源码），提交包含 Task 1-5 的中文提交信息。

- [ ] **Step 5: 交付测试包并推送 PR**

将 TV debug APK 与伴机测试包路径告知用户自行实机验收；按仓库约定推送 `fix-relay-start-anchor` 分支并创建 PR，说明验证结果与实机验收步骤。
