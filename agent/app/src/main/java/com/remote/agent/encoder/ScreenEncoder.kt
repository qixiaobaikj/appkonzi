package com.remote.agent.encoder

import android.app.Application
import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Build
import android.util.Log
import android.view.WindowManager
import java.nio.ByteBuffer

class ScreenEncoder(private val app: Application) {

    companion object {
        private const val TAG = "ScreenEncoder"
        private const val MIME = "video/avc"
        private const val FRAME_RATE = 24
        private const val BITRATE = 3_000_000
        private const val I_INTERVAL = 2

        /** 二进制消息类型 */
        const val MSG_TYPE_CONFIG = 1
        const val MSG_TYPE_KEYFRAME = 2
        const val MSG_TYPE_DELTA = 3
    }

    private var encoder: MediaCodec? = null
    private var vDisplay: VirtualDisplay? = null
    private var surface: android.view.Surface? = null
    private var running = false
    private var encThread: Thread? = null
    private var configData: ByteArray? = null

    var onFrame: ((type: Int, data: ByteArray) -> Unit)? = null

    fun isRunning(): Boolean = running && encThread?.isAlive == true

    fun requestKeyFrame() {
        try {
            val params = android.os.Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            encoder?.setParameters(params)
            Log.d(TAG, "已请求关键帧")
        } catch (e: Exception) {
            Log.e(TAG, "请求关键帧失败", e)
        }
    }

    fun start(mp: MediaProjection) {
        running = true

        val wm = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val out = Point()
        wm.defaultDisplay.getRealSize(out)
        var w = out.x
        var h = out.y

        if (w > 720) {
            h = h * 720 / w
            w = 720
        }
        if (h % 2 != 0) h++
        if (w % 2 != 0) w++

        val metrics = android.util.DisplayMetrics()
        wm.defaultDisplay.getRealMetrics(metrics)
        val dpi = metrics.densityDpi

        try {
            val format = MediaFormat.createVideoFormat(MIME, w, h).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, BITRATE)
                setInteger(MediaFormat.KEY_FRAME_RATE, FRAME_RATE)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_INTERVAL)
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                if (Build.VERSION.SDK_INT >= 29) {
                    setInteger("max-performance", 1)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
            }

            encoder = MediaCodec.createEncoderByType(MIME).also { codec ->
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                surface = codec.createInputSurface()
                codec.start()
            }

            vDisplay = mp.createVirtualDisplay(
                "remote_screen", w, h, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface, null, null
            )

            if (vDisplay == null) {
                Log.e(TAG, "createVirtualDisplay 返回 null")
                running = false
                try { encoder?.stop() } catch (_: Exception) {}
                try { encoder?.release() } catch (_: Exception) {}
                try { surface?.release() } catch (_: Exception) {}
                encoder = null; surface = null
                return
            }

            Log.d(TAG, "编码器启动: ${w}x${h}@${FRAME_RATE}fps ${BITRATE}bps")

