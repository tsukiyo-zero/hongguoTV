// SPDX-License-Identifier: GPL-3.0-only
package lab

import android.graphics.Bitmap
import kotlin.math.abs

internal object ColorCheck {
    // 每个小格独立比较，避免一处损坏被大片空白稀释。
    fun suspicious(ref: ByteArray, pixels: IntArray): Boolean {
        require(ref.size == 160*160*3 && pixels.size == 160*160)
        val bad = IntArray(100)
        for (i in pixels.indices) {
            var diff = 0
            for (c in 0..2) {
                val actual = (pixels[i] ushr (16-8*c)) and 255
                diff += abs(actual - (ref[i*3+c].toInt() and 255))
            }
            val tile = (i / 2560)*10 + i % 160 / 16
            if (diff >= 135 && ++bad[tile] >= 96) return true
        }
        return false
    }

    fun check(ref: ByteArray, image: Bitmap): Boolean {
        val line = IntArray(image.width)
        val pixels = IntArray(160*160)
        for (y in 0 until 160) {
            image.getPixels(line, 0, image.width, 0, (2*y+1)*image.height/320, image.width, 1)
            for (x in 0 until 160) pixels[y*160+x] = line[(2*x+1)*image.width/320]
        }
        return suspicious(ref, pixels)
    }
}
