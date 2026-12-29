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
    private var sample = 4
    private val titles = listOf("真人剧 1", "真人剧 2", "漫剧 1", "漫剧 2", "寻亲第三季 · 第 74 集")
    private enum class Mode { BOTH, SYSTEM, SOFTWARE }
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
        val first = action("切换样本") { runTest(Mode.BOTH, nextSample = true) }
        action("重新对比") { runTest(Mode.BOTH) }
        action("系统 20 次") { runTest(Mode.SYSTEM) }
        action("软解 20 次") { runTest(Mode.SOFTWARE) }
        action("开关 1080P") { if (player == null) startVideo() else stopVideo() }
        root.addView(label(20f, "果映 TV   /   HEIC 解码对比"), -1, dp(34))
        root.addView(actions, -1, dp(48))
        root.addView(row().apply {
            cell(label(16f, "系统图片解码"))
            cell(label(16f, "HEVC 软件解码"))
            cell(label(16f, "1080P  ·  30 fps"))
        }, -1, dp(34))
        root.addView(row().apply { cell(system); cell(soft); cell(surface) }, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(status, -1, dp(90))
        root.addView(movie, -1, dp(42))
        setContentView(root)
        first.requestFocus()
        stopVideo()
    }

    override fun onStart() {
        super.onStart()
        runTest(Mode.BOTH)
    }

    private fun startVideo() {
        movie.text = "正在启动本地 HEVC 测试片…"
        player = ExoPlayer.Builder(this).build().also { p ->
            p.setVideoSurfaceView(surface)
            p.addListener(object : Player.Listener {
                override fun onRenderedFirstFrame() {
                    if (player === p) movie.text = "视频播放中，可选系统或软解 20 次"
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

    private fun displayImage(image: Bitmap, selected: Int): Bitmap {
        if (selected != 4) return image
        // 第 74 集拼图每秒一格，展示原实拍中的三个时间点。
        val out = Bitmap.createBitmap(360, 603, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        for (i in 0..2) {
            canvas.drawBitmap(image, Rect(0, (i+1)*67, 120, (i+2)*67),
                Rect(0, i*201, 360, (i+1)*201), paint)
        }
        image.recycle()
        return out
    }

    private fun runTest(mode: Mode, nextSample: Boolean = false) {
        val video = player
        if (video != null && !video.isPlaying) {
            movie.text = "请等视频开始播放，或先关闭视频"
            return
        }
        val token = ++generation
        if (nextSample) sample = (sample + 1) % titles.size
        val selected = sample
        val title = titles[selected] + if (selected == 4) "  上中下 10 / 20 / 30 秒" else ""
        val counters = video?.videoDecoderCounters
        counters?.ensureUpdated()
        val dropped = counters?.droppedBufferCount ?: 0
        val rendered = counters?.renderedOutputBufferCount ?: 0
        if (mode != Mode.SOFTWARE) system.setImageDrawable(null)
        if (mode != Mode.SYSTEM) soft.setImageDrawable(null)
        busy = true
        status.text = "$title   正在解码…"
        worker.execute {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            val base = Debug.getPss()
            val peak = AtomicInteger(base.toInt())
            val sampler = Executors.newSingleThreadScheduledExecutor()
            sampler.scheduleWithFixedDelay({ peak.set(maxOf(peak.get(), Debug.getPss().toInt())) },
                50, 100, java.util.concurrent.TimeUnit.MILLISECONDS)
            val summaries = mutableListOf<String>()
            try {
                fun read(ext: String) = assets.open("$selected.$ext").use { it.readBytes() }
                val data = read("heic")
                val ref = read("rgb")
                val w = when (selected) { 0,1 -> 1360; 4 -> 2400; else -> 2360 }
                val h = when (selected) { 0,1 -> 2400; 4 -> 1340; else -> 1360 }
                val count = if (mode == Mode.BOTH) 1 else 20
                for (path in listOf(Mode.SYSTEM, Mode.SOFTWARE)) {
                    if (mode != Mode.BOTH && path != mode) continue
                    val sw = path == Mode.SOFTWARE
                    val label = if (sw) "软解" else "系统"
                    val name = if (sw) Decoder.software() else null
                    if (sw && name == null) {
                        summaries.add("无可确认的软件 HEVC 解码器")
                        continue
                    }
                    val times = mutableListOf<Long>()
                    var bad = 0
                    var failed = 0
                    var reason = ""
                    for (n in 1..count) {
                        if (generation != token) return@execute
                        var suspect = false
                        val picture = try {
                            val start = SystemClock.elapsedRealtime()
                            val image = if (sw) Decoder.decode(checkNotNull(name), data, w, h)
                                else systemBitmap(data)
                            val duration = SystemClock.elapsedRealtime() - start
                            check(image.width == w/2 && image.height == h/2)
                            suspect = ColorCheck.check(ref, image)
                            val result = displayImage(image, selected)
                            times.add(duration)
                            if (suspect) bad++
                            result
                        } catch (e: Exception) {
                            failed++
                            reason = e.javaClass.simpleName
                            null
                        }
                        val shown = java.util.concurrent.CountDownLatch(1)
                        val progress = "$title\n$label  $n / $count    疑似花屏 $bad 次    失败 $failed 次"
                        runOnUiThread {
                            if (generation != token) {
                                shown.countDown()
                                return@runOnUiThread
                            }
                            val view = if (sw) soft else system
                            view.setImageBitmap(picture)
                            status.text = progress
                            status.setTextColor(if (suspect || picture == null) Color.YELLOW else Color.WHITE)
                            view.postOnAnimation { shown.countDown() }
                        }
                        // 限制排队位图数量，异常帧多停留一会，方便目测。
                        check(shown.await(3, java.util.concurrent.TimeUnit.SECONDS)) { "显示超时" }
                        if (count > 1) Thread.sleep(if (suspect) 600L else 120L)
                    }
                    val timing = if (times.isEmpty()) reason else
                        "均值 ${times.average().toInt()} ms  最慢 ${times.maxOrNull()} ms"
                    summaries.add("$label ${times.size}/$count  疑似花屏 $bad  失败 $failed  $timing")
                    if (sw && count > 1) summaries.add(name.orEmpty())
                }
            } catch (e: Exception) {
                summaries.add("测试中断  ${e.message ?: e.javaClass.simpleName}")
            } catch (_: OutOfMemoryError) {
                summaries.add("内存不足，测试停止")
            } finally { sampler.shutdownNow() }
            val delta = (maxOf(Debug.getPss(), peak.get().toLong())-base).coerceAtLeast(0)
            runOnUiThread {
                if (generation != token) return@runOnUiThread
                busy = false
                status.setTextColor(Color.WHITE)
                status.text = "$title  PSS 增量 ${delta/1024} MiB\n" + summaries.joinToString("\n")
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