            encThread = Thread({ encodeLoop() }, "h264-out").apply { start() }
        } catch (e: Exception) {
            Log.e(TAG, "编码器启动失败", e)
            running = false
        }
    }

    fun stop() {
        running = false
        encThread?.join(500)
        try { encoder?.stop() } catch (_: Exception) {}
        try { encoder?.release() } catch (_: Exception) {}
        try { vDisplay?.release() } catch (_: Exception) {}
        try { surface?.release() } catch (_: Exception) {}
        encoder = null; vDisplay = null; surface = null
        Log.d(TAG, "编码器停止")
    }

    private fun encodeLoop() {
        val info = MediaCodec.BufferInfo()
        while (running) {
            try {
                val codec = encoder ?: break
                val idx = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    idx >= 0 -> {
                        val buf = codec.getOutputBuffer(idx)
                        if (buf == null) {
                            codec.releaseOutputBuffer(idx, false)
                            continue
                        }
                        val raw = ByteArray(info.size)
                        buf.position(info.offset)
                        buf.get(raw)

                        val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        val isKey = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                        val isSync = info.flags and MediaCodec.BUFFER_FLAG_SYNC_FRAME != 0

                        if (isConfig && raw.isNotEmpty()) {
                            configData = parseCsd(raw)
                            sendFrame(MSG_TYPE_CONFIG, configData!!)
                        } else if (raw.isNotEmpty()) {
                            val type = if (isKey || isSync) MSG_TYPE_KEYFRAME else MSG_TYPE_DELTA
                            sendFrame(type, raw)
                        }

                        codec.releaseOutputBuffer(idx, false)
                    }
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val fmt = codec.outputFormat
                        Log.d(TAG, "输出格式: $fmt")
                        grabCsd(fmt)?.let { csd ->
                            configData = csd
                            sendFrame(MSG_TYPE_CONFIG, csd)
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "编码循环异常", e)
            }
        }
    }

    private fun sendFrame(type: Int, data: ByteArray) {
        onFrame?.invoke(type, data)
    }

    private fun grabCsd(fmt: MediaFormat): ByteArray? {
        val spsBb = fmt.getByteBuffer("csd-0") ?: return null
        val ppsBb = fmt.getByteBuffer("csd-1") ?: return null

        val spsRaw = ByteArray(spsBb.remaining()).also { spsBb.get(it) }
        val ppsRaw = ByteArray(ppsBb.remaining()).also { ppsBb.get(it) }

        val sps = stripStartCode(spsRaw)
        val pps = stripStartCode(ppsRaw)

        return buildAvcc(sps, pps)
    }

    private fun stripStartCode(data: ByteArray): ByteArray {
        val sc = findStartCode(data, 0)
        return if (sc > 0) data.sliceArray(sc until data.size) else data
    }

    private fun parseCsd(raw: ByteArray): ByteArray {
        val nalus = splitNalus(raw)
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        for (nal in nalus) {
            when (nal[0].toInt() and 0x1F) {
                7 -> sps = nal
                8 -> pps = nal
            }
        }
        return buildAvcc(sps, pps)
    }

    private fun buildAvcc(sps: ByteArray?, pps: ByteArray?): ByteArray {
        if (sps == null || pps == null) return ByteArray(0)
        val spsLen = sps.size
        val ppsLen = pps.size
        val buf = ByteBuffer.allocate(7 + spsLen + 2 + ppsLen)
        buf.put(1)                       // version
        buf.put(sps[1])                  // profile
        buf.put(sps[2])                  // compat
        buf.put(sps[3])                  // level
        buf.put(0xFF.toByte())           // 6 bits reserved + 2 bits nalSize (0xFC|3→0xFF)
        buf.put(0xE1.toByte())           // 3 bits reserved + 5 bits SPS count
        buf.putShort(spsLen.toShort())
        buf.put(sps)
        buf.put(1)                       // PPS count
        buf.putShort(ppsLen.toShort())
        buf.put(pps)
        return buf.array()
    }

    private fun findStartCode(data: ByteArray, off: Int): Int {
        if (off + 3 > data.size) return -1
        if (data[off] == 0.toByte() && data[off + 1] == 0.toByte() && data[off + 2] == 0.toByte() && data[off + 3] == 1.toByte()) return 4
        if (data[off] == 0.toByte() && data[off + 1] == 0.toByte() && data[off + 2] == 1.toByte()) return 3
        return -1
    }

    private fun splitNalus(data: ByteArray): List<ByteArray> {
        val result = mutableListOf<ByteArray>()
        var i = 0
        while (i < data.size) {
            val sc = findStartCode(data, i)
            if (sc < 0) break
            val start = i + sc
            var end = start
            while (end < data.size) {
                val nextSc = findStartCode(data, end)
                if (nextSc > 0) break
                end++
            }
            if (end > start) {
                result.add(data.sliceArray(start until end))
            }
            i = end
        }
        return result
    }
}
