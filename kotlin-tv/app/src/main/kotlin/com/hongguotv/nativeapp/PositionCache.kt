// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

/** 页面位置按插入顺序淘汰，防止连续翻页时无限保留旧页面。 */
internal class PositionCache<T> : LinkedHashMap<String, T>() {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, T>?) = size > 20
}
