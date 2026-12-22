// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.os.Handler
import com.hongguotv.core.RequestScope
import java.util.concurrent.ExecutorService

/** 每次只接收最新页面请求，后台暂存的结果在恢复或取消时移交一次。 */
internal class PageWork(
    private val io: ExecutorService,
    private val main: Handler,
    private val foreground: () -> Boolean,
    private val isDestroyed: () -> Boolean,
    private val generation: () -> Int,
) {
    private data class DeferredUi(val apply: () -> Unit, val discard: () -> Unit = {})

    private var deferredWork: DeferredUi? = null
    private var workScope: RequestScope? = null
    var workJob: java.util.concurrent.Future<*>? = null
        private set

    fun cancel() {
        deferredWork?.discard?.invoke()
        deferredWork = null
        workScope?.cancel()
        workScope = null
        workJob?.cancel(true)
        workJob = null
        (io as? java.util.concurrent.ThreadPoolExecutor)?.purge()
    }

    fun resume() {
        val waiting = deferredWork
        deferredWork = null
        waiting?.apply?.invoke()
    }

    fun <T> start(action: () -> T, done: (T) -> Unit, failed: (Throwable) -> Unit) {
        cancel()
        val ticket = generation()
        val scope = RequestScope()
        fun current() = !isDestroyed() && generation() == ticket && workScope === scope
        workScope = scope
        workJob =
            io.submit {
                try {
                    val result = scope.run(action)
                    main.post {
                        val discard = {
                            if (result is java.io.Closeable) result.close()
                            Unit
                        }
                        // 同页替换请求不会改变页面代次，仍需核对请求归属。
                        if (!current()) discard()
                        else if (foreground()) done(result)
                        else {
                            deferredWork?.discard?.invoke()
                            deferredWork = DeferredUi({ if (current()) done(result) else discard() }, discard)
                        }
                    }
                } catch (e: Exception) {
                    main.post {
                        if (current()) {
                            if (foreground()) failed(e) else deferredWork = DeferredUi({ if (current()) failed(e) })
                        }
                    }
                }
            }
    }
}
