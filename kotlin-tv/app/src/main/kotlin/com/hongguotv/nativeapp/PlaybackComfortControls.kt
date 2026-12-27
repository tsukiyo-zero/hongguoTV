// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.SharedPreferences
import android.os.Handler
import android.os.SystemClock
import android.view.KeyEvent
import android.view.ViewConfiguration
import com.hongguotv.core.PlaybackSpeed
import com.hongguotv.core.VideoFrameMode

/** 本机按剧覆盖默认值，删除覆盖后继续跟随全局。 */
internal class SeriesPlaybackSettings(private val prefs: SharedPreferences) {
    val boostOptions = listOf(1.5f, 2f, 2.5f, 3f)
    var boost: Float
        get() = prefs.getFloat("boost", 2f).takeIf { it in boostOptions } ?: 2f
        set(value) { if (value in boostOptions) prefs.edit().putFloat("boost", value).apply() }

    fun speed(id: String) = prefs.getFloat("speed:$id", 0f).takeIf { it in PlaybackSpeed.options }

    fun frame(id: String) = prefs.getString("frame:$id", null)?.let(VideoFrameMode::fromStored)

    fun setSpeed(id: String, value: Float?) {
        val key = "speed:$id"
        if (value == null) prefs.edit().remove(key).apply()
        else prefs.edit().putFloat(key, PlaybackSpeed.normalize(value)).apply()
    }

    fun setFrame(id: String, value: VideoFrameMode?) {
        prefs.edit().putString("frame:$id", value?.name).apply()
    }
}

/** 只接管正片播放中的确认键，短按在松开时触发。 */
internal class HoldSpeed(
    private val handler: Handler,
    private val tap: () -> Unit,
    private val begin: () -> Boolean,
    private val end: () -> Unit,
) {
    private var pendingKey: Int? = null
    private var active = false
    // 部分模拟器把回车长按拆成连续的抬起与按下。短暂等待下一次按下，只对键盘生效。
    private var released = false
    private var firstDownAt = 0L
    private var repeatedClicks = false
    private var instantClick = false
    private var firstRepeatMs = 0L
    private var repeatCount = 0
    private var observedDelayMs = 0L
    private var observedDevice: Int? = null
    private var thresholdReached = false
    private val finish = Runnable {
        val shortPress = !active
        // 仅从真正进入快放的密集连发学习，避免双击或取消操作影响后续长按。
        if (active && instantClick && repeatCount >= 3) {
            observedDelayMs = maxOf(observedDelayMs, firstRepeatMs)
        }
        cancel()
        if (shortPress) tap()
    }
    private val start = Runnable {
        thresholdReached = true
        if (!released && pendingKey != null) active = begin()
    }

    fun dispatch(event: KeyEvent, enabled: Boolean): Boolean {
        val key = event.keyCode
        if (key != KeyEvent.KEYCODE_DPAD_CENTER && key != KeyEvent.KEYCODE_ENTER) {
            if (event.action == KeyEvent.ACTION_DOWN) cancel()
            return false
        }
        if (event.action == KeyEvent.ACTION_UP && pendingKey == key) {
            when {
                event.isCanceled -> cancel()
                key == KeyEvent.KEYCODE_ENTER && (repeatedClicks || !active) -> {
                    // 模拟器可能先发一组瞬时点击，等系统键盘重复延迟结束才开始密集连发。
                    // 真实长按只有一次抬起，直接恢复。已经连发时只等待一个短间隔。
                    val elapsed = SystemClock.uptimeMillis() - firstDownAt
                    val delay = when {
                        repeatedClicks -> 65L
                        elapsed <= 35L -> {
                            instantClick = true
                            val window = if (observedDelayMs == 0L) 600L
                                else (observedDelayMs + 80L).coerceIn(180L, 600L)
                            window - elapsed
                        }
                        // 临近长按阈值时可能是模拟器开始连发前的抬起。
                        elapsed >= ViewConfiguration.getLongPressTimeout() - 120L -> 120L
                        else -> {
                            finish.run()
                            return true
                        }
                    }
                    released = true
                    handler.removeCallbacks(finish)
                    handler.postDelayed(finish, delay)
                }
                else -> finish.run()
            }
            return true
        }
        if (event.action != KeyEvent.ACTION_DOWN) return false
        if (pendingKey == key) {
            if (released) {
                handler.removeCallbacks(finish)
                if (!repeatedClicks) firstRepeatMs = SystemClock.uptimeMillis() - firstDownAt
                repeatCount++
                repeatedClicks = true
                released = false
                if (thresholdReached && !active) active = begin()
            }
            return true
        }
        if (event.repeatCount != 0) return false
        cancel()
        if (!enabled) return false
        if (key == KeyEvent.KEYCODE_ENTER && observedDevice != event.deviceId) {
            observedDevice = event.deviceId
            observedDelayMs = 0L
        }
        firstDownAt = SystemClock.uptimeMillis()
        pendingKey = key
        handler.postDelayed(start, ViewConfiguration.getLongPressTimeout().toLong())
        return true
    }

    fun cancel() {
        if (pendingKey == null) return
        handler.removeCallbacks(start)
        handler.removeCallbacks(finish)
        released = false
        thresholdReached = false
        repeatedClicks = false
        instantClick = false
        repeatCount = 0
        pendingKey = null
        if (active) {
            active = false
            end()
        }
    }
}

internal const val RESUME_GUARD_MS = 15_000L

/** 只保护短暂误入旧集或从头重播的情况，完整看完短集仍然正常记账。 */
internal fun keepResume(previous: WatchProgress?, next: WatchProgress): Boolean {
    if (previous == null || next.completed || next.position >= RESUME_GUARD_MS) return false
    return if (previous.episodeId == next.episodeId)
        previous.completed || previous.position >= RESUME_GUARD_MS && previous.position > next.position
    else previous.episodeIndex > next.episodeIndex
}
