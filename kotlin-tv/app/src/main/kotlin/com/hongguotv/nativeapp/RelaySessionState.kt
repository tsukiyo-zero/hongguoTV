// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

/** 请求标识和实际会话可能不同。只在锁内切换状态，停止旧会话由调用方负责。 */
internal class RelaySessionState {
    @Volatile var requestId: String? = null
        private set
    @Volatile var sessionId: String? = null
        private set
    @Volatile var host: String? = null
        private set

    @Synchronized fun current(request: String, session: String?): Boolean =
        requestId == request && (session == null || sessionId == session)

    @Synchronized fun bind(request: String, session: String?, endpoint: String?): Boolean {
        if (requestId != request) return false
        sessionId = session
        host = endpoint
        return true
    }

    @Synchronized fun begin(request: String, reuse: Boolean) {
        if (reuse) requestId = request else replace(request, null, null)
    }

    @Synchronized fun replace(request: String?, session: String?, endpoint: String?): Pair<String?, String?> {
        val previous = sessionId to host
        requestId = request
        sessionId = session
        host = endpoint
        return previous
    }

    fun detach() = replace(null, null, null)
}
