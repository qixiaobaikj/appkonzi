package com.remote.agent.service

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.remote.agent.MyApplication
import com.remote.agent.R
import com.remote.agent.accessibility.RemoteAccessibilityService
import com.remote.agent.encoder.ScreenEncoder
import com.remote.agent.network.SignalingClient
import com.remote.agent.ui.SetupActivity
import org.json.JSONObject

class AgentForegroundService : Service() {

    companion object {
        private const val TAG = "AgentForegroundService"
        private const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "remote_agent_channel"
        const val EXTRA_MP_CODE = "mp_code"
        const val EXTRA_MP_DATA = "mp_data"
    }

    private val signalingClient = SignalingClient()
    private lateinit var app: MyApplication
    private var screenEncoder: ScreenEncoder? = null
    private var mediaProjection: MediaProjection? = null

    override fun onCreate() {
        super.onCreate()
        app = application as MyApplication
        createNotificationChannel()
        Log.d(TAG, "服务已创建")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.d(TAG, "服务启动命令收到")

        try {
            intent?.let { readMediaProjection(it) }
        } catch (e: Exception) {
            Log.e(TAG, "读取 MediaProjection 失败", e)
        }

        val notification = buildNotification(getString(R.string.notification_text))
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && mediaProjection != null) {
                startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            Log.d(TAG, "startForeground 成功")
        } catch (e: Exception) {
            Log.e(TAG, "startForeground 失败", e)
            try {
                startForeground(NOTIFICATION_ID, notification)
            } catch (e2: Exception) {
                Log.e(TAG, "startForeground 兜底也失败", e2)
                stopSelf()
                return START_NOT_STICKY
            }
        }

        if (!RemoteAccessibilityService.isRunning) {
            Log.w(TAG, "无障碍服务未启动，手势功能将不可用")
        }

        connectToServer()

        return START_STICKY
    }

    override fun onDestroy() {
        Log.d(TAG, "服务正在销毁")
        stopStreaming()
        mediaProjection?.stop()
        mediaProjection = null
        signalingClient.disconnect()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun readMediaProjection(intent: Intent) {
        val code = intent.getIntExtra(EXTRA_MP_CODE, Activity.RESULT_CANCELED)
        val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_MP_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_MP_DATA)
        }
        if (code == Activity.RESULT_OK && data != null && mediaProjection == null) {
            val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjection = mgr.getMediaProjection(code, data)
            if (mediaProjection == null) {
                Log.e(TAG, "getMediaProjection 返回 null，可能 token 已失效")
                return
            }
            mediaProjection!!.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    Log.d(TAG, "MediaProjection 已停止")
                    screenEncoder?.stop()
                    screenEncoder = null
                }
            }, null)
            Log.d(TAG, "MediaProjection 获取成功")
        } else {
            if (code != Activity.RESULT_OK) {
                Log.e(TAG, "MediaProjection 授权失败: code=$code")
            } else if (data == null) {
                Log.e(TAG, "MediaProjection 授权数据为空")
            }
        }
    }

    // ── WebSocket ──

    private fun connectToServer() {
        val serverUrl = app.getServerUrl()
        if (serverUrl.isEmpty()) {
            Log.e(TAG, "服务器地址为空")
            return
        }
        signalingClient.setCallback(object : SignalingClient.Callback {
            override fun onConnected() {
                Log.d(TAG, "WebSocket 连接成功")
                registerDevice()
            }
            override fun onMessage(msg: JSONObject) {
                handleServerMessage(msg)
            }
            override fun onDisconnected() {
                Log.d(TAG, "WebSocket 已断开")
                stopStreaming()
                updateNotification(getString(R.string.notification_text))
            }
            override fun onError(error: String) {
                Log.e(TAG, "WebSocket 错误: $error")
                stopStreaming()
            }
        })
        signalingClient.connect(serverUrl)
    }

    private fun registerDevice() {
        val msg = JSONObject().apply {
            put("type", "register")
            put("role", "agent")
            put("deviceId", app.getDeviceUid())
            put("deviceName", Build.MODEL)
        }
        signalingClient.send(msg)
        Log.d(TAG, "已注册 deviceId=${app.getDeviceUid()}")
    }

    // ── 消息处理 ──

    private fun handleServerMessage(msg: JSONObject) {
        val type = msg.optString("type", "")
        when (type) {
            "registered" -> {
                Log.d(TAG, "注册成功: ${msg.optString("deviceId")}")
                updateNotification("已连接服务器，等待控制端…")
            }
            "controller_connected" -> {
                Log.d(TAG, "控制端已连接")
                updateNotification(getString(R.string.notification_text_connected))
                startStreaming()
            }
            "controller_disconnected" -> {
                Log.d(TAG, "控制端已断开")
                stopStreaming()
                updateNotification(getString(R.string.notification_text))
            }
            "touch" -> {
                val action = msg.optString("action", "")
                val xRatio = msg.optDouble("x", 0.0).toFloat()
                val yRatio = msg.optDouble("y", 0.0).toFloat()
                handleTouchCommand(action, xRatio, yRatio)
            }
            "key" -> {
                handleKeyCommand(msg.optString("keyCode", ""))
            }
            "ping" -> signalingClient.send(JSONObject().apply { put("type", "pong") })
        }
    }

    private fun handleTouchCommand(action: String, xRatio: Float, yRatio: Float) {
        val svc = RemoteAccessibilityService.instance ?: run {
            Log.w(TAG, "无障碍服务不可用")
            return
        }
        val metrics = resources.displayMetrics
        svc.performTouch(action, xRatio * metrics.widthPixels, yRatio * metrics.heightPixels)
    }

    private fun handleKeyCommand(keyCode: String) {
        RemoteAccessibilityService.instance?.performKey(keyCode)
    }

    // ── H.264 推流 ──

    private fun startStreaming() {
        if (screenEncoder != null) {
            Log.d(TAG, "已在推流中，请求关键帧")
            screenEncoder?.requestKeyFrame()
            return
        }
        val mp = mediaProjection
        if (mp == null) {
            Log.e(TAG, "MediaProjection 未就绪，无法推流")
            signalingClient.send(JSONObject().apply {
                put("type", "stream_error")
                put("message", "被控端未授权屏幕捕获，请在App中完成步骤3授权后重新启动服务")
            })
            return
        }
        try {
            screenEncoder = ScreenEncoder(app).apply {
                onFrame = { type, data ->
                    signalingClient.sendBinary(data, type)
                }
                start(mp)
            }
            if (!screenEncoder!!.isRunning()) {
                Log.e(TAG, "ScreenEncoder 启动后未运行")
                screenEncoder = null
                return
            }
            Log.d(TAG, "H.264 推流已启动")
            screenEncoder?.requestKeyFrame()
        } catch (e: Exception) {
            Log.e(TAG, "H.264 编码器启动失败", e)
            screenEncoder = null
        }
    }

    private fun stopStreaming() {
        screenEncoder?.stop()
        screenEncoder = null
    }

    // ── 通知 ──

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID, getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_desc)
            setShowBadge(false)
        }
        (getSystemService(NotificationManager::class.java)).createNotificationChannel(channel)
    }

    private fun buildNotification(contentText: String): android.app.Notification {
        val pi = PendingIntent.getActivity(this, 0,
            Intent(this, SetupActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(contentText)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(pi)
            .setOngoing(true).setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW).build()
    }

    private fun updateNotification(text: String) {
        (getSystemService(NotificationManager::class.java)).notify(NOTIFICATION_ID, buildNotification(text))
    }
}
