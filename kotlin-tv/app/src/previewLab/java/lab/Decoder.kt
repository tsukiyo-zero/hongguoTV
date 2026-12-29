// SPDX-License-Identifier: GPL-3.0-only
package lab

import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.media.*
import android.os.Build
import android.os.SystemClock
import java.nio.ByteBuffer

internal object Decoder {
    // 只接受本次离线样本的单图结构，不接受网络输入或任意 HEIF。
    fun split(bytes: ByteArray): Pair<ByteBuffer, ByteBuffer> {
        val b = ByteBuffer.wrap(bytes)
        require(b.getInt(142) == 0x68766343 && b.getInt(356) == 0x6d646174)
        require(b.getInt(352) == bytes.size - 352 && b.getInt(360) == bytes.size - 364)
        require(b.getInt(138) == 117 && b.get(168).toInt() == 3)
        b.position(169)
        val config = ByteBuffer.allocate(256)
        for (kind in 32..34) {
            require(b.get().toInt() and 63 == kind && b.short.toInt() == 1)
            val size = b.short.toInt()
            require(size > 0 && b.position() + size <= 255)
            config.putInt(1).put(bytes, b.position(), size)
            b.position(b.position() + size)
        }
        config.flip()
        val frame = ByteBuffer.allocate(bytes.size - 360)
        frame.putInt(1).put(bytes, 364, bytes.size - 364).flip()
        return config to frame
    }

    fun software(): String? = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull {
        !it.isEncoder && it.supportedTypes.any { type -> type == "video/hevc" } &&
            if (Build.VERSION.SDK_INT >= 29) it.isSoftwareOnly
            else it.name.lowercase() in setOf("omx.google.hevc.decoder", "c2.android.hevc.decoder")
    }?.name

    fun decode(name: String, bytes: ByteArray, w: Int, h: Int): Bitmap {
        val (config, frame) = split(bytes)
        val format = MediaFormat.createVideoFormat("video/hevc", w, h).apply {
            setByteBuffer("csd-0", config)
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, frame.remaining())
        }
        val codec = MediaCodec.createByCodecName(name)
        try {
            codec.configure(format, null, null, 0)
            codec.start()
            val input = codec.dequeueInputBuffer(500_000)
            check(input >= 0) { "输入超时" }
            val size = frame.remaining()
            checkNotNull(codec.getInputBuffer(input)).put(frame)
            codec.queueInputBuffer(input, 0, size, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            val info = MediaCodec.BufferInfo()
            val until = SystemClock.elapsedRealtime() + 2500
            while (SystemClock.elapsedRealtime() < until && !Thread.currentThread().isInterrupted) {
                val index = codec.dequeueOutputBuffer(info, 50_000)
                if (index < 0) continue
                try {
                    check(info.size > 0) { "输出空帧" }
                    return checkNotNull(codec.getOutputImage(index)) { "无可读图像" }.use {
                        check(it.format == ImageFormat.YUV_420_888)
                        val crop = it.cropRect
                        check(crop.width() == w && crop.height() == h)
                        val planes = it.planes
                        val data = planes.map { p -> p.buffer.slice() }
                        val row = planes.map { p -> p.rowStride }
                        val step = planes.map { p -> p.pixelStride }
                        // 直接抽样输出半尺寸图片，不分配整张原尺寸 ARGB。
                        val result = Bitmap.createBitmap(w/2, h/2, Bitmap.Config.ARGB_8888)
                        val line = IntArray(w/2)
                        for (y in 0 until h/2) {
                            val py = crop.top + y*2
                            for (x in line.indices) {
                                val px = crop.left + x*2
                                line[x] = rgb(data[0][py*row[0]+px*step[0]].toInt() and 255,
                                    data[1][py/2*row[1]+px/2*step[1]].toInt() and 255,
                                    data[2][py/2*row[2]+px/2*step[2]].toInt() and 255)
                            }
                            result.setPixels(line, 0, line.size, 0, y, line.size, 1)
                        }
                        result
                    }
                } finally { codec.releaseOutputBuffer(index, false) }
            }
            error("解码超时")
        } finally { codec.release() }
    }

    // 样本使用有限范围 BT.601 矩阵。
    fun rgb(y: Int, u: Int, v: Int): Int {
        val l = (y - 16)*298 + 128
        fun channel(value: Int) = ((l + value) shr 8).coerceIn(0, 255)
        return (255 shl 24) or (channel(409*(v-128)) shl 16) or
            (channel(-100*(u-128)-208*(v-128)) shl 8) or channel(516*(u-128))
    }
}
