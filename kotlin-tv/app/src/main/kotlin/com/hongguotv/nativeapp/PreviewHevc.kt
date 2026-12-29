// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.SystemClock
import androidx.media3.container.NalUnitUtil
import java.nio.ByteBuffer

/** 只支持单图、单 IDR 的 8 位 HEIC 拼图。未知结构直接退回时间定位。 */
internal object PreviewHevc {
    class UnsupportedSheet : Exception()

    private const val MIME = "video/hevc"

    // 仅从预览工作线程访问，不在首帧或按键回调里枚举解码器。
    val softwareName: String? by lazy {
        if (Build.VERSION.SDK_INT < 29) null else runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .filter { !it.isEncoder && it.isSoftwareOnly && !it.isHardwareAccelerated &&
                    it.supportedTypes.any { type -> type.equals(MIME, true) } }
                .minByOrNull { if (it.name == "c2.android.hevc.decoder") 0 else 1 }?.name
        }.getOrNull()
    }

    private fun ByteBuffer.box(type: String): ByteBuffer {
        val b = duplicate()
        var result: ByteBuffer? = null
        var count = 0
        while (b.hasRemaining()) {
            require(++count <= 128 && b.remaining() >= 8)
            val size = b.int
            val code = b.int
            require(size >= 8 && size - 8 <= b.remaining())
            if (code == type.fold(0) { acc, ch -> (acc shl 8) or ch.code }) {
                require(result == null)
                result = b.slice().apply { limit(size - 8) }
            }
            b.position(b.position() + size - 8)
        }
        return requireNotNull(result)
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun split(bytes: ByteArray, w: Int, h: Int): Pair<ByteBuffer, ByteBuffer> {
        require(bytes.size <= 1024*1024 && w in 16..4096 && h in 16..4096 && w*h <= 4_000_000)
        val file = ByteBuffer.wrap(bytes)
        require(file.box("ftyp").int == 0x68656963)
        val meta = file.box("meta")
        require(meta.int == 0)
        val items = meta.box("iinf")
        require(items.int == 0 && items.short.toInt() == 1)
        val item = items.box("infe")
        require(item.int == 0x02000000)
        val id = item.short
        require(item.short.toInt() == 0 && item.int == 0x68766331)
        val primary = meta.box("pitm")
        require(primary.int == 0 && primary.short == id)
        val props = meta.box("iprp").box("ipco")
        val size = props.box("ispe")
        require(size.int == 0 && size.int == w && size.int == h)
        val cfg = props.box("hvcC")
        require(cfg.remaining() in 23..65536 && cfg.get(0).toInt() == 1 && cfg.get(21).toInt() and 3 == 3)
        val csd = ByteBuffer.allocate(cfg.remaining())
        cfg.position(22)
        require(cfg.get().toInt() == 3)
        for (kind in 32..34) {
            require(cfg.get().toInt() and 63 == kind && cfg.short.toInt() == 1)
            val n = cfg.short.toInt() and 65535
            require(n in 3..cfg.remaining() && (cfg.get(cfg.position()).toInt() and 126) shr 1 == kind)
            val start = cfg.arrayOffset() + cfg.position()
            if (kind == 33) {
                val sps = NalUnitUtil.parseH265SpsNalUnit(bytes, start, start+n, null)
                require(sps.width == w && sps.height == h && sps.chromaFormatIdc == 1 &&
                    sps.bitDepthLumaMinus8 == 0 && sps.bitDepthChromaMinus8 == 0)
            }
            csd.putInt(1).put(bytes, start, n)
            cfg.position(cfg.position() + n)
        }
        csd.flip()
        val data = file.box("mdat")
        val length = data.int
        require(length == data.remaining() && length >= 3 && (data.get(4).toInt() and 126) shr 1 in 19..20)
        // 原下载数组仅供本次请求使用，将长度前缀替换成 Annex B 起始码。
        data.putInt(0, 1)
        data.position(0)
        return csd to data
    }

    fun decode(name: String, bytes: ByteArray, w: Int, h: Int, cancelled: () -> Boolean): Bitmap? {
        val start = SystemClock.elapsedRealtime()
        val (config, frame) = try {
            split(bytes, w, h)
        } catch (_: RuntimeException) {
            throw UnsupportedSheet()
        }
        if (cancelled()) return null
        val format = MediaFormat.createVideoFormat(MIME, w, h).apply {
            setByteBuffer("csd-0", config)
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, frame.remaining())
        }
        val codec = MediaCodec.createByCodecName(name)
        try {
            codec.configure(format, null, null, 0)
            if (cancelled()) return null
            codec.start()
            val ready = SystemClock.elapsedRealtime()
            val input = codec.dequeueInputBuffer(500_000)
            if (input < 0 || cancelled()) return null
            val size = frame.remaining()
            checkNotNull(codec.getInputBuffer(input)).put(frame)
            codec.queueInputBuffer(input, 0, size, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            val info = MediaCodec.BufferInfo()
            while (!cancelled() && SystemClock.elapsedRealtime() - ready < 3000) {
                val index = codec.dequeueOutputBuffer(info, 50_000)
                if (index < 0) continue
                try {
                    val decoded = SystemClock.elapsedRealtime()
                    if (cancelled() || info.size <= 0) return null
                    val result = codec.getOutputImage(index)?.use { convert(it, w, h, cancelled) }
                    if (BuildConfig.DEBUG) android.util.Log.d("HongguoTV",
                        "Seek preview $name setup=${ready-start}ms decode=${decoded-ready}ms rgb=${SystemClock.elapsedRealtime()-decoded}ms")
                    return result
                } finally { codec.releaseOutputBuffer(index, false) }
            }
            return null
        } finally { codec.release() }
    }

    // 每次批量读取一行，避免逐像素跨直接缓冲区读取。
    internal class Plane(source: ByteBuffer, private val stride: Int, val step: Int, width: Int) {
        constructor(plane: Image.Plane, width: Int) : this(plane.buffer, plane.rowStride, plane.pixelStride, width)
        private val buffer = source.slice()
        init { require(step in 1..4 && stride > 0) }
        private val line = ByteArray((width-1)*step + 1)
        fun read(y: Int, x: Int): ByteArray {
            buffer.position(y*stride + x*step)
            buffer.get(line)
            return line
        }
    }

    private fun convert(image: Image, w: Int, h: Int, cancelled: () -> Boolean): Bitmap? {
        val crop = image.cropRect
        require(image.format == ImageFormat.YUV_420_888 && crop.width() == w && crop.height() == h)
        require(crop.left % 2 == 0 && crop.top % 2 == 0)
        val planes = image.planes
        val luma = Plane(planes[0], w)
        val u = Plane(planes[1], w/2)
        val v = Plane(planes[2], w/2)
        val out = Bitmap.createBitmap(w/2, h/2, Bitmap.Config.ARGB_8888)
        var success = false
        try {
            val line = IntArray(w/2)
            for (y in 0 until h/2) {
                if (cancelled()) return null
                readRow(luma, u, v, crop.left, crop.top + y*2, line)
                out.setPixels(line, 0, line.size, 0, y, line.size, 1)
            }
            success = true
            return out
        } finally { if (!success) out.recycle() }
    }

    internal fun readRow(luma: Plane, u: Plane, v: Plane, left: Int, py: Int, line: IntArray) {
        val ys = luma.read(py, left)
        val us = u.read(py/2, left/2)
        val vs = v.read(py/2, left/2)
        for (x in line.indices) {
            line[x] = rgb(ys[2*x*luma.step].toInt() and 255, us[x*u.step].toInt() and 255,
                vs[x*v.step].toInt() and 255)
        }
    }

    // 当前拼图使用有限范围 BT.601。
    fun rgb(y: Int, u: Int, v: Int): Int {
        val l = (y - 16)*298 + 128
        fun channel(value: Int) = ((l + value) shr 8).coerceIn(0, 255)
        return (255 shl 24) or (channel(409*(v-128)) shl 16) or
            (channel(-100*(u-128)-208*(v-128)) shl 8) or channel(516*(u-128))
    }
}
