// SPDX-License-Identifier: GPL-3.0-only
// 境外号码短信登录协议，适配自 OOIUa/hongguo-android（GPL-3.0-only）。
package com.hongguotv.core

import java.security.SecureRandom
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONObject

/**
 * 非大陆手机号的 Passport 通道：`api5-normal-lq.fqnovel.com` + POST 表单 +
 * 独立的 Gorgon/签名头。号码按地区最大长度分组、XOR5 后十六进制编码。
 */
internal object InternationalSms {
    val BASE = "https://api5-normal-lq.fqnovel.com".toHttpUrl()
    private const val VERSION_CODE = "73532"
    private val formType = "application/x-www-form-urlencoded; charset=UTF-8".toMediaType()
    private val random = SecureRandom()
    private val deviceKeys = setOf(
        "ac", "aid", "app_name", "channel", "device_brand", "device_platform", "device_type",
        "dpi", "language", "os", "os_api", "os_version", "resolution", "ssmix", "cdid", "openudid",
    )
    /** 国际短信的本地号码最大长度表，仅用于 wire 分组；与界面地区校验表独立。 */
    private val wireLengths = mapOf(
        "852" to 8, "853" to 8, "886" to 10, "81" to 11, "82" to 11, "65" to 8,
        "60" to 10, "62" to 13, "95" to 10, "63" to 10, "84" to 10, "855" to 9, "971" to 9,
    )

    fun status(reply: JSONObject, data: JSONObject): Int? {
        fun JSONObject.errorCode() = if (has("error_code")) str("error_code").toIntOrNull() else 0
        val nested = data.errorCode()
        return if (nested == 0) reply.errorCode() else nested
    }

    fun needsVerification(data: JSONObject): Boolean =
        str(data, "captcha").isNotBlank() ||
            (data.optJSONArray("verify_ways")?.length() ?: 0) > 0 ||
            (str(data, "sms_code_key").isNotBlank() && str(data, "encrypt_uid").isNotBlank())

    /** 非大陆号码：按地区最大长度分组，区号后不加空格；保留本地号码前导零。 */
    internal fun wirePhone(formatted: String): String {
        val prefix = formatted.substringBefore(' ')
        val digits = formatted.substringAfter(' ')
        val cc = prefix.removePrefix("+")
        val width = wireLengths[cc] ?: 10
        val groups = when (width) {
            10, 11 -> listOf(digits.take(3)) + digits.drop(3).chunked(4)
            else -> digits.chunked(if (width % 4 == 0) 4 else 3)
        }
        return prefix + groups.joinToString(" ")
    }

    private fun str(o: JSONObject, key: String): String = if (o.isNull(key)) "" else o.optString(key, "")

    private fun form(mobile: String, code: String?): ByteArray {
        val values = sortedMapOf(
            "account_sdk_source" to "app",
            "passport_support_flow" to "captcha,verify",
            "mix_mode" to "1",
            "mobile" to WebLogin.mix(wirePhone(mobile)),
        )
        if (code == null) {
            values["auto_read"] = "0"
            values["unbind_exist"] = "34"
            values["type"] = WebLogin.mix("24")
        } else {
            values["code"] = WebLogin.mix(code)
        }
        return Signer.encode(values).toByteArray()
    }

    private fun appDeviceCookie(cookies: Map<String, String>, installId: String): String {
        val merged = LinkedHashMap(cookies)
        merged["install_id"] = installId
        val names = listOf("install_id", "ttreq", "store-region", "store-region-src")
        return names.mapNotNull { name ->
            merged[name]?.takeIf { it.isNotBlank() }?.let { "$name=$it" }
        }.joinToString("; ")
    }

