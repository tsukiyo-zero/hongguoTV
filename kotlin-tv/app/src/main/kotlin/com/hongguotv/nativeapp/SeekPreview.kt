// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.*
import android.os.Build
import android.os.Handler
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import com.hongguotv.core.SeekStoryboard
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request

/** 按下只记起点，短按松手走固定步长，长按只提交最后显示的位置。 */
internal class SeekGesture(
    private val main: Handler,
    private val moved: (Long, Boolean) -> Unit,
    private val finished: (Long?, Boolean) -> Unit,
    private val currentPosition: () -> Long? = { null },
) {
    var target: Long? = null
        private set
    var held = false
        private set
    private var key = 0
    private var suppressedKey = 0
    private var started = 0L
    private var minimum = 0L
    private var limit = 0L
    private var step = 0L
    private var continuing = false
    private var origin = 0L
    private val watchdog = Runnable { cancel() }
    private val advance = object : Runnable {
        private var elapsed = 0
        override fun run() {
            if (target == null) return
            if (!held) {
                held = true
                elapsed = 0
                if (!continuing) origin = (currentPosition() ?: origin).coerceIn(minimum, limit)
                target = origin
                moved(origin, true)
            } else {
                elapsed += 300
                move(when {
                    elapsed < 1500 -> 1000L
                    elapsed < 3000 -> 2000L
                    else -> 4000L
                })
            }
            if (target != null) main.postDelayed(this, 300)
        }
    }

    fun begin(event: KeyEvent, base: Long, duration: Long, seconds: Int, offset: Long = 0, accumulating: Boolean = false) {
        continuing = accumulating
        key = event.keyCode
        started = event.eventTime
        minimum = offset
        limit = (duration - 500).coerceAtLeast(minimum)
        origin = base
        target = base
        step = SeekSteps.millis(seconds, 0)
        main.postDelayed(advance, 400)
        main.postDelayed(watchdog, 1200)
    }

    private fun move(amount: Long) {
        val delta = if (key == KeyEvent.KEYCODE_DPAD_RIGHT) amount else -amount
        val before = target ?: return
        val next = (before + delta).coerceIn(minimum, limit)
        target = next
        if (!held || next != before) moved(next, held)
    }

    fun dispatch(event: KeyEvent): Boolean {
        val down = event.action == KeyEvent.ACTION_DOWN
        if (suppressedKey != 0 && event.keyCode == suppressedKey) {
            if (down && event.repeatCount > 0) return true
            suppressedKey = 0
            if (!down) return true
        }
        if (target == null) return false
        if (event.keyCode != key) {
            if (down) cancel()
            return false
        }
        if (event.isCanceled) cancel()
        else if (down) {
            // 系统连发只用于确认按键仍按住，避免不同遥控器的重复频率改变拖动速度。
            main.removeCallbacks(watchdog)
            main.postDelayed(watchdog, 1200)
        } else if (event.action == KeyEvent.ACTION_UP) {
            if (!held && event.eventTime - started < 400) move(step)
            finish(target?.takeIf { continuing || it != origin })
        }
        return true
    }

    fun cancel() {
        if (target == null) return
        suppressedKey = key
        finish(null)
    }

    private fun finish(position: Long?) {
        main.removeCallbacks(watchdog)
        main.removeCallbacks(advance)
        target = null
        val tap = !held && position != null
        held = false
        finished(position, tap)
    }
}

/** 同一集恢复或重试保留内存限制，真正切集才重新允许取图。 */
internal class PreviewMemory {
    private var episode: String? = null
    var allowWarmup = true
        private set
    var allowImages = true
        private set

    fun select(id: String) {
        if (episode == id) return
        episode = id
        allowWarmup = true
        allowImages = true
    }

    fun trim(level: Int) {
        if (level < ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) return
        allowWarmup = false
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) allowImages = false
    }
}

internal object PreviewWarmup {
    // 按实际可播放时长判断，下一集正在预加载时给正片留更多余量。
    fun canDownload(bufferedMs: Long, speed: Float, loading: Boolean, prefetching: Boolean): Boolean {
        val minimum = when {
            prefetching -> 15_000
            loading -> 8_000
            else -> 4_000
        }
        return speed > 0 && bufferedMs / speed >= minimum
    }

