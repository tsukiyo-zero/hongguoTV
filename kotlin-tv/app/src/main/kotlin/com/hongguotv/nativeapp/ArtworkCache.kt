// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import java.io.File
import java.security.MessageDigest

/** Public artwork only, bounded to 24 MiB. All calls run on the image workers. */
class ArtworkCache(private val directory: File) {
    private fun file(url: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(url.toByteArray())
        val digits = "0123456789abcdef"
        val name = buildString(64) {
            for (byte in digest) {
                val value = byte.toInt() and 255
                append(digits[value ushr 4])
                append(digits[value and 15])
            }
        }
        return File(directory, name)
    }

    @Synchronized
    fun get(url: String): ByteArray? =
        runCatching {
                val f = file(url)
                if (
                    !f.isFile ||
                        f.length() !in 1..4 * 1024 * 1024 ||
                        System.currentTimeMillis() - f.lastModified() !in
                            0..7 * 24 * 60 * 60 * 1000L
                )
                    null
                else f.readBytes()
            }
            .getOrNull()

    @Synchronized
    fun put(url: String, bytes: ByteArray) {
        if (bytes.size > 4 * 1024 * 1024) return
        runCatching {
            directory.mkdirs()
            val dest = file(url)
            val temp = File(directory, "${dest.name}.tmp")
            temp.writeBytes(bytes)
            if (!temp.renameTo(dest)) temp.delete()
            // 每个文件只查一次修改时间，避免排序比较时重复访问文件系统。
            val files = directory.listFiles().orEmpty()
                .map { it to it.lastModified() }
                .sortedByDescending { it.second }
            var size = 0L
            files.forEachIndexed { index, (f, _) ->
                size += f.length()
                if (size > 24 * 1024 * 1024 || index >= 100) f.delete()
            }
        }
    }
}