    fun request(
        url: HttpUrl,
        registered: DeviceRegister.Registered,
        mobile: String,
        code: String?,
        now: Long,
    ): Request {
        val body = form(mobile, code)
        val device = VendorConstants.device + mapOf(
            "device_id" to registered.deviceId,
            "iid" to registered.installId,
        )
        val params = device.filterKeys { it in deviceKeys }.toSortedMap().apply {
            put("device_id", registered.deviceId)
            put("iid", registered.installId)
            put("version_code", VERSION_CODE)
            put("manifest_version_code", VERSION_CODE)
            put("update_version_code", VERSION_CODE)
            put("version_name", "7.3.5.32")
        }
        val encoded = Signer.encode(params).replace("*", "%2A").replace("%20", "+")
        val ts = (now / 1000).toInt()
        val signer = Signer(random = random::nextDouble)
        val ticket = (now..now + 255).firstOrNull {
            signer.branch("_rticket=$it&$encoded", body, ts) == 2
        } ?: error("无法生成国际短信请求签名")
        val query = "_rticket=$ticket&$encoded"
        val trace = be32(now.toInt()).hex() + "10" + ByteArray(8).also(random::nextBytes).hex()
        val cookies = registered.cookies
        return Request.Builder()
            .url(url.newBuilder().encodedQuery(query).build())
            .post(body.toRequestBody(formType).asOneShot())
            .header(
                "User-Agent",
                "com.phoenix.read/$VERSION_CODE " + VendorConstants.VIDEO_UA.substringAfter(' '),
            )
            .header("Accept", "application/json")
            .header("Cookie", appDeviceCookie(cookies, registered.installId))
            .header("X-XS-From-Web", "0")
            .header("Sdk-Version", "2")
            .header("Passport-Sdk-Version", "5051452")
            .header("X-SS-DP", "8662")
            .header("X-Tt-Store-Region", cookies["store-region"].orEmpty().ifBlank { "cn" })
            .header("X-Tt-Store-Region-Src", "did")
            .header("X-Vc-Bdturing-Sdk-Version", "4.0.3.cn")
            .header("Lc", "101")
            .header("X-Khronos", ts.toString())
            .header("X-SS-Req-Ticket", ticket.toString())
            .header("X-Argus", le32(ts).base64())
            .header("X-Ladon", be32(ts).base64())
            .header("X-Helios", signer.helios(ts))
            .header("X-Gorgon", gorgon(query, body, ts, random.nextInt(65536)))
            .header("X-SS-STUB", digest("MD5", body).hex().uppercase())
            .header("X-TT-Trace-Id", "00-$trace-${trace.take(16)}-01")
            .build()
    }

    /** 境外通道使用标准 RC4 交换的 Gorgon，与共享的 App 签名器不同。 */
    internal fun gorgon(query: String, body: ByteArray, ts: Int, nonce: Int): String {
        val bodyHash = if (body.isEmpty()) ByteArray(4) else digest("MD5", body).copyOf(4)
        val bytes = digest("MD5", query.toByteArray()).copyOf(4) + bodyHash + ByteArray(4) +
            le32(67503104) + be32(ts)
        val key = intArrayOf(0x4a, 0x40, 0x16, nonce ushr 8, 0x47, 0x6c, 1, nonce and 255)
        val state = IntArray(256) { it }
        var j = 0
        fun swap(i: Int, offset: Int) {
            j = (j + state[i] + offset) and 255
            val old = state[i]
            state[i] = state[j]
            state[j] = old
        }
        for (i in state.indices) swap(i, key[i % key.size])
        j = 0
        for (i in bytes.indices) {
            swap(i + 1, 0)
            val mask = state[(state[i + 1] + state[j]) and 255]
            bytes[i] = (bytes[i].u() xor mask).toByte()
        }
        for (i in bytes.indices) {
            val rotated = (bytes[i].u() shl 4) or (bytes[i].u() ushr 4)
            val next = bytes[(i + 1) % bytes.size].u()
            val reversed = Integer.reverse(rotated xor next) ushr 24
            bytes[i] = (reversed xor 20).inv().toByte()
        }
        return (byteArrayOf(0x84.toByte(), 4, nonce.toByte(), (nonce ushr 8).toByte(), 0x40, 1) + bytes).hex()
    }
}

/** 国际短信表单只发送一次，禁止 OkHttp 重定向或恢复流程重放。 */
private fun RequestBody.asOneShot(): RequestBody {
    val delegate = this
    return object : RequestBody() {
        override fun contentType() = delegate.contentType()
        override fun contentLength() = delegate.contentLength()
        override fun writeTo(sink: BufferedSink) = delegate.writeTo(sink)
        override fun isOneShot() = true
    }
}
