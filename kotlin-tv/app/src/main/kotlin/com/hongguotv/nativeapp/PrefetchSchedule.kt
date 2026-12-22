// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

/** 每集独立计数。直连只允许一次末尾重试，伴机首次回退也计入三次上限。 */
internal class PrefetchSchedule {
    enum class Attempt { DIRECT, FINAL, RELAY }
    var directAttempts = 0
        private set
    private var directAt = 0L
    private var relayKey: String? = null
    private var relayAttempts = 0
    private var relayAt = 0L

    @Synchronized fun next(key: String, now: Long, nearEnd: () -> Boolean): Attempt? = when {
        key == relayKey -> if (relayAttempts < 3 && now - relayAt >= 10_000) Attempt.RELAY else null
        directAttempts == 0 -> Attempt.DIRECT
        directAttempts == 1 && now - directAt >= 5_000 && nearEnd() -> Attempt.FINAL
        else -> null
    }

    @Synchronized fun record(attempt: Attempt, now: Long) {
        if (attempt == Attempt.RELAY) {
            relayAttempts++
            relayAt = now
        } else {
            directAttempts++
            directAt = now
        }
    }

    @Synchronized fun fallback(key: String, now: Long) {
        relayKey = key
        relayAttempts = 1
        relayAt = now
    }
}
