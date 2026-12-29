// SPDX-License-Identifier: GPL-3.0-only
package lab

import android.app.Activity
import android.graphics.*
import android.os.*
import android.view.*
import android.widget.*
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.PlaybackException
import androidx.media3.exoplayer.ExoPlayer
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

@androidx.media3.common.util.UnstableApi
class LabActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private val system by lazy { ImageView(this) }
    private val soft by lazy { ImageView(this) }
    private val status by lazy { label(16f) }
    private val movie by lazy { label(14f) }
    private val surface by lazy { SurfaceView(this) }
    private var player: ExoPlayer? = null
    private var sample = 0
    private var busy = false
    @Volatile private var generation = 0
    private fun label(size: Float, value: String = "") = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
    }
    private fun row() = LinearLayout(this).apply { gravity = Gravity.CENTER }
    private fun LinearLayout.cell(view: View) = addView(view, LinearLayout.LayoutParams(0, -1, 1f))
    private fun dp(value: Int) = (resources.displayMetrics.density * value).toInt()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val root = row().apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(11, 21, 36))
            setPadding(dp(18), dp(10), dp(18), dp(10))
        }
        val actions = row()
        fun action(title: String, click: () -> Unit) = Button(this).apply {
            text = title
            textSize = 15f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.rgb(36, 54, 77))
            setOnFocusChangeListener { _, focused ->
                setBackgroundColor(if (focused) Color.rgb(186, 67, 14) else Color.rgb(36, 54, 77))
            }
            setOnClickListener { if (!busy) click() }
            actions.cell(this)
        }
        val first = action("切换样本") { sample = (sample + 1) % 4; runTest(false) }
        action("重新对比") { runTest(false) }
        action("软解 20 次") { runTest(true) }
        action("开关 1080P") { if (player == null) startVideo() else stopVideo() }
        root.addView(label(20f, "果映 TV   /   HEIC 解码对比"), -1, dp(34))
        root.addView(actions, -1, dp(48))
        root.addView(row().apply {
            cell(label(16f, "系统图片解码"))
            cell(label(16f, "HEVC 软件解码"))
            cell(label(16f, "1080P  ·  30 fps"))
        }, -1, dp(34))
        root.addView(row().apply { cell(system); cell(soft); cell(surface) }, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(status, -1, dp(78))
        root.addView(movie, -1, dp(42))
        setContentView(root)
        first.requestFocus()
        stopVideo()
    }

    override fun onStart() {
        super.onStart()
        runTest(false)
    }

    private fun startVideo() {
        movie.text = "正在启动本地 HEVC 测试片…"
        player = ExoPlayer.Builder(this).build().also { p ->
            p.setVideoSurfaceView(surface)
            p.addListener(object : Player.Listener {
                override fun onRenderedFirstFrame() {
                    if (player === p) movie.text = "视频播放中，选择「软解 20 次」测试并发解码"
                }
                override fun onPlayerError(error: PlaybackException) {
                    if (player === p) movie.text = "视频失败  " + error.errorCodeName
                }
            })
            p.setMediaItem(MediaItem.fromUri("asset:///motion.mp4"))
            p.repeatMode = Player.REPEAT_MODE_ONE
            p.prepare()
            p.play()
        }
    }

    private fun stopVideo() {
        player?.release()
        player = null
        movie.text = "左右选择，确认执行，返回退出  ·  可开启本地测试片后再跑软解"
    }

    private fun systemBitmap(bytes: ByteArray): Bitmap {
        if (Build.VERSION.SDK_INT < 28) return checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
            BitmapFactory.Options().apply { inSampleSize = 2 }))
        return ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { d, info, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            d.setTargetSize(info.size.width / 2, info.size.height / 2)
        }
    }

    private fun runTest(stress: Boolean) {
        val video = player
        if (stress && video != null && !video.isPlaying) {
            movie.text = "请等视频开始播放，或先关闭视频"
            return
        }
        val token = ++generation
        val selected = sample
        val title = listOf("真人剧 1", "真人剧 2", "漫剧 1", "漫剧 2")[selected]
        val counters = video?.videoDecoderCounters
        counters?.ensureUpdated()
        val dropped = counters?.droppedBufferCount ?: 0
        val rendered = counters?.renderedOutputBufferCount ?: 0
        if (!stress) system.setImageDrawable(null)
        soft.setImageDrawable(null)
        busy = true
        status.text = "$title   正在解码…"
        worker.execute {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            val base = Debug.getPss()
            val peak = AtomicInteger(base.toInt())
            val sampler = Executors.newSingleThreadScheduledExecutor()
            sampler.scheduleWithFixedDelay({ peak.set(maxOf(peak.get(), Debug.getPss().toInt())) },
                50, 100, java.util.concurrent.TimeUnit.MILLISECONDS)
            var message: String
            var left: Bitmap? = null
            var right: Bitmap? = null
            var note = ""
            var done = 0
            try {
                fun read(i: Int) = assets.open("$i.heic").use { it.readBytes() }
                if (!stress) {
                    val data = read(selected)
                    val start = SystemClock.elapsedRealtime()
                    left = runCatching { systemBitmap(data) }.getOrNull()
                    note = if (left != null) "系统 ${SystemClock.elapsedRealtime()-start} ms" else "系统解码失败"
                }
                val name = Decoder.software() ?: error("无可确认的软件 HEVC 解码器")
                val times = mutableListOf<Long>()
                val count = if (stress) 20 else 1
                repeat(count) { n ->
                    if (generation != token) return@execute
                    val i = if (stress) (selected + n + 1) % 4 else selected
                    val bytes = read(i)
                    val start = SystemClock.elapsedRealtime()
                    val result = Decoder.decode(name, bytes, if (i < 2) 1360 else 2360, if (i < 2) 2400 else 1360)
                    times.add(SystemClock.elapsedRealtime() - start)
                    done++
                    if (n == count-1) right = result else result.recycle()
                    if (stress) runOnUiThread { if (generation == token) status.text = "交替软解  ${n+1} / 20" }
                }
                message = "$title   $note   软解 ${times.size} 次   平均 ${times.average().toInt()} ms   最慢 ${times.maxOrNull()} ms\n$name"
            } catch (e: Exception) {
                message = "$title  $note  完成 $done 次，测试中断  ${e.message ?: e.javaClass.simpleName}"
            } catch (_: OutOfMemoryError) {
                message = "内存不足，测试停止"
            } finally { sampler.shutdownNow() }
            val delta = (maxOf(Debug.getPss(), peak.get().toLong())-base).coerceAtLeast(0)
            runOnUiThread {
                if (generation != token) return@runOnUiThread
                busy = false
                if (!stress) system.setImageBitmap(left)
                soft.setImageBitmap(right)
                status.text = "$message   PSS 采样增量 ${delta/1024} MiB"
                if (video != null && counters != null && video.playerError == null) {
                    counters.ensureUpdated()
                    movie.text = "测试期间渲染 ${counters.renderedOutputBufferCount-rendered} 帧   丢弃 ${counters.droppedBufferCount-dropped} 帧"
                }
            }
        }
    }

    override fun onStop() {
        generation++
        busy = false
        stopVideo()
        super.onStop()
    }

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }
}
