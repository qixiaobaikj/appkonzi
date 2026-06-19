package com.remote.controller.ui

import android.graphics.RectF
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.remote.controller.R
import com.remote.controller.databinding.ActivityRemoteControlBinding
import com.remote.controller.network.SignalingClient
import org.json.JSONObject
import java.util.UUID

class RemoteControlActivity : AppCompatActivity(), SignalingClient.Callback {

    companion object {
        private const val TAG = "RemoteControlActivity"
        private const val MSG_CONFIG = 1
        private const val MSG_KEYFRAME = 2
        private const val MSG_DELTA = 3
    }

    private lateinit var binding: ActivityRemoteControlBinding
    private lateinit var signalingClient: SignalingClient
    private lateinit var targetDeviceId: String
    private lateinit var targetDeviceName: String
    private lateinit var serverUrl: String

    private var decoder: MediaCodec? = null
    private var configData: ByteArray? = null
    private var frameCount = 0
    private var lastFpsTime = 0L
    private var surfaceReady = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityRemoteControlBinding.inflate(layoutInflater)
        setContentView(binding.root)

        targetDeviceId = intent.getStringExtra("device_id") ?: ""
        targetDeviceName = intent.getStringExtra("device_name") ?: "被控端"
        serverUrl = intent.getStringExtra("server_url") ?: ""

