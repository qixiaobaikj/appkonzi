package com.remote.agent.ui

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.remote.agent.MyApplication
import com.remote.agent.R
import com.remote.agent.databinding.ActivitySetupBinding
import com.remote.agent.service.AgentForegroundService
import com.remote.agent.utils.PermissionHelper

class SetupActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySetupBinding
    private lateinit var app: MyApplication

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        app.saveScreenCaptureResult(result.resultCode, result.data)
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            Toast.makeText(this, "屏幕捕获授权成功", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "屏幕捕获授权被拒绝", Toast.LENGTH_SHORT).show()
        }
        refreshPermissionStatus()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySetupBinding.inflate(layoutInflater)
        setContentView(binding.root)

        app = application as MyApplication

        initViews()
        loadSavedData()
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionStatus()
    }

    private fun initViews() {
        binding.cardStep1.setOnClickListener {
            PermissionHelper.openAccessibilitySettings(this)
        }
        binding.cardStep2.setOnClickListener {
            PermissionHelper.openBatteryOptimizationSettings(this)
        }
        binding.cardStep3.setOnClickListener {
            requestScreenCapture()
        }
        binding.btnStartService.setOnClickListener {
            onStartServiceClicked()
        }
    }

    private fun loadSavedData() {
        val savedUrl = app.getServerUrl()
        if (savedUrl.isNotEmpty()) {
            binding.etServerUrl.setText(savedUrl)
        }
    }

    private fun requestScreenCapture() {
        val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        screenCaptureLauncher.launch(mgr.createScreenCaptureIntent())
    }

    private fun refreshPermissionStatus() {
        val accessibilityEnabled = PermissionHelper.isAccessibilityServiceEnabled(this)
        val batteryOptIgnored = PermissionHelper.isBatteryOptimizationIgnored(this)
        val screenCaptureGranted = app.isScreenCaptureGranted()

        updateStepIcon(binding.ivStep1Status, accessibilityEnabled)
        updateStepIcon(binding.ivStep2Status, batteryOptIgnored)
        updateStepIcon(binding.ivStep3Status, screenCaptureGranted)

        if (accessibilityEnabled && batteryOptIgnored && screenCaptureGranted) {
            binding.tvStatus.text = getString(R.string.status_running)
            binding.tvStatus.setTextColor(getColor(R.color.colorSuccess))
            binding.btnStartService.text = getString(R.string.btn_start_service)
        } else {
            val missing = buildString {
                if (!accessibilityEnabled) append("需要开启无障碍服务  ")
                if (!batteryOptIgnored) append("需要忽略电池优化  ")
                if (!screenCaptureGranted) append("需要授权屏幕捕获")
            }
            binding.tvStatus.text = missing.trim()
            binding.tvStatus.setTextColor(getColor(R.color.colorWarning))
            binding.btnStartService.text = getString(R.string.btn_start_service)
        }
    }

    private fun updateStepIcon(iconView: android.widget.TextView, granted: Boolean) {
        if (granted) {
            iconView.text = "\u2705"
            iconView.setBackgroundResource(R.drawable.bg_step_icon_success)
        } else {
            iconView.text = "\u26A0\uFE0F"
            iconView.setBackgroundResource(R.drawable.bg_step_icon)
        }
    }

    private fun onStartServiceClicked() {
        val serverUrl = binding.etServerUrl.text?.toString()?.trim() ?: ""
        if (serverUrl.isEmpty()) {
            Toast.makeText(this, getString(R.string.toast_server_url_empty), Toast.LENGTH_SHORT).show()
            binding.tilServerUrl.error = "请输入服务器地址"
            return
        }
        if (!serverUrl.startsWith("ws://") && !serverUrl.startsWith("wss://")) {
            binding.tilServerUrl.error = "地址必须以 ws:// 或 wss:// 开头"
            return
        }
        binding.tilServerUrl.error = null

        if (!PermissionHelper.isAccessibilityServiceEnabled(this)) {
            Toast.makeText(this, getString(R.string.toast_need_accessibility), Toast.LENGTH_LONG).show()
            PermissionHelper.openAccessibilitySettings(this)
            return
        }

        if (!app.isScreenCaptureGranted()) {
            Toast.makeText(this, "请先授权屏幕捕获（步骤3）", Toast.LENGTH_LONG).show()
            requestScreenCapture()
            return
        }

        app.saveServerUrl(serverUrl)

        val serviceIntent = Intent(this, AgentForegroundService::class.java)

        val savedCode = app.getScreenCaptureResultCode()
        val savedData = app.getScreenCaptureData()
        if (savedCode != null && savedData != null) {
            serviceIntent.putExtra(AgentForegroundService.EXTRA_MP_CODE, savedCode)
            serviceIntent.putExtra(AgentForegroundService.EXTRA_MP_DATA, savedData)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(serviceIntent)
        } else {
            startService(serviceIntent)
        }

        binding.tvStatus.text = getString(R.string.status_connecting)
        binding.tvStatus.setTextColor(getColor(R.color.colorAccent))
        binding.tvStatus.visibility = android.view.View.VISIBLE

        Toast.makeText(this, "服务已启动", Toast.LENGTH_SHORT).show()
    }
}
