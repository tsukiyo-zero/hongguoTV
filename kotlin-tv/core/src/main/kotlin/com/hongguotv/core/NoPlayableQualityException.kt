// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

/**
 * 确定性直连不可播：档位存在但均不可由本机使用（全档 bytevc2、无可用档位或被解码能力拒绝）。
 * 上层据此触发试播后移换集或伴机兜底；网络错误、空响应与取消不得归入此类。
 */
class NoPlayableQualityException :
    java.io.IOException("本集没有本机可解码的清晰度")
