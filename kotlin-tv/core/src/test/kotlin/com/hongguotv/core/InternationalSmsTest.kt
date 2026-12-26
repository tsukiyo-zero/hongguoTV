// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import okhttp3.HttpUrl.Companion.toHttpUrl
import okio.Buffer
import okhttp3.RequestBody
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class InternationalSmsTest {
    @Test fun regionMaximumControlsGroupingWithoutDroppingLeadingZeros() {
        assertEquals("+8526123 4567", InternationalSms.wirePhone("+852 61234567"))
        assertEquals("+886912 3456 78", InternationalSms.wirePhone("+886 912345678"))
        assertEquals("+886091 2345 678", InternationalSms.wirePhone("+886 0912345678"))
        assertEquals("+62812 345 678 901 2", InternationalSms.wirePhone("+62 8123456789012"))
    }

    @Test fun matchesIndependentInternationalSignatureFixtures() {
        assertEquals("84046745400107befaaa090287763014e58993aa0d31128cabba", InternationalSms.gorgon(
            "aid=8662&_rticket=1700000000123",
            "mobile=2e3d3037333437362531303332&mix_mode=1".toByteArray(),
            1700000000, 17767))
        assertEquals("8404ffff4001c2bd97403d84840808fb85d22a58a82f5df7c697", InternationalSms.gorgon(
            "aid=8662&iid=7000000000000000002",
            "code=343736313033&mobile=2e3d333334373625313033323d".toByteArray(),
            1791994999, 65535))
    }

    @Test fun requestUsesInternationalHostFormAndGroupedPhone() {
        val registered = DeviceRegister.Registered(
            "7100000000000000001", "7200000000000000001",
            cookies = mapOf("store-region" to "hk", "install_id" to "stale"),
        )
        val request = InternationalSms.request(
            "https://api5-normal-lq.fqnovel.com/passport/mobile/send_code/v1/".toHttpUrl(),
            registered, "+852 61234567", null, 1700000000123L,
        )
        assertEquals("73532", request.url.queryParameter("version_code"))
        assertEquals("7200000000000000001", request.url.queryParameter("iid"))
        val body = Buffer().also { request.body!!.writeTo(it) }.readByteArray().decodeToString()
        assertTrue(body.contains("mix_mode=1"))
        assertTrue(body.contains("account_sdk_source=app"))
        assertTrue(body.contains("mobile="))
        assertTrue(request.header("Cookie")!!.contains("install_id=7200000000000000001"))
        assertEquals("hk", request.header("X-Tt-Store-Region"))
        assertEquals("2", request.header("Sdk-Version"))
        assertNotNull(request.header("X-Gorgon"))
        assertNotNull(request.header("X-Helios"))
        assertEquals(request.url.queryParameter("_rticket"), request.header("X-SS-Req-Ticket"))
        assertTrue(request.body is RequestBody)
    }
}
