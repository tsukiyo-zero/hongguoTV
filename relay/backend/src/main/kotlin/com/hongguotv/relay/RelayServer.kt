// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.relay

import com.hongguotv.core.Mp4SampleTable
import com.hongguotv.core.RelaySourcePicker
import com.hongguotv.core.StreamInfo
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** 伴机 REST 服务：/health、/session 生命周期、HLS 分段与音频回环。 */
class RelayServer(
    port: Int,
    private val manager: SessionManager,
    private val publicBase: String,
    private val version: String,
    private val encoder: String,
    private val ffmpegOk: Boolean,
    private val ffmpegPath: String,
    private val relayToken: String,
    /** 伴机可转码的供给侧编码族（codec_type 词表子集），TV 端据此决定是否发起兜底。 */
    private val caps: List<String>,
    private val activitySink: (String) -> Unit,
    private val sourceFactory: (StreamInfo) -> VideoSource,
) {
    /** 排队会话尚未进入 start，取流参数随 SessionEntry 保存；指纹只用于同 ID 内容冲突判断。 */
    private data class StartRequest(
        val info: StreamInfo,
        val codec: String,
        /** 仅用于异常信息精确脱敏；启动上下文读取后立即随引用一起释放。 */
        val keyB64: String,
        /** 会话首次转码的起始偏移秒；缺省 0 保持旧协议行为。 */
        val offsetSec: Double = 0.0,
    )

    private val server = HttpServer.create(InetSocketAddress(port), 16)
    private val httpExecutor = Executors.newFixedThreadPool(16) { task ->
        Thread(task, "relay-http").apply { isDaemon = true }
    }
    private val listenPort: Int get() = server.address.port
    private var onShow: (() -> Unit)? = null

    init {
        // RelayMain 仍持有同一个 manager 负责 idle sweep 和 shutdown；真实启动依赖在服务器构造时注入，
        // 因此不会出现“manager 构造时 server 尚未创建”的循环依赖或空 start。
        manager.installStart { entry ->
            val request = entry.startContext as? StartRequest
                ?: error("会话缺少取流参数")
            // 只在本次启动读取后释放引用；同 ID 重试拿到的是同一个 entry，不会覆盖原始请求。
            entry.startContext = null
            startSession(entry, request.info, request.codec, request.keyB64, request.offsetSec)
        }
    }

    /** 注册「唤出状态窗口」回调（重复双击时由第二实例经 /show 唤醒第一实例）。 */
    fun setOnShow(callback: () -> Unit) {
        onShow = callback
    }

    fun start() {
        // 旧同步创建仍可能阻塞到首个 ffmpeg 启动；16 个 HTTP 工作线程避免两个旧请求占满全部线程后，
        // 健康检查、状态轮询和 DELETE 也无法响应。阻塞准备本身不持有 manager 的管理锁。
        server.executor = httpExecutor
        server.createContext("/") { handle(it) }
        server.start()
    }

    fun stop() {
        server.stop(0)
        httpExecutor.shutdownNow()
    }

    /**
     * selftest 与旧调用方的同步构建入口：生成 12 位 ID，只有立即取得活跃名额才开始准备，
     * 不进入无法通过未知 ID 取消的 FIFO。正常 REST 的旧 TV 请求也走同一实现。
     */
    fun buildSession(info: StreamInfo, codec: String): Session {
        val id = newLegacySessionId()
        val keyB64 = info.key?.let { Base64.getEncoder().encodeToString(it) }.orEmpty()
        val fingerprint = fingerprint(info.url, keyB64, codec, info.quality)
        val request = StartRequest(info, codec, keyB64, 0.0)
        return manager.createSync(id, fingerprint, request) as? Session
            ?: error("同步构建必须返回真实 Session")
    }

    /**
     * 统一会话启动工厂：准备取流、解析采样表、按需扫描 RAP，最后构造真实 Session。
     * 所有阻塞调用都在 manager 锁外和会话工作线程（或旧同步 HTTP 线程）执行；
     * 每个阶段后检查 DELETE 取消信号，避免已删除会话继续下载或启动 ffmpeg。
     */
    private fun startSession(
        entry: SessionEntry,
        info: StreamInfo,
        codec: String,
        keyB64: String,
        offsetSec: Double,
    ): Session {
        val fileMode = codec.lowercase() !in setOf("bytevc2", "bvc2")
        entry.redactionKeyB64 = keyB64.takeIf(String::isNotBlank)
        entry.checkActive()
        val source = sourceFactory(info)
        // closeOnce 同时服务于 DELETE、启动失败和迟到清理：文件模式音视频共用 source 时也只关闭一次。
        val closeSource = closeOnce(source::close)
        entry.attachCancel(closeSource)
        var closeAudio: (() -> Unit)? = null
        try {
            entry.checkActive()
            source.prepare()
            entry.checkActive()
            entry.totalBytes = source.total

            val header = source.readHeader()
            entry.checkActive()
            val table =
                Mp4SampleTable.parse(header)
                    ?: throw IOException("视频轨采样表解析失败（非 progressive MP4？）")
            entry.checkActive()

            val audioSource =
                if (fileMode) {
                    // 文件模式：音频取自缓存文件，无需第二个音频回环通道，也不能重复注册同一 source。
                    source
                } else {
                    // VVC 的音频回环使用独立取流通道，必须单独注册取消动作。
                    val audio = sourceFactory(info)
                    val audioCloser = closeOnce(audio::close)
                    closeAudio = audioCloser
                    entry.attachCancel(audioCloser)
                    audio.prepare()
                    entry.checkActive()
                    audio
                }

            val rapIndices =
                if (table.syncSamples.isEmpty()) {
                    TranscodeFeed.scanSyncSamples(source, table).also { entry.checkActive() }
                } else {
                    emptyList()
                }
            println(
                "采样表（${if (fileMode) "文件模式 $codec" else "VVC 管道"}）：" +
                    "${table.samples.size} 样本，stss=${table.syncSamples.size} 项，" +
                    "带内 RAP=${rapIndices.size} 个，fps=${TranscodeFeed.frameRate(table)}",
            )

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
        } catch (problem: Throwable) {
            // 准备失败不会进入自然终态回调；主动关闭本轮已创建的取流通道，closeOnce 防止 DELETE 再关一次。
            closeSource()
            closeAudio?.invoke()
            if (problem is SessionCancelledException || entry.isCancelled()) throw problem
            // manager 会把异常类型和 message 写入 failReason；先去掉完整 URL 和本次密钥，避免签名参数外泄。
            val safeMessage = sanitizeText(
                problem.message.orEmpty(),
                listOfNotNull(keyB64.takeIf(String::isNotBlank)),
            )
            val detail = if (problem is IOException) {
                safeMessage
            } else {
                "${problem.javaClass.simpleName}: $safeMessage"
            }
            throw IOException(detail.ifBlank { problem.javaClass.simpleName }, problem)
        }
    }

    /** 取流关闭动作幂等包装；真实 RemoteVideo 与测试假源都不会因竞争执行重复 close。 */
    private fun closeOnce(action: () -> Unit): () -> Unit {
        val closed = AtomicBoolean(false)
        return {
            if (closed.compareAndSet(false, true)) runCatching { action() }
        }
    }

    private fun handle(exchange: HttpExchange) {
        try {
            val path = exchange.requestURI.path.trimEnd('/')
            val method = exchange.requestMethod
            val statusQuery = method == "GET" && Regex("/session/[A-Za-z0-9-]+").matches(path)
            val publicRead = path == "/health" || path.startsWith("/hls/") ||
                Regex("/a/[A-Za-z0-9-]+/audio\\.mp4").matches(path) || statusQuery
            val mutating = !publicRead && path != "/show"
            if (mutating && exchange.requestHeaders.getFirst("X-Relay-Token") != relayToken)
                return json(exchange, 401, JSONObject().put("error", "伴机令牌不匹配，请核对 TV 端播放设置"))
            when {
                method == "POST" && path == "/show" -> {
                    onShow?.invoke()
                    json(exchange, 200, JSONObject().put("ok", true))
                }
                method == "GET" && path == "/health" -> health(exchange)
                method == "POST" && path == "/session" -> createSession(exchange)
                method == "GET" && Regex("/session/[A-Za-z0-9-]+").matches(path) -> sessionStatus(exchange, path)
                method == "POST" && Regex("/session/[A-Za-z0-9-]+/seek").matches(path) -> seek(exchange, path)
                method == "DELETE" && Regex("/session/[A-Za-z0-9-]+").matches(path) -> stopSession(exchange, path)
                method == "GET" && path.startsWith("/hls/") -> serveHls(exchange, path)
                method == "GET" && Regex("/a/[A-Za-z0-9-]+/audio\\.mp4").matches(path) -> serveAudio(exchange, path)
                else -> json(exchange, 404, JSONObject().put("error", "not found"))
            }
        } catch (problem: Throwable) {
            runCatching {
                json(
                    exchange, 500,
                    JSONObject().put("error", sanitizeError(problem, emptyList())),
                )
            }
        } finally {
            exchange.close()
        }
    }

    private fun health(exchange: HttpExchange) {
        val (active, queued) = manager.healthCounts()
        val payload =
            JSONObject()
                .put("ok", true)
                .put("version", version)
                .put("encoder", encoder)
                .put("ffmpegOk", ffmpegOk)
                .put("caps", org.json.JSONArray(caps))
                // 多会话后不再返回全局唯一 session，避免任一设备把别人的状态当成自己的占用或速度。
                .put("activeSessions", active)
                .put("queuedSessions", queued)
                .put("sessionLimit", manager.activeLimit)
                .put("protocolVersion", PROTOCOL_VERSION)
        json(exchange, 200, payload)
    }

    /** 创建请求的已校验参数；fingerprint 只含 URL、keyB64、codec 和 quality 的摘要。 */
    private data class CreateParameters(
        val id: String,
        val async: Boolean,
        val info: StreamInfo,
        val codec: String,
        val fingerprint: String,
        val keyB64: String,
        val offsetSec: Double,
    )

    private fun createSession(exchange: HttpExchange) {
        val parameters =
            try {
                parseCreateParameters(exchange)
            } catch (problem: IllegalArgumentException) {
                return json(exchange, 400, JSONObject().put("error", problem.message ?: "请求参数无效"))
            } catch (problem: JSONException) {
                return json(exchange, 400, JSONObject().put("error", "请求 JSON 无效"))
            }

        val id = parameters.id
        // 取流上下文与新条目在 manager 的同一把锁内登记；同 ID 重试复用原 entry，不覆盖其请求。
        val request = StartRequest(parameters.info, parameters.codec, parameters.keyB64, parameters.offsetSec)

        if (parameters.async) {
            val entry =
                try {
                    manager.createAsync(id, parameters.fingerprint, request)
                } catch (busy: SessionManager.CapacityException) {
                    return json(exchange, 429, protocolError(busy.message ?: "伴机等待队列已满，请稍后重试", id))
                } catch (conflict: SessionManager.IdConflictException) {
                    return json(exchange, 409, protocolError("会话 ID 已用于其他播放内容", id))
                } catch (gone: SessionManager.GoneException) {
                    return json(exchange, 410, protocolError("会话已取消，不能以同一 ID 重建", id))
                } catch (invalid: IllegalArgumentException) {
                    return json(exchange, 400, protocolError(invalid.message ?: "sessionId 无效", id))
                }
            activitySink(
                "${stamp()} 电视(${clientIp(exchange)}) 创建会话 $id（${parameters.info.quality}，异步）",
            )
            return json(
                exchange,
                202,
                JSONObject()
                    .put("sessionId", id)
                    .put("hlsUrl", "$publicBase/hls/$id/index.m3u8")
                    .put("state", entry.phase.name)
                    .put("queuePosition", entry.queuePosition),
            )
        }

        val backend =
            try {
                manager.createSync(id, parameters.fingerprint, request)
            } catch (busy: SessionManager.CapacityException) {
                return json(exchange, 429, protocolError("伴机没有空闲转码名额，请稍后重试", id))
            } catch (conflict: SessionManager.IdConflictException) {
                return json(exchange, 409, protocolError("会话 ID 已用于其他播放内容", id))
            } catch (gone: SessionManager.GoneException) {
                return json(exchange, 410, protocolError("会话已取消，不能以同一 ID 重建", id))
            } catch (cancelled: SessionCancelledException) {
                return json(exchange, 409, protocolError("会话已停止", id))
            } catch (problem: Throwable) {
                // manager 已把具体异常类型和截断原因写入 entry.failReason；同步失败不保留可查询 entry。
                throw problem
            }
        val session = backend as? Session
            ?: return json(exchange, 500, protocolError("同步会话类型无效", id))
        session.lastAccessMs = System.currentTimeMillis()
        activitySink("${stamp()} 电视(${clientIp(exchange)}) 创建会话 $id（${parameters.info.quality}）")
        // 旧 TV 只识别 sessionId/hlsUrl；不要把新协议轮询字段作为成功前提。
        json(
            exchange, 200,
            JSONObject()
                .put("sessionId", session.id)
                .put("hlsUrl", "$publicBase/hls/${session.id}/index.m3u8"),
        )
    }

    /** 基础参数、密钥解码、编码词表和能力检查都在创建名额前完成，错误保持 400 语义。 */
    private fun parseCreateParameters(exchange: HttpExchange): CreateParameters {
        val body = JSONObject(exchange.requestBody.readBytes().toString(Charsets.UTF_8))
        val url = body.optString("url")
        require(url.startsWith("http://") || url.startsWith("https://")) { "url 无效" }
        val keyB64 = body.optString("keyB64").takeIf(String::isNotBlank).orEmpty()
        val key = keyB64.takeIf(String::isNotBlank)?.let { Base64.getDecoder().decode(it) }
        val quality = body.optString("quality").takeIf(String::isNotBlank) ?: "自动"
        // 供给侧编码标签：缺省按 bytevc2（老 TV 客户端无此字段，行为不变）；未知标签一律拒绝。
        // 白名单与 caps 判定统一走 core RelaySourcePicker，避免两端词表漂移。
        val codec = body.optString("codec").takeIf(String::isNotBlank) ?: "bytevc2"
        require(codec.lowercase() in RelaySourcePicker.KNOWN_CODEC_LABELS) {
            "不支持的编码标签：$codec"
        }
        require(RelaySourcePicker.capsAllow(caps, codec)) {
            "伴机 ffmpeg 不支持该编码（版本过旧？）：$codec"
        }
        val id =
            if (body.has("sessionId")) body.optString("sessionId") else newLegacySessionId()
        require(id.matches(SESSION_ID_REGEX)) { "sessionId 无效" }
        val async = body.optBoolean("async", false)
        val offsetSec =
            if (body.has("offsetSec")) body.optDouble("offsetSec", Double.NaN) else 0.0
        require(offsetSec.isFinite() && offsetSec >= 0.0) { "offsetSec 无效" }
        val fingerprint = fingerprint(url, keyB64, codec, quality)
        return CreateParameters(id, async, StreamInfo(url, key, quality), codec, fingerprint, keyB64, offsetSec)
    }

    private fun sessionStatus(exchange: HttpExchange, path: String) {
        val id = path.removePrefix("/session/")
        val entry = manager.entry(id)
        if (entry == null) {
            return if (manager.gone(id)) {
                json(exchange, 410, protocolError("会话已取消，不能以同一 ID 重建", id))
            } else {
                json(exchange, 404, protocolError("会话不存在", id))
            }
        }
        // 状态轮询也是活跃访问；排队、准备中和运行中的会话都能由各自 TV 独立续期。
        entry.touch()
        val backend = entry.session
        val status = backend?.status()
        val session = backend as? Session
        val positionSec = status?.positionSec ?: 0.0
        val elapsedSec = session?.takeIf { it.startedAtMs > 0L }?.let {
            (System.currentTimeMillis() - it.startedAtMs) / 1000.0
        } ?: 0.0
        val speed =
            if (session != null && elapsedSec > 1.0) {
                Math.round(positionSec / elapsedSec * 10) / 10.0
            } else {
                null
            }
        val failReason = (entry.failReason ?: status?.failReason)?.let {
            sanitizeText(it, listOfNotNull(entry.redactionKeyB64))
        }
        val payload =
            JSONObject()
                .put("sessionId", id)
                .put("state", entry.phase.name)
                .put("ready", isReady(entry))
                .put("queuePosition", entry.queuePosition)
                .put("preparedBytes", entry.preparedBytes)
                .put("totalBytes", entry.totalBytes)
                .put("positionSec", positionSec)
                .put("startOffsetSec", status?.startOffsetSec ?: 0.0)
                // JSONObject.put(key, null) 会删除键；显式 NULL 才能保证旧端看到稳定字段。
                .put("speed", speed ?: JSONObject.NULL)
                .put("failReason", failReason ?: JSONObject.NULL)
        json(exchange, 200, payload)
    }

    /** ready 的最低条件：播放列表和至少一个普通 TS 分段都已落盘，不能只看 ffmpeg 进程。 */
    private fun isReady(entry: SessionEntry): Boolean {
        val dir = entry.workDir.toFile()
        if (!java.io.File(dir, "index.m3u8").isFile) return false
        return dir.listFiles()?.any { file ->
            file.isFile && file.name.startsWith("seg") && file.name.endsWith(".ts")
        } == true
    }

    private fun seek(exchange: HttpExchange, path: String) {
        val id = path.removePrefix("/session/").removeSuffix("/seek")
        val entry = manager.entry(id)
            ?: return json(
                exchange,
                if (manager.gone(id)) 410 else 404,
                JSONObject().put("error", if (manager.gone(id)) "会话已取消" else "会话不存在"),
            )
        val offsetSec =
            try {
                val body = JSONObject(exchange.requestBody.readBytes().toString(Charsets.UTF_8))
                body.optDouble("offsetSec", 0.0).also { require(it >= 0) { "offsetSec 无效" } }
            } catch (problem: IllegalArgumentException) {
                return json(exchange, 400, JSONObject().put("error", problem.message ?: "offsetSec 无效"))
            } catch (problem: JSONException) {
                return json(exchange, 400, JSONObject().put("error", "请求 JSON 无效"))
            }
        val session = entry.session as? Session
            ?: return json(exchange, 409, JSONObject().put("error", "会话尚未准备完成"))
        val accepted =
            try {
                session.seek(offsetSec)
            } catch (_: SessionCancelledException) {
                return json(exchange, 409, JSONObject().put("error", "会话已停止"))
            }
        if (!accepted) return json(exchange, 409, JSONObject().put("error", "会话已停止"))
        // onStarting 在 seek 重启时也会写入 STARTING；进程创建并同步返回后恢复 RUNNING。
        // 若极短 ffmpeg 已先通知 COMPLETED/FAILED，updatePhase 的终态保护会保留终态。
        if (session.alive) entry.updatePhase(SessionPhase.RUNNING)
        entry.touch()
        activitySink("${stamp()} 电视(${clientIp(exchange)}) 拖动进度（会话 $id）→ ${offsetSec.toInt()}s")
        json(exchange, 200, JSONObject().put("ok", true))
    }

    private fun stopSession(exchange: HttpExchange, path: String) {
        val id = path.removePrefix("/session/")
        val stopped = manager.stop(id)
        if (stopped) activitySink("${stamp()} 电视(${clientIp(exchange)}) 结束会话 $id")
        // DELETE 对未知 ID 和重复删除都返回成功；墓碑由 manager 保留，迟到创建得到 410。
        json(exchange, 200, JSONObject().put("ok", true))
    }

    private fun serveHls(exchange: HttpExchange, path: String) {
        val rest = path.removePrefix("/hls/")
        val slash = rest.indexOf('/')
        if (slash <= 0) return json(exchange, 404, JSONObject().put("error", "not found"))
        val id = rest.take(slash)
        val name = rest.substring(slash + 1)
        if (!Regex("[A-Za-z0-9_.-]+").matches(name)) return json(exchange, 404, JSONObject().put("error", "not found"))
        val entry = manager.entry(id) ?: return json(exchange, 404, JSONObject().put("error", "会话不存在"))
        val backend = entry.session ?: return json(exchange, 409, JSONObject().put("error", "会话正在准备"))
        val file = backend.workDir.resolve(name).toFile()
        if (!file.isFile) return json(exchange, 404, JSONObject().put("error", "分段未生成"))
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
    }

    /** 解密后整份 MP4 按 Range 服务，供 ffmpeg 第二输入 demux AAC。 */
    private fun serveAudio(exchange: HttpExchange, path: String) {
        val id = path.removePrefix("/a/").removeSuffix("/audio.mp4")
        val entry = manager.entry(id) ?: return json(exchange, 404, JSONObject().put("error", "会话不存在"))
        val session = entry.session as? Session
            ?: return json(exchange, 409, JSONObject().put("error", "音频源尚未准备完成"))
        val total = session.audioSource.total
        val range = exchange.requestHeaders.getFirst("Range")
        val match = range?.let { Regex("bytes=(\\d+)-(\\d*)").matchEntire(it) }
        val start = match?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val end = (match?.groupValues?.get(2)?.toLongOrNull() ?: (total - 1)).coerceAtMost(total - 1)
        if ((range != null && match == null) || start > end || start >= total) {
            exchange.responseHeaders.set("Content-Range", "bytes */$total")
            exchange.sendResponseHeaders(416, -1)
            return
        }
        exchange.responseHeaders.set("Content-Type", "video/mp4")
        exchange.responseHeaders.set("Accept-Ranges", "bytes")
        exchange.responseHeaders.set("Cache-Control", "no-store")
        val count = end - start + 1
        if (range != null) exchange.responseHeaders.set("Content-Range", "bytes $start-$end/$total")
        exchange.responseHeaders.set("Content-Length", count.toString())
        if (exchange.requestMethod == "HEAD") {
            exchange.sendResponseHeaders(if (range != null) 206 else 200, -1)
            entry.touch()
            return
        }
        exchange.sendResponseHeaders(if (range != null) 206 else 200, count)
        entry.touch()
        val chunk = ByteArray(256 * 1024)
        var offset = start
        exchange.responseBody.use { out ->
            while (offset <= end) {
                val n = minOf(chunk.size.toLong(), end - offset + 1).toInt()
                val bytes = session.audioSource.read(offset, n)
                if (bytes.isEmpty()) break
                out.write(bytes)
                offset += n
            }
        }
    }

    /** 新 TV 会话 ID 与旧 TV 生成 ID 共用安全字符集；旧 ID 固定 12 位，满足新管理器最小长度。 */
    private fun newLegacySessionId(): String =
        UUID.randomUUID().toString().replace("-", "").take(12)

    /** 异常响应只保留类型和截断说明；完整 http(s) URL 与本次 keyB64 一律替换，不暴露签名或密钥。 */
    private fun sanitizeError(problem: Throwable, secrets: List<String>): String {
        val detail = sanitizeText(problem.message.orEmpty(), secrets)
        return "${problem.javaClass.simpleName}: ${detail.take(160)}"
    }

    /** 先精确替换密钥，再移除可能包含签名参数的完整 URL；空密钥不做全局替换。 */
    private fun sanitizeText(text: String, secrets: List<String>): String {
        var safe = text
        secrets.filter { it.isNotBlank() }.forEach { secret ->
            safe = safe.replace(secret, "<key>")
        }
        return safe.replace(Regex("https?://[^\\s\"']+"), "<url>").take(160)
    }

    /** 按协议规定的 URL+keyB64+codec+quality 顺序计算 SHA-256；日志只记录会话 ID 和清晰度。 */
    private fun fingerprint(url: String, keyB64: String, codec: String, quality: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(url.toByteArray(Charsets.UTF_8))
        digest.update(keyB64.toByteArray(Charsets.UTF_8))
        digest.update(codec.toByteArray(Charsets.UTF_8))
        digest.update(quality.toByteArray(Charsets.UTF_8))
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun protocolError(message: String, id: String): JSONObject =
        JSONObject().put("error", message).put("sessionId", id)

    private fun clientIp(exchange: HttpExchange): String =
        runCatching { exchange.remoteAddress.address.hostAddress }.getOrDefault("未知设备")

    private fun stamp(): String =
        java.time.LocalTime.now().format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss"))

    private fun json(exchange: HttpExchange, status: Int, payload: JSONObject) {
        val bytes = payload.toString().toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    companion object {
        /** REST 会话协议版本；旧 TV 忽略该字段，新 TV 据此启用 202/轮询流程。 */
        private const val PROTOCOL_VERSION = 3

        /** 新协议 ID 必须为 8–64 位字母、数字或连字符，先校验再映射工作目录。 */
        private val SESSION_ID_REGEX = Regex("[A-Za-z0-9-]{8,64}")
    }
}
