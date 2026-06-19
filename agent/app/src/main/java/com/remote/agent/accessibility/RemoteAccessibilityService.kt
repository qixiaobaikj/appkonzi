package com.remote.agent.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.os.Build
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import androidx.annotation.RequiresApi

/**
 * 远程无障碍服务
 * 功能：
 * 1. 截取屏幕图像（takeScreenshot，Android 14+）
 * 2. 模拟触控手势（GestureDescription）
 * 3. 执行系统按键（返回/主页/最近任务）
 */
@RequiresApi(Build.VERSION_CODES.R)
class RemoteAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "RemoteAccessibilityService"

        /** 全局静态实例，供外部调用。服务启动时赋值，停止时清空 */
        @Volatile
        var instance: RemoteAccessibilityService? = null
            private set

        /** 服务是否正在运行 */
        @Volatile
        var isRunning: Boolean = false
            private set
    }

    // ─────────────────────────────────────────
    // 生命周期
    // ─────────────────────────────────────────

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        isRunning = true
        Log.d(TAG, "无障碍服务已连接")
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        instance = null
        isRunning = false
        Log.d(TAG, "无障碍服务已解绑")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        isRunning = false
        Log.d(TAG, "无障碍服务已销毁")
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 不需要处理无障碍事件，仅使用截图和手势能力
    }

    override fun onInterrupt() {
        Log.w(TAG, "无障碍服务被中断")
    }

    // ─────────────────────────────────────────
    // 截图功能（Android 14+，API 34+）
    // ─────────────────────────────────────────

    /**
     * 截取当前屏幕
     * @param callback 截图完成回调，在主线程执行；失败时 bitmap 为 null
     */
    fun captureScreen(callback: (Bitmap?) -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            Log.e(TAG, "captureScreen: 需要 Android 14+ (API 34)，当前 API=${Build.VERSION.SDK_INT}")
            callback(null)
            return
        }
        try {
            Log.d(TAG, "captureScreen: 调用 takeScreenshot")
            takeScreenshot(
                0, // Display.DEFAULT_DISPLAY
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshotResult: ScreenshotResult) {
                        try {
                            Log.d(TAG, "captureScreen: onSuccess 回调")
                            // 从 HardwareBuffer 转换为软件 Bitmap 以便后续处理
                            val hardwareBitmap = Bitmap.wrapHardwareBuffer(
                                screenshotResult.hardwareBuffer,
                                screenshotResult.colorSpace
                            )
                            screenshotResult.hardwareBuffer.close()

                            if (hardwareBitmap == null) {
                                Log.w(TAG, "captureScreen: HardwareBuffer 转换为 Bitmap 失败")
                                callback(null)
                                return
                            }

                            // 将硬件 Bitmap 转换为软件 Bitmap（可被 compress 压缩）
                            val softBitmap = hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false)
                            hardwareBitmap.recycle()
                            Log.d(TAG, "captureScreen: 成功, size=${softBitmap.width}x${softBitmap.height}")
                            callback(softBitmap)
                        } catch (e: Exception) {
                            Log.e(TAG, "captureScreen: 处理截图结果失败", e)
                            callback(null)
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        Log.e(TAG, "captureScreen: 失败，errorCode=$errorCode")
                        callback(null)
                    }
                }
            )
        } catch (e: Exception) {
            Log.e(TAG, "captureScreen: 调用 takeScreenshot 异常", e)
            callback(null)
        }
    }

    // ─────────────────────────────────────────
    // 触控手势（支持滑动/拖拽/连击）
    // ─────────────────────────────────────────

    /** 当前手势累积的路径点 */
    private val gesturePoints = mutableListOf<Pair<Float, Float>>()

    /** 上一个触摸事件的 action（用于判断是否新手势开始） */
    private var lastTouchAction: String? = null

    /** 手势最小持续时间 */
    private val GESTURE_DURATION_BASE = 50L
    /** 每移动 100px 增加的持续时间 */
    private val GESTURE_DURATION_PER_100PX = 30L

    /**
     * 执行触控手势
     * 将 down/move/up 累积为一条完整路径，在 up 时统一下发
     * 这样 swipe/scroll 等手势才会生效
     * @param action 动作类型：down / move / up
     * @param x 屏幕实际像素 X 坐标
     * @param y 屏幕实际像素 Y 坐标
     */
    fun performTouch(action: String, x: Float, y: Float) {
        try {
            when (action) {
                "down" -> {
                    // 开始新手势，记录起点
                    gesturePoints.clear()
                    gesturePoints.add(Pair(x, y))
                    lastTouchAction = "down"
                    Log.v(TAG, "手势开始: ($x, $y)")
                }
                "move" -> {
                    // 累积移动点
                    gesturePoints.add(Pair(x, y))
                    lastTouchAction = "move"
                    Log.v(TAG, "手势移动: ($x, $y), 累积点=${gesturePoints.size}")
                }
                "up" -> {
                    // 抬起：确保有终点，然后下发累积的手势
                    if (gesturePoints.isEmpty() || gesturePoints.last() != Pair(x, y)) {
                        gesturePoints.add(Pair(x, y))
                    }
                    lastTouchAction = "up"
                    dispatchGestureInternal()
                    gesturePoints.clear()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "执行触控手势失败: action=$action, x=$x, y=$y", e)
            gesturePoints.clear()
        }
    }

    /**
     * 下发累积的手势
     * 将 gesturePoints 中的所有点构建为一条路径
     * 根据总距离计算合适的手势持续时间
     */
    private fun dispatchGestureInternal() {
        if (gesturePoints.size < 2) {
            Log.w(TAG, "手势点不足，忽略: ${gesturePoints.size}个点")
            return
        }

        val path = Path()
        val startX = gesturePoints[0].first
        val startY = gesturePoints[0].second
        path.moveTo(startX, startY)

        // 计算总路径距离
        var totalDist = 0f
        var prevX = startX
        var prevY = startY
        for (i in 1 until gesturePoints.size) {
            val (px, py) = gesturePoints[i]
            path.lineTo(px, py)
            totalDist += kotlin.math.sqrt(((px - prevX) * (px - prevX) + (py - prevY) * (py - prevY)).toDouble()).toFloat()
            prevX = px
            prevY = py
        }

        // 根据距离决定持续时间：点按约 50ms，全屏滑动约 300ms
        val duration = (GESTURE_DURATION_BASE + (totalDist / 100f) * GESTURE_DURATION_PER_100PX).toLong()
            .coerceIn(GESTURE_DURATION_BASE, 500L)

        val stroke = GestureDescription.StrokeDescription(path, 0L, duration, false)
        val gesture = GestureDescription.Builder()
            .addStroke(stroke)
            .build()

        Log.d(TAG, "下发累积手势: ${gesturePoints.size}个点, 距离=${totalDist.toInt()}px, 时长为${duration}ms")
        dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription) {
                Log.d(TAG, "累积手势执行完成 (${gesturePoints.size}点, $duration ms)")
            }

            override fun onCancelled(gestureDescription: GestureDescription) {
                Log.w(TAG, "累积手势被取消 (${gesturePoints.size}点, $duration ms)")
            }
        }, null)
    }

    // ─────────────────────────────────────────
    // 系统按键
    // ─────────────────────────────────────────

    /**
     * 执行系统按键操作
     * @param keyCode 按键名称：BACK / HOME / RECENT
     */
    fun performKey(keyCode: String) {
        val action = when (keyCode.uppercase()) {
            "BACK"   -> GLOBAL_ACTION_BACK
            "HOME"   -> GLOBAL_ACTION_HOME
            "RECENT" -> GLOBAL_ACTION_RECENTS
            else -> {
                Log.w(TAG, "未知按键: $keyCode")
                return
            }
        }
        val result = performGlobalAction(action)
        Log.d(TAG, "执行系统按键 $keyCode: ${if (result) "成功" else "失败"}")
    }
}
