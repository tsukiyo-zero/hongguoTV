// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.ActivityManager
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

/** 只在首次连发后取图。预览位置与真实播放进度分开，退出或切集时不写入历史。 */
internal class SeekGesture(
    private val main: Handler,
    private val moved: (Long, Boolean) -> Unit,
    private val finished: (Long?, Long) -> Unit,
) {
    var target: Long? = null
        private set
    private var suppressedKey = KeyEvent.KEYCODE_UNKNOWN
    private var key = 0
    private var started = 0L
    private var lastMove = 0L
    private var limit = 0L
    var held = false
        private set
    private val watchdog = Runnable { finish(false, 0) }

    fun begin(event: KeyEvent, base: Long, duration: Long, seconds: Int) {
        key = event.keyCode
        started = event.eventTime
        limit = (duration - 500).coerceAtLeast(0)
        held = false
        move(base, SeekSteps.millis(seconds, 0))
        main.postDelayed(watchdog, 900)
    }

    private fun move(base: Long, step: Long) {
        val delta = if (key == KeyEvent.KEYCODE_DPAD_RIGHT) step else -step
        val next = (base + delta).coerceIn(0, limit)
        target = next
        moved(next, held)
    }

    fun dispatch(event: KeyEvent): Boolean {
        // 取消或连播切集后，吃掉旧长按的剩余连发，避免误跳新一集。
        if (suppressedKey != KeyEvent.KEYCODE_UNKNOWN && event.keyCode == suppressedKey) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount > 0) return true
            suppressedKey = KeyEvent.KEYCODE_UNKNOWN
            if (event.action == KeyEvent.ACTION_UP) return true
        }
        val base = target ?: return false
        if (event.keyCode != key) {
            if (event.action == KeyEvent.ACTION_DOWN) finish(held, 0)
            return false
        }
        main.removeCallbacks(watchdog)
        val elapsed = event.eventTime - started
        if (event.action != KeyEvent.ACTION_DOWN || event.isCanceled) {
            finish(event.isCanceled, if (held) 0 else (250 - elapsed).coerceAtLeast(0))
        } else {
            // 遥控器连发频率差异很大，限制移动速度，避免一秒内跳完整集。
            if (!held || event.eventTime - lastMove >= 160) {
                val step = if (!held) 0L else if (elapsed < 2000) 2000L else 5000L
                held = true
                lastMove = event.eventTime
                move(base, step)
            }
            main.postDelayed(watchdog, 900)
        }
        return true
    }

    fun cancel() {
        if (target != null) finish(true, 0)
    }

    private fun finish(cancel: Boolean, delay: Long) {
        main.removeCallbacks(watchdog)
        if (cancel) suppressedKey = key
        val position = target
        target = null
        held = false
        finished(if (cancel) null else position, delay)
    }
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
    var failed = false
        private set

    fun show(root: FrameLayout, hud: View, board: SeekStoryboard, position: Long, duration: Long, time: String) {
        if (failed || Build.VERSION.SDK_INT < 29) return
        val frame = board.frame(position)
        latest = frame
        label = time
        fraction = position.toFloat() / duration
        if (parent == null) {
            visibility = GONE
            root.addView(this, FrameLayout.LayoutParams(-1, (148 * density).toInt(), Gravity.BOTTOM).apply {
                bottomMargin = hud.height
                leftMargin = hud.paddingLeft
                rightMargin = hud.paddingRight
            })
        }
        if (sheet == frame.url) {
            if (bitmap != null) display(board, frame)
            return
        }
        clear()
        sheet = frame.url
        val call = client.newCall(Request.Builder().url(frame.url).build())
        pending = call
        executor.execute {
            val image = try {
                if (call.isCanceled()) null else decode(call, board)
            } catch (_: Exception) {
                null
            } catch (_: OutOfMemoryError) {
                null
            }
            ui.post {
                if (pending !== call) return@post
                pending = null
                bitmap = image
                if (image == null) failed = true
                else latest?.let { display(board, it) }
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
        val h = height - 26 * density
        val w = (h * src.width() / src.height()).coerceAtMost(width.toFloat())
        val left = (fraction * width - w / 2).coerceIn(0f, (width - w).coerceAtLeast(0f))
        dest.set(left, 0f, left + w, height.toFloat())
        paint.color = Color.rgb(15, 20, 28)
        canvas.drawRoundRect(dest, 5 * density, 5 * density, paint)
        dest.bottom = h
        canvas.drawBitmap(image, src, dest, paint)
        paint.textSize = 15 * density
        paint.textAlign = Paint.Align.CENTER
        paint.color = Color.WHITE
        canvas.drawText(label, left + w / 2, height - 7 * density, paint)
    }

    fun hide() {
        latest = null
        visibility = GONE
        if (pending != null) clear()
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

        private fun load(call: Call, board: SeekStoryboard): Bitmap? {
            if (Build.VERSION.SDK_INT < 29) return null
            val bytes = call.execute().use { response ->
                if (!response.isSuccessful) return null
                val body = response.body ?: return null
                val limit = 1024L * 1024
                if (body.contentLength() > limit || body.source().request(limit + 1)) return null
                body.bytes()
            }
            if (call.isCanceled()) return null
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
                require(info.size.width == board.width * board.columns && info.size.height == board.height * board.rows)
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setTargetSize(board.width / 2 * board.columns, board.height / 2 * board.rows)
            }
        }
    }
}
