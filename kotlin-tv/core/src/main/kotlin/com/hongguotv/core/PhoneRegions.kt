// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

/** 顺序来自手机端登录页。长度按国际格式下的本地号码计算，不含区号和国内拨号前缀。 */
object PhoneRegions {
    data class Region(val code: String, val name: String, val lengths: IntRange, val trunkZero: Boolean = false) {
        val lengthHint: String
            get() = if (lengths.first == lengths.last) "${lengths.first} 位" else "${lengths.first}–${lengths.last} 位"
    }

    class Number(val region: Region, val digits: String) {
        val formatted: String
            get() = if (region.code == "86") digits else "+${region.code} $digits"
    }

    val all = listOf(
        Region("86", "中国大陆", 11..11, true),
        Region("852", "中国香港", 8..8),
        Region("853", "中国澳门", 8..8),
        Region("886", "中国台湾", 9..9, true),
        Region("60", "马来西亚", 9..10, true),
        Region("65", "新加坡", 8..8),
        Region("62", "印度尼西亚", 9..12, true),
        Region("95", "缅甸", 7..10, true),
        Region("63", "菲律宾", 10..10, true),
        Region("84", "越南", 9..9, true),
        Region("855", "柬埔寨", 8..9, true),
        Region("81", "日本", 10..10, true),
        Region("82", "韩国", 9..10, true),
        Region("971", "阿拉伯联合酋长国", 9..9, true),
    )

    fun normalize(selected: String, input: String): Number {
        val compact = input.trim().filterNot { it.isWhitespace() || it in "-()" }
        val international = compact.startsWith("+")
        val raw = compact.removePrefix("+")
        require(raw.isNotEmpty() && raw.all { it in '0'..'9' }) { "请检查手机号，只能输入数字和常用分隔符" }
        val region = all.firstOrNull {
            if (international) raw.startsWith(it.code) else it.code == selected.removePrefix("+")
        } ?: throw IllegalArgumentException("该区号不在登录列表中，请选择其他地区或使用扫码登录")
        val local = if (international) raw.drop(region.code.length) else raw
        val digits = if (region.trunkZero) local.removePrefix("0") else local
        if (region.code == "86") {
            require(digits.length == 11 && digits.startsWith("1")) { "大陆手机号是 1 开头的 11 位数字" }
        } else {
            require(digits.length in region.lengths) { "${region.name}手机号应为${region.lengthHint}，不含区号和拨号前缀" }
        }
        return Number(region, digits)
    }
}
