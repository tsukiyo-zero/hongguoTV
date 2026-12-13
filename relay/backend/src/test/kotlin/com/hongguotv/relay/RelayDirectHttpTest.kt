// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.relay

import okhttp3.CookieJar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.net.Proxy

/** 伴机取流直连语义：局域网服务进程不跟随宿主机 GUI 系统代理（2026-12-09 死代理事故）。 */
class RelayDirectHttpTest {
    @Test
    fun `取流与内容客户端强制直连`() {
        assertEquals(Proxy.NO_PROXY, directStreamHttp().proxy)
        assertEquals(Proxy.NO_PROXY, directContentHttp().proxy)
    }

    @Test
    fun `更新检查客户端不强制直连保留跟随宿主代理`() {
        // 默认 builder 不显式设 proxy（null = 交给默认 ProxySelector）。
        val updater = updateCheckHttp()
        assertEquals(null, updater.proxy)
        assertNotEquals(Proxy.NO_PROXY, updater.proxy)
    }

    /** 直连派生保留 core 客户端配置：Cookie 罐（ttwid 流转依赖）不丢（默认客户端是 NO_COOKIES）。 */
    @Test
    fun `内容直连客户端派生自 core 默认客户端`() {
        val derived = directContentHttp()
        assertEquals(Proxy.NO_PROXY, derived.proxy)
        assertNotEquals(CookieJar.NO_COOKIES, derived.cookieJar)
    }
}