    inline fun allowed(
        stableMs: Long, remainingMs: Long, bufferedMs: Long, speed: Float,
        loading: Boolean, prefetching: Boolean, canFetch: () -> Boolean,
    ): Boolean =
        stableMs >= 1000 && canDownload(bufferedMs, speed, loading, prefetching) &&
            remainingMs / speed >= 5000 && canFetch()
}

/** 只缓存当前一张缩小的拼图。移动时只改变绘制区域，不逐帧裁剪或创建位图。 */
internal class SeekPreview @JvmOverloads constructor(
    context: Context,
    private val executor: java.util.concurrent.Executor = worker,
    private val decode: (Call, SeekStoryboard) -> Bitmap? = ::load,
) : View(context) {
    private val ui = Handler(android.os.Looper.getMainLooper())
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val src = Rect()
    private val dest = RectF()
    private val density = resources.displayMetrics.density
    private var bitmap: Bitmap? = null
    private var sheet: String? = null
    private var pending: Call? = null
    private var latest: SeekStoryboard.Frame? = null
    private var label = ""
    private var fraction = 0f
    // 只累计真正失败的请求，跨区间、切集或缓冲取消不消耗重试机会。
    private data class Failure(val count: Int, val at: Long)
    private val failures = mutableMapOf<String, Failure>()

    private fun canRetry(url: String, automatic: Boolean): Boolean {
        val failure = failures[url] ?: return true
        if (automatic && failure.count >= 3) return false
        val delay = when {
            failure.count >= 3 -> 6000L
            !automatic -> 1000L
            failure.count == 1 -> 2000L
            else -> 6000L
        }
        return android.os.SystemClock.elapsedRealtime() - failure.at >= delay
    }

    fun canWarm(board: SeekStoryboard, position: Long): Boolean {
        if (pending != null || latest != null || Build.VERSION.SDK_INT < 29) return false
        val url = board.frame(position).url
        return sheet != url && canRetry(url, automatic = true)
    }

    fun warm(board: SeekStoryboard, position: Long) {
        if (!canWarm(board, position)) return
        val frame = board.frame(position)
        request(board, frame)
    }

    fun cancelDownload() {
        if (pending != null) {
            latest = null
            clear()
        }
    }

    fun show(
        root: FrameLayout, hud: View, board: SeekStoryboard, position: Long, duration: Long,
        time: String, allowDownload: Boolean,
    ) {
        if (Build.VERSION.SDK_INT < 29) return
        val frame = board.frame(position)
        // 播放器忙时仍可读缓存。跨拼图只隐藏旧图，退回原区间还能复用。
        if (sheet != frame.url && (!allowDownload || !canRetry(frame.url, automatic = false))) {
            latest = null
            visibility = GONE
            return
        }
        latest = frame
        label = time
        fraction = position.toFloat() / duration
        if (parent == null) {
            visibility = GONE
            root.addView(this, FrameLayout.LayoutParams(-1, (174 * density).toInt(), Gravity.BOTTOM).apply {
                bottomMargin = hud.height
                leftMargin = hud.paddingLeft
                rightMargin = hud.paddingRight
            })
        }
        request(board, frame)
    }

    private fun request(board: SeekStoryboard, frame: SeekStoryboard.Frame) {
        if (sheet == frame.url) {
            if (bitmap != null) display(board, frame)
            return
        }
        clear()
        sheet = frame.url
        val call = client.newCall(Request.Builder().url(frame.url).build())
        pending = call
        if (BuildConfig.DEBUG) android.util.Log.d("HongguoTV", "Seek preview request manual=${latest != null}")
        executor.execute {
            val image = try {
                if (call.isCanceled()) null else decode(call, board)
            } catch (_: Exception) {
                null
            } catch (_: OutOfMemoryError) {
                null
            }
            ui.post {
                if (pending !== call) {
                    image?.recycle()
                    return@post
                }
                pending = null
                bitmap = image
                if (image == null) {
                    sheet = null
                    latest = null
                    failures[frame.url] = Failure((failures[frame.url]?.count ?: 0) + 1,
                        android.os.SystemClock.elapsedRealtime())
                } else {
                    failures.remove(frame.url)
                    if (BuildConfig.DEBUG && latest == null) android.util.Log.d("HongguoTV", "Seek preview warmed")
                    latest?.let { display(board, it) }
                }
            }
        }
    }

    private fun display(board: SeekStoryboard, frame: SeekStoryboard.Frame) {
        val image = bitmap ?: return
        val w = image.width / board.columns
        val h = image.height / board.rows
        src.set(frame.column * w, frame.row * h, (frame.column + 1) * w, (frame.row + 1) * h)
        visibility = VISIBLE
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val image = bitmap ?: return
        val h = height - 30 * density
        val w = (h * src.width() / src.height()).coerceAtMost(width.toFloat())
        val left = (fraction * width - w / 2).coerceIn(0f, (width - w).coerceAtLeast(0f))
        dest.set(left, 0f, left + w, height.toFloat())
        paint.color = Color.rgb(15, 20, 28)
        canvas.drawRoundRect(dest, 5 * density, 5 * density, paint)
        dest.bottom = h
        canvas.drawBitmap(image, src, dest, paint)
        paint.textSize = 18 * density
        paint.textAlign = Paint.Align.CENTER
        paint.color = Color.WHITE
        canvas.drawText(label, left + w / 2, height - 8 * density, paint)
    }

    fun hide() {
        if (latest == null) return
        latest = null
        visibility = GONE
        // 松键后允许在途请求填充缓存，迟到的结果不能重新弹出。
    }

    private fun clear() {
        visibility = GONE
        pending?.cancel()
        pending = null
        sheet = null
        bitmap = null
    }

    fun release() {
        latest = null
        clear()
        (parent as? FrameLayout)?.removeView(this)
    }

    companion object {
        private val worker by lazy {
            Executors.newSingleThreadExecutor { task ->
                Thread({
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                    task.run()
                }, "SeekPreview")
            }
        }
        private val client by lazy {
            OkHttpClient.Builder().followRedirects(false).retryOnConnectionFailure(false)
                .callTimeout(2500, TimeUnit.MILLISECONDS).build()
        }

        fun supported(context: Context): Boolean =
            Build.VERSION.SDK_INT >= 29 &&
                !(context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).isLowRamDevice &&
                ImageDecoder.isMimeTypeSupported("image/heif")

        // 原图与缩略图短暂共存。为播放器和解码器额外保留空间。
        internal fun fitsPreviewBudget(board: SeekStoryboard, heap: Long, used: Long): Boolean {
            val pixels = board.width.toLong() * board.columns * board.height * board.rows
            val peak = pixels * 5
            return peak <= heap / 3 && heap - used >= peak + maxOf(16L * 1024 * 1024, heap / 4)
        }

        private fun hasRoom(board: SeekStoryboard) = Runtime.getRuntime().run {
            fitsPreviewBudget(board, maxMemory(), totalMemory() - freeMemory())
        }

        internal fun shrinkPreview(source: Bitmap, board: SeekStoryboard, call: Call): Bitmap? {
            try {
                if (call.isCanceled() || source.width != board.width * board.columns ||
                    source.height != board.height * board.rows) return null
                val target = Bitmap.createBitmap(
                    board.width / 2 * board.columns, board.height / 2 * board.rows, Bitmap.Config.ARGB_8888
                )
                Canvas(target).drawBitmap(source, null, Rect(0, 0, target.width, target.height),
                    Paint(Paint.FILTER_BITMAP_FLAG))
                return target
            } finally {
                source.recycle()
            }
        }

        private fun load(call: Call, board: SeekStoryboard): Bitmap? {
            if (Build.VERSION.SDK_INT < 29 || !hasRoom(board)) return null
            val bytes = call.execute().use { response ->
                if (!response.isSuccessful) return null
                val body = response.body ?: return null
                val limit = 1024L * 1024
                if (body.contentLength() > limit || body.source().request(limit + 1)) return null
                body.bytes()
            }
            if (call.isCanceled() || !hasRoom(board)) return null
            // 避开部分电视的 HEIF 解码器内置缩放，原尺寸解码后一次完成缩放和格式转换。
            val source = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
                require(info.size.width == board.width * board.columns && info.size.height == board.height * board.rows)
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
            }
            return shrinkPreview(source, board, call)
        }
    }
}

// 仅在用户定位前暂时隐藏转圈，连续定位不延长已经开始的等待。
internal class SeekBufferIndicator(
    private val handler: android.os.Handler,
    private val suppress: (Boolean) -> Unit,
) {
    private var delayed = false
    private val restore = Runnable { reset() }

    fun begin() {
        if (delayed) return
        delayed = true
        suppress(true)
        handler.postDelayed(restore, 250)
    }

    fun reset() {
        if (!delayed) return
        delayed = false
        handler.removeCallbacks(restore)
        suppress(false)
    }
}
