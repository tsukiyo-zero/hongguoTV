// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.*
import android.os.Build
import android.os.Handler
import android.view.Gravity
import android.view.InputDevice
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

/** 连发后才显示预览。预览位置与真实播放进度分开，退出或切集时不写入历史。 */
internal class SeekGesture(
    private val main: Handler,
    private val moved: (Long, Boolean) -> Unit,
    private val finished: (Long?, Long) -> Unit,
) {
    var target: Long? = null
        private set
    private var suppressedKey = KeyEvent.KEYCODE_UNKNOWN
    private var suppressUntil = -1L
    private var key = 0
    private var started = 0L
    private var lastMove = 0L
    private var limit = 0L
    private var step = 0L
    private var clicks = 0
    private var releasedAt = -1L
    private var keyboard = false
    private var burstStart = 0L
    private var releaseWait = 0L
    var held = false
        private set

    private val watchdog = Runnable { finish(false, 0) }
    // 部分键盘先发一次瞬时点击，约 420ms 后才开始连发。只延长这类首击的等待，
    // 遥控器仍用原来的 250ms 合并窗口，标准长按抬起立即定位。
    private val clickGap = 185L
    private val keyboardGap = 600L
    // 蓝叠在绘制和返回时可能把旧连发推迟一百多毫秒，须等按键流安静后再接收同向新操作。
    private val cancelGap = 300L
    private val endClicks = Runnable {
        if (!held && clicks == 2) move(step)
        finish(false, if (held) 0 else (250 - releaseWait - (releasedAt - started)).coerceAtLeast(0))
    }

    fun begin(event: KeyEvent, base: Long, duration: Long, seconds: Int) {
        key = event.keyCode
        started = event.eventTime
        burstStart = started
        keyboard = event.isFromSource(InputDevice.SOURCE_KEYBOARD) || event.deviceId == -1
        releaseWait = 0L
        limit = (duration - 500).coerceAtLeast(0)
        held = false
        clicks = 1
        releasedAt = -1
        target = base
        step = SeekSteps.millis(seconds, 0)
        move(step)
        main.postDelayed(watchdog, 900)
    }

    private fun move(step: Long) {
        val delta = if (key == KeyEvent.KEYCODE_DPAD_RIGHT) step else -step
        val next = ((target ?: return) + delta).coerceIn(0, limit)
        target = next
        moved(next, held)
    }

    private fun repeatAt(now: Long) {
        if (!held) {
            held = true
            lastMove = now
            move(0)
        } else if (now - lastMove >= 230) {
            lastMove = now
            move(when {
                now - started < 2000 -> 1000L
                now - started < 4000 -> 2000L
                else -> 3000L
            })
        }
    }

    fun dispatch(event: KeyEvent): Boolean {
        val down = event.action == KeyEvent.ACTION_DOWN
        val now = event.eventTime
        // 取消或连播切集后，吃掉旧长按的剩余连发，避免误跳新一集。
        if (event.keyCode == suppressedKey && suppressedKey != KeyEvent.KEYCODE_UNKNOWN) {
            if (now <= suppressUntil) {
                suppressUntil = now + cancelGap
                return true
            }
            if (down && event.repeatCount > 0) return true
            suppressedKey = KeyEvent.KEYCODE_UNKNOWN
            if (!down) return true
        }
        if (target == null) return false
        if (event.keyCode != key) {
            if (down) {
                if (held || event.keyCode == KeyEvent.KEYCODE_BACK) cancel()
                else if (releasedAt >= 0) endClicks.run()
                else finish(false, 0)
            }
            return false
        }
        main.removeCallbacks(watchdog)
        main.removeCallbacks(endClicks)
        if (event.isCanceled) {
            finish(true, 0)
        } else if (down) {
            if (releasedAt >= 0) {
                if (now - releasedAt > releaseWait || (!held && clicks == 2 && now - burstStart > 260)) {
                    endClicks.run()
                    return false
                }
                // 首击与键盘连发之间的系统延迟不计入密集点击判定。
                if (clicks == 1 && now - releasedAt > clickGap) burstStart = now
                clicks++
            }
            if (releasedAt < 0 || clicks >= 3) repeatAt(now)
            releasedAt = -1
            main.postDelayed(watchdog, 900)
        } else if (clicks > 1 || (!held && now - started <= 40)) {
            releasedAt = now
            releaseWait = if (keyboard && clicks == 1) keyboardGap else clickGap
            main.postDelayed(endClicks, releaseWait)
        } else {
            finish(false, if (held) 0 else (250 - (now - started)).coerceAtLeast(0))
        }
        return true
    }

    fun cancel() {
        if (target != null) finish(true, 0)
    }

    private fun finish(cancel: Boolean, delay: Long) {
        main.removeCallbacks(watchdog)
        main.removeCallbacks(endClicks)
        if (cancel) {
            suppressedKey = key
            suppressUntil = when {
                clicks > 1 -> android.os.SystemClock.uptimeMillis() + cancelGap
                releasedAt >= 0 && keyboard -> releasedAt + keyboardGap
                else -> -1
            }
        }
        val position = target
        target = null
        held = false
        finished(if (cancel) null else position, delay)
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
    fun canDownload(bufferedMs: Long, speed: Float, loading: Boolean, prefetching: Boolean): Boolean =
        !loading && !prefetching && speed > 0 && bufferedMs / speed >= 12000

    // 先检查播放器状态，首播、缓冲和预加载期间不额外查询系统能力及网络。
    inline fun allowed(
        stableMs: Long, remainingMs: Long, bufferedMs: Long, speed: Float,
        loading: Boolean, prefetching: Boolean, needsNext: Boolean, canFetch: () -> Boolean,
    ): Boolean =
        stableMs >= 3500 && canDownload(bufferedMs, speed, loading, prefetching) &&
            remainingMs / speed >= 15000 &&
            (!needsNext || remainingMs / speed > com.hongguotv.core.PrefetchPolicy.DEFAULT_WINDOW_MS + 5000) &&
            canFetch()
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

    // 每集最多试一次，不替换用户已经请求的图片，也不提前挂载视图。
    fun warm(board: SeekStoryboard, position: Long) {
        if (sheet == null && !failed && Build.VERSION.SDK_INT >= 29) {
            request(board, board.frame(position))
        }
    }

    fun cancelDownload() {
        if (pending != null) clear()
    }

    fun show(
        root: FrameLayout, hud: View, board: SeekStoryboard, position: Long, duration: Long,
        time: String, allowDownload: Boolean,
    ) {
        if (failed || Build.VERSION.SDK_INT < 29) return
        val frame = board.frame(position)
        // 播放器忙时仍可读缓存。跨拼图只隐藏旧图，退回原区间还能复用。
        if (!allowDownload) {
            cancelDownload()
            if (sheet != frame.url || bitmap == null) {
                visibility = GONE
                return
            }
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
                if (pending !== call) return@post
                pending = null
                bitmap = image
                if (image == null) {
                    // 后台预取失败不禁用本集的手动预览。
                    sheet = null
                    failed = latest != null
                } else {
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
