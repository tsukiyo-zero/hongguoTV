// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.relay

import com.hongguotv.core.Mp4SampleTable
import com.hongguotv.core.RelayGeometry
import java.io.BufferedOutputStream
import java.io.File
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * 单个转码会话：解密取流 → HLS（H.264 + AAC copy）。
 * 两种输入模式按供给侧 codec 分派：
 * - bytevc2/bvc2（VVC）：样本表 → Annex-B → ffmpeg stdin 管道（-f vvc），音频走 audioUrl 回环；
 * - 其他（bytevc1=标准 hvc1 MP4）：解密整文件缓存 input.mp4 → ffmpeg 输入级 -ss 直读 demux，
 *   无需样本表重组/NAL 分派/显式帧率，seek=换 -ss 重启（短剧全集体积小，缓存成本可忽略）。
 * 状态机 RUNNING → COMPLETED/FAILED；seek = 按新起点重启转码进程；stop = 终结并清理。
 * 世代计数用于让旧喂帧/守望线程在新一轮启动后静默退出，避免误报失败。
 */
class Session(
    override val id: String,
    val source: VideoSource,
    /** 音频回环服务专用取流通道：与喂帧线程物理隔离，避免共享取流状态的并发污染。文件模式不使用。 */
    val audioSource: VideoSource,
    private val table: Mp4SampleTable.Table,
    /** 带内扫描的真实随机访问点下标（stss 缺失时由 buildSession 扫描得出）。文件模式不使用。 */
    private val rapIndices: List<Int>,
    override val workDir: Path,
    private val audioUrl: String,
    private val ffmpegPath: String,
    private val encoder: String,
    /** 供给侧编码标签（video_meta.codec_type），决定输入模式。 */
    val codec: String = "bytevc2",
    /** 文件模式缓存上限；默认 [MAX_INPUT_BYTES]，测试注入小值以快速验证超限语义。 */
    private val inputLimitBytes: Long = MAX_INPUT_BYTES,
    /** 管理器取消信号；下载每个分块前后及喂帧循环检查，stop/seek 不使用该信号。 */
    private val cancelled: () -> Boolean = { false },
    /** 文件缓存已落盘字节和源总大小；仅用于准备阶段进度展示，不暴露请求头或密钥。 */
    private val onProgress: (read: Long, total: Long) -> Unit = { _, _ -> },
    /** ffmpeg 即将启动时通知管理器进入 STARTING；seek 重启也属于同一会话。 */
    private val onStarting: () -> Unit = {},
    /** 会话自然完成或失败的唯一终态通知；STOPPED/取消及 seek 重启均不触发。 */
    private val onTerminal: (State) -> Unit = {},
    /** 会话首次转码的起始偏移秒；默认 0 保持老伴机与 selftest 行为。 */
    initialOffsetSec: Double = 0.0,
) : SessionBackend {
    enum class State { RUNNING, COMPLETED, FAILED, STOPPED }

    private val fileMode = codec.lowercase() !in setOf("bytevc2", "bvc2")
    private val inputFile = workDir.resolve(INPUT_FILE)
    private val progressFile = workDir.resolve("progress.txt")
    /** seek 吸附用的同步样本集：stss 在表里直接用；stss 缺失时用 buildSession 带内扫描的 RAP 下标。 */
    private val seekSync: List<Int> = table.syncSamples.ifEmpty { rapIndices }

    @Volatile var state = State.RUNNING
        private set
    @Volatile var failReason: String? = null
        private set
    @Volatile var positionUs = 0L
        private set
    /** 当前 HLS 时间轴 0 对应的集内秒数；与 `-progress` 的 `positionUs` 分离，不被其覆盖。 */
    @Volatile var baseOffsetSec = 0.0
        private set
    @Volatile var startIdx = 0
        private set
    @Volatile var startedAtMs = 0L
        private set
    @Volatile override var lastAccessMs = System.currentTimeMillis()

    private val generation = AtomicLong(0)
    private val stopping = AtomicBoolean(false)
    /** feed 与 watch 可能同时失败；独立 CAS 保证会话级终态回调最多一次。 */
    private val terminalNotified = AtomicBoolean(false)
    private var process: Process? = null
    private var feedThread: Thread? = null

    override val alive: Boolean get() = state == State.RUNNING
    val indexFile: Path = workDir.resolve("index.m3u8")

    init {
        start(initialOffsetSec)
    }

    /** 启动/重启转码；offsetSec 为点播进度目标（微秒换算见 TranscodeFeed.startIndex）。 */
    @Synchronized
    fun start(offsetSec: Double) {
        if (stopping.get() || state == State.STOPPED) {
            throw SessionCancelledException()
        }
        if (cancelled()) throw SessionCancelledException()
        // 先让旧 feed/watch 世代失效，再停止旧进程，避免 seek 间隙收到旧进程退出码。
        val gen = generation.incrementAndGet()
        // seek 可从 COMPLETED/FAILED 重新启动；准备期间恢复 RUNNING，确保本次失败能写入状态。
        state = State.RUNNING
        failReason = null
        stopProcess()
        if (cancelled()) throw SessionCancelledException()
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
                // 音频重编码 AAC：流复制在 seek 后时间轴会与视频分段错位，重编码让音视频
                // 时间戳同源严格对齐。
                val seekSec = TranscodeFeed.seekSeconds(table, seekSync, requestedOffsetSec)
                positionUs = (seekSec * 1_000_000).toLong()
                baseOffsetSec = seekSec
                listOf(
                    ffmpegPath, "-hide_banner", "-loglevel", "error", "-nostdin",
                    "-ss", seekSec.toString(),
                    "-i", inputFile.toString(),
                    "-map", "0:v:0", "-map", "0:a:0?",
                    *geometryArgs.toTypedArray(),
                    "-c:v", encoder, "-b:v", bitrate, "-g", "50",
                    *AUDIO_ARGS,
                    "-progress", progressFile.toString(),
                    "-f", "hls", "-hls_time", "2", "-hls_list_size", "0",
                    "-hls_playlist_type", "event",
                    "-hls_segment_filename", workDir.resolve("seg%05d.ts").toString(),
                    index,
                )
            } else {
                val idx = TranscodeFeed.startIndex(table, (requestedOffsetSec * 1_000_000).toLong(), rapIndices)
                startIdx = idx
                positionUs = table.samples.getOrNull(idx)?.dts ?: 0L
                baseOffsetSec = positionUs / 1_000_000.0
                listOf(
                    ffmpegPath, "-hide_banner", "-loglevel", "error", "-nostdin",
                    "-f", "vvc", "-r", TranscodeFeed.frameRate(table), "-i", "pipe:0",
                    "-ignore_unknown", "-i", audioUrl,
                    "-map", "0:v", "-map", "1:a",
                    *geometryArgs.toTypedArray(),
                    "-c:v", encoder, "-b:v", bitrate, "-g", "50",
                    *AUDIO_ARGS,
                    "-f", "hls", "-hls_time", "2", "-hls_list_size", "0",
                    "-hls_playlist_type", "event",
                    "-hls_segment_filename", workDir.resolve("seg%05d.ts").toString(),
                    index,
                )
            }
        if (cancelled()) throw SessionCancelledException()
        // 进程真正创建前才进入 STARTING；下载、采样表扫描和命令构建仍属于 PREPARING。
        onStarting()
        // onStarting 与 DELETE 可能竞争；回调返回后必须再检查，避免停止后仍创建进程。
        if (stopping.get() || state == State.STOPPED || cancelled()) {
            throw SessionCancelledException()
        }
        val proc = try {
            ProcessBuilder(command)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.to(workDir.resolve("ffmpeg.log").toFile()))
                .start()
        } catch (problem: Exception) {
            if (cancelled()) throw SessionCancelledException()
            finish(State.FAILED, "ffmpeg 启动失败：${problem.message?.take(120)}", gen)
            throw problem
        }
        if (cancelled()) {
            runCatching { proc.destroyForcibly() }
            throw SessionCancelledException()
        }
        process = proc
        state = State.RUNNING
        failReason = null
        if (fileMode) {
            // 无喂帧线程；进度由 watch 从 -progress 产物解析（out_time_us）。
            // positionUs 已在命令构建时按吸附后的 seekSec 置初值，交由 watch 跟随。
        } else {
            feedThread =
                thread(isDaemon = true, name = "feed-$id") { feed(proc, startIdx, gen) }
        }
        thread(isDaemon = true, name = "watch-$id") { watch(proc, gen) }
    }

    /** seek = 按新起点重启转码。 */
    @Synchronized
    override fun seek(offsetSec: Double): Boolean {
        if (stopping.get() || state == State.STOPPED) return false
        start(offsetSec)
        return true
    }

    /** HLS、音频和状态访问只刷新本会话；旧 REST 仍可直接写 lastAccessMs。 */
    override fun touch() {
        lastAccessMs = System.currentTimeMillis()
    }

    /** 管理器状态快照；速度计算仍由 RelayServer 按原有 startedAtMs 算法负责。 */
    override fun status(): SessionBackendStatus = SessionBackendStatus(
        positionSec = positionUs / 1_000_000.0,
        failReason = failReason,
        startOffsetSec = baseOffsetSec,
    )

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

    @Synchronized
    override fun stop() {
        stopping.set(true)
        state = State.STOPPED
        stopProcess()
        workDir.toFile().deleteRecursively()
    }

    private fun feed(proc: Process, startIndex: Int, gen: Long) {
        val samples = table.samples
        // 调试开关：-Dguoying.debugEs=<路径> 时镜像喂入的 Annex-B，用于核对喂帧完整性。
        val debugEs = System.getProperty("guoying.debugEs")?.let { java.io.FileOutputStream(it) }
        try {
            proc.outputStream.use { raw ->
                val stdin = BufferedOutputStream(raw, 1 shl 20)
                var index = startIndex
                while (index < samples.size && !stopping.get()) {
                    if (cancelled()) throw SessionCancelledException()
                    // 聚合 ≤1MB 的连续样本为一次读，减少 range 请求数。
                    val start = samples[index].offset
                    var last = index
                    while (
                        last < samples.size &&
                            samples[last].offset + samples[last].size - start <= 1_000_000
                    )
                        last++
                    if (last == index) last = index + 1
                    val spanEnd = samples[last - 1].offset + samples[last - 1].size
                    val blob = source.read(start, (spanEnd - start).toInt())
                    // close() 解除阻塞读之后，取消信号必须阻止本轮样本继续写入 ffmpeg。
                    if (cancelled()) throw SessionCancelledException()
                    for (i in index until last) {
                        if (stopping.get()) return
                        if (cancelled()) throw SessionCancelledException()
                        val sample = samples[i]
                        val base = (sample.offset - start).toInt()
                        val chunk = blob.copyOfRange(base, base + sample.size)
                        TranscodeFeed.toAnnexB(chunk, stdin)
                        if (debugEs != null) TranscodeFeed.toAnnexB(chunk, debugEs)
                        positionUs = sample.cts
                    }
                    if (debugEs != null) debugEs.flush()
                    stdin.flush()
                    index = last
                }
            }
        } catch (_: SessionCancelledException) {
            // DELETE 已关闭共享取流并会停止会话；这里只结束旧喂帧线程，不能上报 FAILED。
            if (generation.get() == gen && !stopping.get()) {
                runCatching { proc.destroyForcibly() }
            }
        } catch (problem: Exception) {
            if (generation.get() != gen || stopping.get() || cancelled()) return
            finish(State.FAILED, "喂帧失败：${problem.message?.take(120)}", gen)
            runCatching { proc.destroyForcibly() }
        } finally {
            debugEs?.close()
        }
    }

    private fun watch(proc: Process, gen: Long) {
        // 文件模式：轮询 -progress 产物维持 positionUs（/health speed 的数据源）；文件缺失/未生成时静默。
        // 注意 -progress 产物为追加式（含全部历史 out_time_us 行），必须取最后一个而非第一个。
        while (fileMode && proc.isAlive && !stopping.get()) {
            runCatching {
                progressFile.toFile().takeIf(File::isFile)?.readText()?.let { text ->
                    OUT_TIME.findAll(text).lastOrNull()?.groupValues?.get(1)?.toLongOrNull()
                        ?.let { positionUs = it }
                }
            }
            Thread.sleep(400)
        }
        val code = runCatching { proc.waitFor() }.getOrDefault(-1)
        if (generation.get() != gen || stopping.get() || cancelled()) return
        if (code == 0) {
            finish(State.COMPLETED, gen = gen)
        } else {
            finish(State.FAILED, "ffmpeg 退出码 $code（详见会话目录 ffmpeg.log）", gen)
        }
    }

    /**
     * 统一自然终态：仅当前 ffmpeg 世代且会话仍在运行时接受结果。
     * 状态写入与终态抢占在锁内完成，管理器回调在锁外执行且全会话仅一次；
     * stop/取消不经过这里，seek 后旧进程的退出也不会误结束新会话。
     */
    private fun finish(newState: State, reason: String? = null, gen: Long = generation.get()) {
        val notify = synchronized(this) {
            if (stopping.get() || state != State.RUNNING || generation.get() != gen) return
            if (cancelled()) return
            state = newState
            failReason = reason
            terminalNotified.compareAndSet(false, true)
        }
        if (notify) onTerminal(newState)
    }

    /**
     * 确保 input.mp4 在位：长度与 source.total 一致即复用；否则顺序拉全量解密流落盘。
     * 超过 [MAX_INPUT_BYTES] 中止返回 false（会话按 FAILED 处理，不抛异常打断创建链路）。
     */
    private fun ensureInput(): Boolean {
        workDir.toFile().mkdirs()
        val target = inputFile.toFile()
        try {
            if (cancelled()) throw SessionCancelledException()
            if (target.isFile && target.length() == source.total) {
                onProgress(target.length(), source.total)
                if (cancelled()) throw SessionCancelledException()
                return true
            }
            var over = false
            java.io.FileOutputStream(target).use { out ->
                var offset = 0L
                while (offset < source.total) {
                    // 阻塞读前后都检查：close() 解除阻塞后不能把取消后的分块写入缓存或启动 ffmpeg。
                    if (cancelled()) throw SessionCancelledException()
                    val n = minOf(1 shl 20, (source.total - offset).toInt())
                    val blob = source.read(offset, n)
                    if (cancelled()) throw SessionCancelledException()
                    if (blob.isEmpty()) break
                    out.write(blob)
                    offset += blob.size
                    onProgress(offset, source.total)
                    if (offset > inputLimitBytes) {
                        over = true
                        break
                    }
                }
            }
            // 最后一块写完与下载结束之间也可能收到 DELETE，必须在返回启动路径前再确认一次。
            if (cancelled()) throw SessionCancelledException()
            if (over) {
                target.delete()
                return false
            }
            return target.length() == source.total
        } catch (problem: Exception) {
            // 取消、IO 失败和运行时失败都不能留下会被下一次 seek 误复用的残缺 MP4。
            target.delete()
            throw problem
        }
    }

    companion object {
        /** 文件模式缓存名；start/stop 与目录清理按此豁免（seek 复用）。 */
        const val INPUT_FILE = "input.mp4"

        /** 整文件缓存上限：短剧全集普遍 8–30MB，512MB 已远超正常形态，防异常大文件塞满磁盘。 */
        const val MAX_INPUT_BYTES: Long = 512L * (1 shl 20)

        /** 统一音频输出：标准 AAC-LC 双声道 48kHz，避免原始 HE-AAC/SBR 或多声道触发电视软件解码器缺陷。 */
        private val AUDIO_ARGS =
            arrayOf(
                "-c:a", "aac", "-b:a", "160k", "-ac", "2", "-ar", "48000",
                "-profile:a", "aac_low", "-aac_pns", "0",
            )

        /** ffmpeg -progress 产物中的已转码时长（微秒）。 */
        private val OUT_TIME = Regex("out_time_us=(\\d+)")
    }

    private fun stopProcess() {
        val proc = process ?: return
        process = null
        runCatching { proc.outputStream.close() }
        runCatching { proc.destroyForcibly() }
        runCatching { proc.waitFor(2, TimeUnit.SECONDS) }
        feedThread?.let { current -> runCatching { current.join(2_000) } }
        feedThread = null
    }
}
