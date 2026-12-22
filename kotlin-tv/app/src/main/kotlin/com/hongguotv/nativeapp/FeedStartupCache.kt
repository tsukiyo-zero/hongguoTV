// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import com.hongguotv.core.CatalogPage
import com.hongguotv.core.FeedStartupSnapshot

/** 同一账号下按来源隔离推荐记录，展示进度立即写入内存。 */
internal class FeedStartupCache(
    context: Context,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val app = context.applicationContext
    private val prefs by lazy {
        app.getSharedPreferences("native-feed-startup-v1", Context.MODE_PRIVATE)
    }

    companion object {
        private val lock = Any()
    }

    // 连续刷剧时按来源合并快照。离开页面提前提交，不等待磁盘。
    private val pending = mutableMapOf<String, String>()
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val flush = Runnable { flushDisplayed() }
    private var pendingOwner: String? = null

    fun stageDisplayed(identity: String, source: String, snapshot: String) {
        if (snapshot.length > 64_000) return
        synchronized(lock) {
            owner(identity)
            if (pending.isEmpty()) main.postDelayed(flush, 250L)
            pendingOwner = identity
            pending[source] = snapshot
        }
    }

    fun flushDisplayed() {
        synchronized(lock) {
            main.removeCallbacks(flush)
            if (pending.isEmpty()) return
            if (prefs.getString("owner", null) == pendingOwner) {
                val editor = prefs.edit()
                pending.forEach { (source, snapshot) -> editor.putString("cursor:$source", snapshot) }
                editor.apply()
            }
            pending.clear()
        }
    }

    private fun owner(identity: String) {
        if (prefs.getString("owner", null) != identity) {
            pending.clear()
            prefs.edit().clear().putString("owner", identity).apply()
        }
    }

    fun load(identity: String, source: String): CatalogPage? =
        runCatching {
                synchronized(lock) {
                    owner(identity)
                    val raw = prefs.getString(source, null) ?: return@synchronized null
                    FeedStartupSnapshot.decode(raw, clock()).also {
                        if (it == null) prefs.edit().remove(source).apply()
                    }
                }
            }
            .getOrNull()

    /** 首页「接着上次刷」的游标快照；与首屏缓存共用同一份身份隔离。 */
    fun loadCursor(identity: String, source: String): String? =
        runCatching {
                synchronized(lock) {
                    owner(identity)
                    pending[source] ?: prefs.getString("cursor:$source", null)?.takeIf { it.length <= 64_000 }
                }
            }
            .getOrNull()

    fun saveCursor(identity: String, source: String, snapshot: String) {
        runCatching {
            synchronized(lock) {
                owner(identity)
                // 内存立即可见，系统异步写盘，快速切换时允许跳过过时的写入。
                if (snapshot.length <= 64_000) {
                    pending.remove(source)
                    prefs.edit().putString("cursor:$source", snapshot).apply()
                }
            }
        }
    }

    /** 用户主动重建当前来源时同时移除游标和首屏，避免下一次读取又恢复旧状态。 */
    fun clearSource(identity: String, source: String) {
        synchronized(lock) {
            owner(identity)
            pending.remove(source)
            if (!prefs.edit().remove(source).remove("cursor:$source").commit())
                throw java.io.IOException("推荐记录重置失败，请重试")
        }
    }

    fun save(identity: String, source: String, page: CatalogPage) {
        runCatching {
            synchronized(lock) {
                owner(identity)
                val value = FeedStartupSnapshot.encode(page, clock())
                if (value.length <= 200_000) prefs.edit().putString(source, value).apply()
            }
        }
    }
}
