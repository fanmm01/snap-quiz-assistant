package com.snapquiz.app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs
    private val apiClient = ApiClient()
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private lateinit var etServerUrl: EditText
    private lateinit var etApiToken: EditText
    private lateinit var tvModelValue: TextView
    private lateinit var tvConnStatus: TextView
    private lateinit var etBridgeGroup: EditText
    private lateinit var rgBridgeMode: RadioGroup
    private lateinit var rbModeAppend: RadioButton
    private lateinit var rbModeNew: RadioButton
    private lateinit var tvOverlayStatus: TextView
    private lateinit var btnGrantOverlay: Button
    private lateinit var tvNotifStatus: TextView
    private lateinit var btnGrantNotif: Button
    private lateinit var btnStartOverlay: Button
    private lateinit var btnStopOverlay: Button

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { refreshPermissionState() }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val svcIntent = Intent(this, FloatingQuizService::class.java).apply {
                action = FloatingQuizService.ACTION_START
                putExtra(FloatingQuizService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(FloatingQuizService.EXTRA_RESULT_DATA, result.data)
            }
            ContextCompat.startForegroundService(this, svcIntent)
            Toast.makeText(this, "悬浮窗已开启，可切换至题目界面", Toast.LENGTH_SHORT).show()
            moveTaskToBack(true)
        } else {
            Toast.makeText(this, "需要允许屏幕捕获才能进行截屏答题", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)

        etServerUrl = findViewById(R.id.etServerUrl)
        etApiToken = findViewById(R.id.etApiToken)
        tvModelValue = findViewById(R.id.tvModelValue)
        tvConnStatus = findViewById(R.id.tvConnStatus)
        etBridgeGroup = findViewById(R.id.etBridgeGroup)
        rgBridgeMode = findViewById(R.id.rgBridgeMode)
        rbModeAppend = findViewById(R.id.rbModeAppend)
        rbModeNew = findViewById(R.id.rbModeNew)
        tvOverlayStatus = findViewById(R.id.tvOverlayStatus)
        btnGrantOverlay = findViewById(R.id.btnGrantOverlay)
        tvNotifStatus = findViewById(R.id.tvNotifStatus)
        btnGrantNotif = findViewById(R.id.btnGrantNotif)
        btnStartOverlay = findViewById(R.id.btnStartOverlay)
        btnStopOverlay = findViewById(R.id.btnStopOverlay)

        // Load saved preferences
        etServerUrl.setText(prefs.serverUrl)
        etApiToken.setText(prefs.apiToken)
        tvModelValue.text = "${prefs.modelId} (Gemini 4 Neon 中)"
        etBridgeGroup.setText(prefs.bridgeGroupId)
        if (prefs.bridgeMode == "new") {
            rbModeNew.isChecked = true
        } else {
            rbModeAppend.isChecked = true
        }

        findViewById<Button>(R.id.btnTestConn).setOnClickListener {
            saveInputs()
            runConnectionTest()
        }

        btnGrantOverlay.setOnClickListener {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }

        btnGrantNotif.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        btnStartOverlay.setOnClickListener {
            saveInputs()
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "请先开启“悬浮窗（显示在其他应用上层）”权限", Toast.LENGTH_SHORT).show()
                btnGrantOverlay.performClick()
                return@setOnClickListener
            }
            if (!hasNotifPermission() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            requestScreenCapture()
        }

        btnStopOverlay.setOnClickListener {
            val stopIntent = Intent(this, FloatingQuizService::class.java).apply {
                action = FloatingQuizService.ACTION_STOP
            }
            startService(stopIntent)
            Toast.makeText(this, "已关闭悬浮窗服务", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionState()
    }

    override fun onPause() {
        saveInputs()
        super.onPause()
    }

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }

    private fun saveInputs() {
        prefs.serverUrl = etServerUrl.text.toString()
        prefs.apiToken = etApiToken.text.toString()
        prefs.bridgeGroupId = etBridgeGroup.text.toString().ifBlank { BuildConfig.DEFAULT_BRIDGE_GROUP }
        prefs.bridgeMode = if (rbModeNew.isChecked) "new" else "append"
    }

    private fun refreshPermissionState() {
        val overlayOk = Settings.canDrawOverlays(this)
        tvOverlayStatus.text = if (overlayOk) "悬浮窗权限：已开启 ✓" else "悬浮窗权限：未开启（必须）"
        tvOverlayStatus.setTextColor(if (overlayOk) 0xFF4ADE80.toInt() else 0xFFFCA5A5.toInt())
        btnGrantOverlay.isEnabled = !overlayOk
        btnGrantOverlay.alpha = if (overlayOk) 0.45f else 1.0f

        val notifOk = hasNotifPermission()
        tvNotifStatus.text = if (notifOk) "前台通知权限：已允许 ✓" else "前台通知权限：未开启（推荐）"
        tvNotifStatus.setTextColor(if (notifOk) 0xFF4ADE80.toInt() else 0xFFFDE68A.toInt())
        btnGrantNotif.isEnabled = !notifOk
        btnGrantNotif.alpha = if (notifOk) 0.45f else 1.0f
    }

    private fun hasNotifPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun requestScreenCapture() {
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val captureIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            mgr.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mgr.createScreenCaptureIntent()
        }
        screenCaptureLauncher.launch(captureIntent)
    }

    private fun runConnectionTest() {
        tvConnStatus.text = "正在测试连接…"
        tvConnStatus.setTextColor(0xFF38BDF8.toInt())
        val url = prefs.serverUrl
        val token = prefs.apiToken
        uiScope.launch {
            val res = withContext(Dispatchers.IO) {
                apiClient.testConnection(url, token)
            }
            if (res.ok) {
                res.defaultModel?.let { prefs.modelId = it }
                tvModelValue.text = "${prefs.modelId} (${res.modelLabel ?: "Neon 中"})"
                tvConnStatus.text = "✓ ${res.message}"
                tvConnStatus.setTextColor(0xFF4ADE80.toInt())
            } else {
                tvConnStatus.text = "✗ ${res.message}"
                tvConnStatus.setTextColor(0xFFFCA5A5.toInt())
            }
        }
    }
}