        if (targetDeviceId.isEmpty() || serverUrl.isEmpty()) {
            Toast.makeText(this, "参数错误", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        binding.tvDeviceName.text = targetDeviceName
        binding.tvLatency.text = getString(R.string.label_latency, 0)
        binding.tvFps.text = getString(R.string.label_fps, 0)

        setupSurface()
        setupListeners()

        signalingClient = SignalingClient()
        signalingClient.setCallback(this)
        signalingClient.connect(serverUrl)
    }

    private fun setupSurface() {
        val surfaceView = findViewById<SurfaceView>(R.id.surfaceView)
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                surfaceReady = true
                configData?.let { initDecoder(holder.surface, it) }
            }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {}
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                surfaceReady = false
                releaseDecoder()
            }
        })
    }

    private fun initDecoder(surface: android.view.Surface, avcc: ByteArray) {
        try {
            releaseDecoder()
            val format = MediaFormat.createVideoFormat("video/avc", 0, 0)
            val bb = java.nio.ByteBuffer.wrap(avcc)
            format.setByteBuffer("csd-0", bb)
            decoder = MediaCodec.createDecoderByType("video/avc").also { codec ->
                codec.configure(format, surface, null, 0)
                codec.start()
            }
            Log.d(TAG, "解码器已初始化")
        } catch (e: Exception) {
            Log.e(TAG, "初始化解码器失败", e)
        }
    }

    private fun releaseDecoder() {
        try { decoder?.stop() } catch (_: Exception) {}
        try { decoder?.release() } catch (_: Exception) {}
        decoder = null
    }

    private fun decodeFrame(data: ByteArray, isKeyframe: Boolean) {
        val codec = decoder ?: return
        val inIndex = codec.dequeueInputBuffer(10_000)
        if (inIndex < 0) return
        val inBuf = codec.getInputBuffer(inIndex) ?: return
        inBuf.clear()
        inBuf.put(data)
        val flags = if (isKeyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
        codec.queueInputBuffer(inIndex, 0, data.size, System.nanoTime() / 1000, flags)

        val info = MediaCodec.BufferInfo()
        var outIndex = codec.dequeueOutputBuffer(info, 10_000)
        while (outIndex >= 0) {
            codec.releaseOutputBuffer(outIndex, true)
            outIndex = codec.dequeueOutputBuffer(info, 0)
        }

        frameCount++
        val now = System.currentTimeMillis()
        if (now - lastFpsTime >= 1000) {
            val fps = (frameCount * 1000f / (now - lastFpsTime)).toInt()
            binding.tvFps.text = getString(R.string.label_fps, fps)
            frameCount = 0
            lastFpsTime = now
        }
    }

    private fun setupListeners() {
        binding.btnBack.setOnClickListener { finish() }

        binding.viewTouchOverlay.setOnTouchListener { _, event ->
            handleTouchOverlayEvent(event); true
        }

        binding.btnKeyBack.setOnClickListener { sendKeyEvent("BACK") }
        binding.btnKeyHome.setOnClickListener { sendKeyEvent("HOME") }
        binding.btnKeyRecent.setOnClickListener { sendKeyEvent("RECENT") }
    }

    private fun sendKeyEvent(keyCode: String) {
        if (!signalingClient.isConnected()) return
        signalingClient.send(JSONObject().apply {
            put("type", "key"); put("keyCode", keyCode)
        })
    }

    private fun handleTouchOverlayEvent(event: MotionEvent) {
        if (!signalingClient.isConnected()) return
        val action = when (event.action) {
            MotionEvent.ACTION_DOWN -> "down"
            MotionEvent.ACTION_MOVE -> "move"
            MotionEvent.ACTION_UP -> "up"
            else -> return
        }
        val sv = findViewById<SurfaceView>(R.id.surfaceView)
        val w = sv.width.toFloat()
        val h = sv.height.toFloat()
        if (w <= 0 || h <= 0) return
        val ratioX = (event.x / w).coerceIn(0f, 1f)
        val ratioY = (event.y / h).coerceIn(0f, 1f)
        signalingClient.send(JSONObject().apply {
            put("type", "touch"); put("action", action); put("x", ratioX); put("y", ratioY)
        })
    }

    // ==================== WebSocket ====================

    override fun onConnected() {
        val prefs = getSharedPreferences("remote_control_prefs", MODE_PRIVATE)
        val controllerId = prefs.getString("controller_id", UUID.randomUUID().toString())
        signalingClient.send(JSONObject().apply {
            put("type", "register"); put("role", "controller"); put("deviceId", controllerId)
        })
        binding.root.postDelayed({
            if (signalingClient.isConnected()) {
                signalingClient.send(JSONObject().apply {
                    put("type", "connect"); put("targetDeviceId", targetDeviceId)
                })
            }
        }, 500)
    }

    override fun onMessage(message: JSONObject) {
        when (message.optString("type")) {
            "agent_connected" -> {
                binding.progressBar.visibility = View.GONE
                binding.viewStatusDot.setBackgroundResource(R.drawable.bg_status_dot_green)
                binding.tvDeviceName.text = "$targetDeviceName (${getString(R.string.label_connected)})"
                lastFpsTime = System.currentTimeMillis()
                frameCount = 0
            }
            "agent_disconnected" -> {
                binding.viewStatusDot.setBackgroundResource(R.drawable.bg_status_dot_red)
                binding.tvDeviceName.text = "$targetDeviceName (${getString(R.string.label_disconnected)})"
                Toast.makeText(this, R.string.toast_device_offline, Toast.LENGTH_SHORT).show()
                finish()
            }
            "stream_error" -> {
                binding.progressBar.visibility = View.GONE
                Toast.makeText(this, message.optString("message", "推流错误"), Toast.LENGTH_LONG).show()
            }
            "error" -> {
                Toast.makeText(this, message.optString("message", "未知错误"), Toast.LENGTH_LONG).show()
                finish()
            }
        }
    }

    override fun onBinaryMessage(data: ByteArray) {
        if (data.isEmpty()) return
        val type = data[0].toInt() and 0xFF
        val payload = data.sliceArray(1 until data.size)

        when (type) {
            MSG_CONFIG -> {
                configData = payload
                if (surfaceReady) {
                    val sv = findViewById<SurfaceView>(R.id.surfaceView)
                    initDecoder(sv.holder.surface, payload)
                }
            }
            MSG_KEYFRAME -> {
                binding.progressBar.visibility = View.GONE
                if (decoder == null && configData != null && surfaceReady) {
                    val sv = findViewById<SurfaceView>(R.id.surfaceView)
                    initDecoder(sv.holder.surface, configData!!)
                }
                decodeFrame(payload, true)
            }
            MSG_DELTA -> {
                decodeFrame(payload, false)
            }
        }
    }

    override fun onDisconnected(reason: String) {
        binding.viewStatusDot.setBackgroundResource(R.drawable.bg_status_dot_red)
        binding.tvDeviceName.text = "$targetDeviceName (网络断开)"
        binding.progressBar.visibility = View.VISIBLE
    }

    override fun onError(error: String) {
        Log.e(TAG, "信令客户端错误: $error")
    }

    override fun onDestroy() {
        super.onDestroy()
        if (signalingClient.isConnected()) {
            signalingClient.send(JSONObject().apply { put("type", "disconnect") })
        }
        signalingClient.disconnect()
        releaseDecoder()
    }
}
