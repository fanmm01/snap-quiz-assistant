package com.snapquiz.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs
    private val apiClient = ApiClient()
    private val directClient = DirectApiClient()
    private lateinit var historyStore: QuizHistoryStore
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private lateinit var tvVersionPill: TextView
    private lateinit var btnManageProvidersMain: Button
    private lateinit var btnOpenHistoryMain: Button
    private lateinit var tvActiveProviderBanner: TextView
    private lateinit var boxSelfHostedInputs: View
    private lateinit var tvCustomProviderHint: TextView
    private lateinit var etServerUrl: EditText
    private lateinit var etApiToken: EditText
    private lateinit var spModel: Spinner
    private lateinit var cbAllowTools: CheckBox
    private lateinit var cbAllowBgContinueOnTimeout: CheckBox
    private lateinit var cbShowQuickDock: CheckBox
    private lateinit var boxQuickDockItems: View
    private lateinit var pillDockNext: TextView
    private lateinit var pillDockCrop: TextView
    private lateinit var pillDockSupp: TextView
    private lateinit var pillDockScroll: TextView
    private lateinit var pillDockAuto: TextView
    private lateinit var etScrollMaxPages: EditText
    private lateinit var tvConnStatus: TextView
    private lateinit var tvOptMin: TextView
    private lateinit var tvOptMax: TextView
    private lateinit var tvNextMin: TextView
    private lateinit var tvNextMax: TextView
    private lateinit var tvSettleMin: TextView
    private lateinit var tvSettleMax: TextView
    private lateinit var tvAutoMaxQ: TextView
    private lateinit var cbAutoStopOnSamePage: CheckBox
    private lateinit var cbAutoFallbackProvider: CheckBox
    private lateinit var cbAutoReturnAfterRefusal: CheckBox
    private lateinit var cbAutoScrollCapture: CheckBox
    private lateinit var etBridgeGroup: EditText
    private lateinit var rgBridgeMode: RadioGroup
    private lateinit var rbModeAppend: RadioButton
    private lateinit var rbModeNew: RadioButton
    private lateinit var tvOverlayStatus: TextView
    private lateinit var btnGrantOverlay: Button
    private lateinit var tvNotifStatus: TextView
    private lateinit var btnGrantNotif: Button
    private lateinit var tvScrollA11yStatus: TextView
    private lateinit var btnGrantScrollA11y: Button
    private lateinit var tvUpdateStatus: TextView
    private lateinit var btnCheckUpdate: Button
    private lateinit var btnStartOverlay: Button
    private lateinit var btnStopOverlay: Button

    private var currentModels: List<ModelOption> = emptyList()
    private var suppressSpinnerCallback = false
    private var pendingInstallApk: File? = null

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { refreshPermissionState() }

    private val installPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        val apk = pendingInstallApk
        if (apk != null && apk.exists() && packageManager.canRequestPackageInstalls()) {
            pendingInstallApk = null
            launchApkInstaller(apk)
        }
    }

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
        historyStore = QuizHistoryStore(this)

        tvVersionPill = findViewById(R.id.tvVersionPill)
        btnManageProvidersMain = findViewById(R.id.btnManageProviders)
        btnOpenHistoryMain = findViewById(R.id.btnOpenHistoryMain)
        tvActiveProviderBanner = findViewById(R.id.tvActiveProviderBanner)
        boxSelfHostedInputs = findViewById(R.id.boxSelfHostedInputs)
        tvCustomProviderHint = findViewById(R.id.tvCustomProviderHint)
        etServerUrl = findViewById(R.id.etServerUrl)
        etApiToken = findViewById(R.id.etApiToken)
        spModel = findViewById(R.id.spModel)
        cbAllowTools = findViewById(R.id.cbAllowTools)
        cbAllowBgContinueOnTimeout = findViewById(R.id.cbAllowBgContinueOnTimeout)
        cbShowQuickDock = findViewById(R.id.cbShowQuickDock)
        boxQuickDockItems = findViewById(R.id.boxQuickDockItems)
        pillDockNext = findViewById(R.id.pillDockNext)
        pillDockCrop = findViewById(R.id.pillDockCrop)
        pillDockSupp = findViewById(R.id.pillDockSupp)
        pillDockScroll = findViewById(R.id.pillDockScroll)
        pillDockAuto = findViewById(R.id.pillDockAuto)
        etScrollMaxPages = findViewById(R.id.etScrollMaxPages)
        tvConnStatus = findViewById(R.id.tvConnStatus)
        tvOptMin = findViewById(R.id.tvOptMin)
        tvOptMax = findViewById(R.id.tvOptMax)
        tvNextMin = findViewById(R.id.tvNextMin)
        tvNextMax = findViewById(R.id.tvNextMax)
        tvSettleMin = findViewById(R.id.tvSettleMin)
        tvSettleMax = findViewById(R.id.tvSettleMax)
        tvAutoMaxQ = findViewById(R.id.tvAutoMaxQ)
        cbAutoStopOnSamePage = findViewById(R.id.cbAutoStopOnSamePage)
        cbAutoFallbackProvider = findViewById(R.id.cbAutoFallbackProvider)
        cbAutoReturnAfterRefusal = findViewById(R.id.cbAutoReturnAfterRefusal)
        cbAutoScrollCapture = findViewById(R.id.cbAutoScrollCapture)
        etBridgeGroup = findViewById(R.id.etBridgeGroup)
        rgBridgeMode = findViewById(R.id.rgBridgeMode)
        rbModeAppend = findViewById(R.id.rbModeAppend)
        rbModeNew = findViewById(R.id.rbModeNew)
        tvOverlayStatus = findViewById(R.id.tvOverlayStatus)
        btnGrantOverlay = findViewById(R.id.btnGrantOverlay)
        tvNotifStatus = findViewById(R.id.tvNotifStatus)
        btnGrantNotif = findViewById(R.id.btnGrantNotif)
        tvScrollA11yStatus = findViewById(R.id.tvScrollA11yStatus)
        btnGrantScrollA11y = findViewById(R.id.btnGrantScrollA11y)
        tvUpdateStatus = findViewById(R.id.tvUpdateStatus)
        btnCheckUpdate = findViewById(R.id.btnCheckUpdate)
        btnStartOverlay = findViewById(R.id.btnStartOverlay)
        btnStopOverlay = findViewById(R.id.btnStopOverlay)

        tvVersionPill.text = "v${BuildConfig.VERSION_NAME}"
        etServerUrl.setText(prefs.serverUrl)
        etApiToken.setText(prefs.apiToken)
        etBridgeGroup.setText(prefs.bridgeGroupId)
        cbAllowTools.isChecked = prefs.allowTools
        cbAllowTools.setOnCheckedChangeListener { _, isChecked ->
            prefs.allowTools = isChecked
        }
        cbAllowBgContinueOnTimeout.isChecked = prefs.allowBgContinueOnTimeout
        cbAllowBgContinueOnTimeout.setOnCheckedChangeListener { _, isChecked ->
            prefs.allowBgContinueOnTimeout = isChecked
        }
        cbShowQuickDock.isChecked = prefs.showQuickDock
        cbShowQuickDock.setOnCheckedChangeListener { _, isChecked ->
            prefs.showQuickDock = isChecked
            refreshQuickDockPills()
            FloatingQuizService.refreshQuickDockConfig()
        }
        setupQuickDockItemToggles()
        etScrollMaxPages.setText(prefs.scrollMaxPages.toString())
        etScrollMaxPages.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val parsed = s?.toString()?.trim()?.toIntOrNull()
                if (parsed != null && parsed >= 1) {
                    prefs.scrollMaxPages = parsed
                }
            }
        })
        etScrollMaxPages.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) {
                val parsed = etScrollMaxPages.text?.toString()?.trim()?.toIntOrNull()
                if (parsed != null && parsed >= 1) {
                    prefs.scrollMaxPages = parsed
                    val normalized = parsed.toString()
                    if (etScrollMaxPages.text?.toString() != normalized) {
                        etScrollMaxPages.setText(normalized)
                    }
                } else {
                    etScrollMaxPages.setText(prefs.scrollMaxPages.toString())
                }
            }
        }

        btnManageProvidersMain.setOnClickListener {
            saveInputs()
            startActivity(Intent(this, ProviderManagerActivity::class.java))
        }
        findViewById<View>(R.id.btnAddCustomApiMain).setOnClickListener {
            saveInputs()
            val intent = Intent(this, ProviderManagerActivity::class.java).apply {
                putExtra(ProviderManagerActivity.EXTRA_OPEN_ADD, true)
            }
            startActivity(intent)
        }
        btnOpenHistoryMain.setOnClickListener {
            startActivity(Intent(this, HistoryActivity::class.java))
        }

        setupAutoDelayControls()

        if (prefs.bridgeMode == "new") {
            rbModeNew.isChecked = true
        } else {
            rbModeAppend.isChecked = true
        }

        bindModelSpinner(prefs.getUnifiedModels(), prefs.selectedUnifiedModelId)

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

        btnGrantScrollA11y.setOnClickListener {
            showAccessibilityGuideDialog()
        }

        btnCheckUpdate.setOnClickListener {
            saveInputs()
            runUpdateCheck(silent = false)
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

        // Silent background update check on app launch
        runUpdateCheck(silent = true)
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionState()
        refreshProviderUi()
        refreshAutoDelayLabels()
        cbShowQuickDock.isChecked = prefs.showQuickDock
        refreshQuickDockPills()
        btnOpenHistoryMain.text = "📚 历史记录 (${historyStore.count()})"
    }

    override fun onPause() {
        saveInputs()
        super.onPause()
    }

    override fun onDestroy() {
        historyStore.close()
        uiScope.cancel()
        super.onDestroy()
    }

    private fun refreshProviderUi() {
        val customs = prefs.getCustomProviders()
        val enabledCustoms = customs.filter { it.enabled }
        btnManageProvidersMain.text = "🔑 自定义 API Key (${enabledCustoms.size})"

        // Always keep self-hosted server configuration visible so server & custom APIs truly coexist
        boxSelfHostedInputs.visibility = View.VISIBLE
        tvCustomProviderHint.visibility = View.VISIBLE
        tvCustomProviderHint.text = if (enabledCustoms.isEmpty()) {
            "自定义 API：未配置（可与 Gemini / Codex / Claude 共存于下方模型列表）"
        } else {
            val names = enabledCustoms.joinToString("、") { "${it.name}(${it.models.size})" }
            "已共存自定义 API：$names"
        }

        updateActiveRouteBanner(prefs.selectedUnifiedModelId)
        bindModelSpinner(prefs.getUnifiedModels(), prefs.selectedUnifiedModelId)
    }

    private fun updateActiveRouteBanner(unifiedModelId: String) {
        when (val route = prefs.resolveRoute(unifiedModelId)) {
            is SolveRoute.CustomApi -> {
                tvActiveProviderBanner.text =
                    "当前路由：🔌 ${route.profile.name}（${route.profile.type.displayName}）"
            }
            is SolveRoute.SelfHosted -> {
                val fam = AutoFallbackPlanner.classifyFamily(route.serverModelId)
                tvActiveProviderBanner.text =
                    "当前路由：SnapQuiz 自建服务器（${fam.displayName}）"
            }
        }
    }

    private fun setupQuickDockItemToggles() {
        fun toggleItem(getter: () -> Boolean, setter: (Boolean) -> Unit) {
            val current = getter()
            if (current && prefs.quickDockVisibleCount() <= 1) {
                Toast.makeText(this, "至少保留 1 枚快捷按钮，或关闭上方副浮条总开关", Toast.LENGTH_SHORT).show()
                return
            }
            setter(!current)
            refreshQuickDockPills()
            FloatingQuizService.refreshQuickDockConfig()
        }

        pillDockNext.setOnClickListener { toggleItem({ prefs.dockShowNext }, { prefs.dockShowNext = it }) }
        pillDockCrop.setOnClickListener { toggleItem({ prefs.dockShowCrop }, { prefs.dockShowCrop = it }) }
        pillDockSupp.setOnClickListener { toggleItem({ prefs.dockShowSupp }, { prefs.dockShowSupp = it }) }
        pillDockScroll.setOnClickListener { toggleItem({ prefs.dockShowScroll }, { prefs.dockShowScroll = it }) }
        pillDockAuto.setOnClickListener { toggleItem({ prefs.dockShowAuto }, { prefs.dockShowAuto = it }) }
        refreshQuickDockPills()
    }

    private fun refreshQuickDockPills() {
        boxQuickDockItems.alpha = if (prefs.showQuickDock) 1.0f else 0.45f
        fun stylePill(tv: TextView, enabled: Boolean, label: String) {
            tv.text = if (enabled) "✓ $label" else label
            tv.setBackgroundResource(if (enabled) R.drawable.bg_pill_model_active else R.drawable.bg_pill_model_item)
            tv.setTextColor(if (enabled) 0xFFFFFFFF.toInt() else 0xFFCBD5E1.toInt())
        }
        stylePill(pillDockNext, prefs.dockShowNext, "下·下一题")
        stylePill(pillDockCrop, prefs.dockShowCrop, "框·部分框选")
        stylePill(pillDockSupp, prefs.dockShowSupp, "补·补图")
        stylePill(pillDockScroll, prefs.dockShowScroll, "长·截长图")
        stylePill(pillDockAuto, prefs.dockShowAuto, "自·全自动")
    }

    private fun setupAutoDelayControls() {
        findViewById<View>(R.id.btnOptMinMinus).setOnClickListener {
            prefs.autoOptionDelayMinMs = prefs.autoOptionDelayMinMs - 100L
            refreshAutoDelayLabels()
        }
        findViewById<View>(R.id.btnOptMinPlus).setOnClickListener {
            prefs.autoOptionDelayMinMs = prefs.autoOptionDelayMinMs + 100L
            refreshAutoDelayLabels()
        }
        findViewById<View>(R.id.btnOptMaxMinus).setOnClickListener {
            prefs.autoOptionDelayMaxMs = prefs.autoOptionDelayMaxMs - 100L
            refreshAutoDelayLabels()
        }
        findViewById<View>(R.id.btnOptMaxPlus).setOnClickListener {
            prefs.autoOptionDelayMaxMs = prefs.autoOptionDelayMaxMs + 100L
            refreshAutoDelayLabels()
        }
        findViewById<View>(R.id.btnNextMinMinus).setOnClickListener {
            prefs.autoNextDelayMinMs = prefs.autoNextDelayMinMs - 500L
            refreshAutoDelayLabels()
        }
        findViewById<View>(R.id.btnNextMinPlus).setOnClickListener {
            prefs.autoNextDelayMinMs = prefs.autoNextDelayMinMs + 500L
            refreshAutoDelayLabels()
        }
        findViewById<View>(R.id.btnNextMaxMinus).setOnClickListener {
            prefs.autoNextDelayMaxMs = prefs.autoNextDelayMaxMs - 500L
            refreshAutoDelayLabels()
        }
        findViewById<View>(R.id.btnNextMaxPlus).setOnClickListener {
            prefs.autoNextDelayMaxMs = prefs.autoNextDelayMaxMs + 500L
            refreshAutoDelayLabels()
        }
        findViewById<View>(R.id.btnSettleMinMinus).setOnClickListener {
            prefs.autoPostNextSettleMinMs = prefs.autoPostNextSettleMinMs - 200L
            refreshAutoDelayLabels()
        }
        findViewById<View>(R.id.btnSettleMinPlus).setOnClickListener {
            prefs.autoPostNextSettleMinMs = prefs.autoPostNextSettleMinMs + 200L
            refreshAutoDelayLabels()
        }
        findViewById<View>(R.id.btnSettleMaxMinus).setOnClickListener {
            prefs.autoPostNextSettleMaxMs = prefs.autoPostNextSettleMaxMs - 200L
            refreshAutoDelayLabels()
        }
        findViewById<View>(R.id.btnSettleMaxPlus).setOnClickListener {
            prefs.autoPostNextSettleMaxMs = prefs.autoPostNextSettleMaxMs + 200L
            refreshAutoDelayLabels()
        }
        findViewById<View>(R.id.btnAutoMaxQMinus).setOnClickListener {
            prefs.autoMaxQuestions = prefs.autoMaxQuestions - 5
            refreshAutoDelayLabels()
        }
        findViewById<View>(R.id.btnAutoMaxQPlus).setOnClickListener {
            prefs.autoMaxQuestions = prefs.autoMaxQuestions + 5
            refreshAutoDelayLabels()
        }
        cbAutoStopOnSamePage.isChecked = prefs.autoStopOnSamePage
        cbAutoStopOnSamePage.setOnCheckedChangeListener { _, isChecked ->
            prefs.autoStopOnSamePage = isChecked
        }
        cbAutoFallbackProvider.isChecked = prefs.autoFallbackProvider
        cbAutoReturnAfterRefusal.isChecked = prefs.autoReturnAfterRefusal
        cbAutoReturnAfterRefusal.isEnabled = prefs.autoFallbackProvider
        cbAutoReturnAfterRefusal.alpha = if (prefs.autoFallbackProvider) 1.0f else 0.45f
        cbAutoFallbackProvider.setOnCheckedChangeListener { _, isChecked ->
            prefs.autoFallbackProvider = isChecked
            cbAutoReturnAfterRefusal.isEnabled = isChecked
            cbAutoReturnAfterRefusal.alpha = if (isChecked) 1.0f else 0.45f
        }
        cbAutoReturnAfterRefusal.setOnCheckedChangeListener { _, isChecked ->
            prefs.autoReturnAfterRefusal = isChecked
        }
        cbAutoScrollCapture.isChecked = prefs.autoScrollCapture
        cbAutoScrollCapture.setOnCheckedChangeListener { _, isChecked ->
            prefs.autoScrollCapture = isChecked
        }
        refreshAutoDelayLabels()
    }

    private fun refreshAutoDelayLabels() {
        tvOptMin.text = String.format(Locale.US, "%.1fs", prefs.autoOptionDelayMinMs / 1000.0)
        tvOptMax.text = String.format(Locale.US, "%.1fs", prefs.autoOptionDelayMaxMs / 1000.0)
        tvNextMin.text = String.format(Locale.US, "%.1fs", prefs.autoNextDelayMinMs / 1000.0)
        tvNextMax.text = String.format(Locale.US, "%.1fs", prefs.autoNextDelayMaxMs / 1000.0)
        tvSettleMin.text = String.format(Locale.US, "%.1fs", prefs.autoPostNextSettleMinMs / 1000.0)
        tvSettleMax.text = String.format(Locale.US, "%.1fs", prefs.autoPostNextSettleMaxMs / 1000.0)
        tvAutoMaxQ.text = "${prefs.autoMaxQuestions} 题"
    }

    private fun bindModelSpinner(models: List<ModelOption>, selectedId: String) {
        val list = if (models.isNotEmpty()) models else Prefs.DEFAULT_MODELS
        currentModels = list
        val labels = list.map { it.label }

        val adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, labels) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = super.getView(position, convertView, parent) as TextView
                v.setTextColor(0xFF93C5FD.toInt())
                v.textSize = 13.5f
                return v
            }

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = super.getDropDownView(position, convertView, parent) as TextView
                v.setTextColor(0xFFF8FAFC.toInt())
                v.setBackgroundColor(0xFF1E293B.toInt())
                v.setPadding(28, 24, 28, 24)
                v.textSize = 13.5f
                return v
            }
        }
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)

        suppressSpinnerCallback = true
        spModel.adapter = adapter
        val idx = list.indexOfFirst { it.id == selectedId }.let { if (it >= 0) it else 0 }
        spModel.setSelection(idx, false)
        suppressSpinnerCallback = false

        spModel.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressSpinnerCallback) return
                val picked = currentModels.getOrNull(position) ?: return
                if (prefs.selectedUnifiedModelId != picked.id) {
                    prefs.selectedUnifiedModelId = picked.id
                    updateActiveRouteBanner(picked.id)
                    FloatingQuizService.refreshModelList()
                    val route = prefs.resolveRoute(picked.id)
                    if (route is SolveRoute.SelfHosted) {
                        val url = etServerUrl.text.toString()
                        val token = etApiToken.text.toString()
                        uiScope.launch(Dispatchers.IO) {
                            apiClient.warmupModel(url, token, route.serverModelId)
                        }
                    }
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    private fun saveInputs() {
        prefs.serverUrl = etServerUrl.text.toString()
        prefs.apiToken = etApiToken.text.toString()
        prefs.bridgeGroupId = etBridgeGroup.text.toString().ifBlank { BuildConfig.DEFAULT_BRIDGE_GROUP }
        prefs.bridgeMode = if (rbModeNew.isChecked) "new" else "append"
        prefs.allowTools = cbAllowTools.isChecked
        prefs.allowBgContinueOnTimeout = cbAllowBgContinueOnTimeout.isChecked
        prefs.showQuickDock = cbShowQuickDock.isChecked
        val parsedPages = etScrollMaxPages.text?.toString()?.trim()?.toIntOrNull()
        if (parsedPages != null && parsedPages >= 1) {
            prefs.scrollMaxPages = parsedPages
        } else {
            etScrollMaxPages.setText(prefs.scrollMaxPages.toString())
        }
        val pos = spModel.selectedItemPosition
        currentModels.getOrNull(pos)?.let { prefs.setActiveModelId(it.id) }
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

        val a11yOk = SnapQuizScrollService.isReady(this)
        tvScrollA11yStatus.text = if (a11yOk) {
            "自动滚屏手势（可选）：已开启 ✓"
        } else {
            "自动滚屏手势（可选）：未开启（支持手动连截）"
        }
        tvScrollA11yStatus.setTextColor(if (a11yOk) 0xFF4ADE80.toInt() else 0xFF94A3B8.toInt())
        btnGrantScrollA11y.text = if (a11yOk) "已开启" else "去开启"
        btnGrantScrollA11y.alpha = if (a11yOk) 0.55f else 1.0f
    }

    private fun showAccessibilityGuideDialog() {
        AlertDialog.Builder(this)
            .setTitle("开启自动滚屏手势（可选）")
            .setMessage(
                "开启「SnapQuiz 自动滚屏手势」后，点击「滚屏截全图」可自动平滑翻页并触底止停。\n\n" +
                    "隐私说明：该服务仅发送滑动手势，严格禁止读取任何屏幕文字、输入或密码。\n\n" +
                    "若 Android 13–15 提示「受限设置」，请先点「打开应用信息」→ 右上角 ⋮ → 允许受限设置，再前往无障碍开启。\n" +
                    "（不开启也可零权限使用手动连截打包功能）"
            )
            .setPositiveButton("前往无障碍设置") { _, _ ->
                try {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                } catch (_: Throwable) {
                    Toast.makeText(this, "无法直接打开无障碍设置，请从系统设置进入", Toast.LENGTH_SHORT).show()
                }
            }
            .setNeutralButton("打开应用信息") { _, _ ->
                try {
                    startActivity(
                        Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:$packageName")
                        )
                    )
                } catch (_: Throwable) {
                }
            }
            .setNegativeButton("暂不开启", null)
            .show()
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
        tvConnStatus.text = "正在测试连接并同步模型…"
        tvConnStatus.setTextColor(0xFF38BDF8.toInt())
        val route = prefs.resolveRoute(prefs.selectedUnifiedModelId)
        if (route is SolveRoute.CustomApi) {
            val custom = route.profile
            uiScope.launch {
                val res = withContext(Dispatchers.IO) {
                    directClient.testAndFetchModels(custom)
                }
                if (res.ok) {
                    if (res.models.isNotEmpty()) {
                        val keepMid = if (res.models.any { it.id == route.rawModelId }) {
                            route.rawModelId
                        } else {
                            res.defaultModel ?: res.models.first().id
                        }
                        val updated = custom.copy(models = res.models, selectedModelId = keepMid)
                        val list = prefs.getCustomProviders().map { if (it.id == custom.id) updated else it }
                        prefs.saveCustomProviders(list)
                        prefs.selectedUnifiedModelId = ProviderProfile.makeCustomUnifiedId(updated.id, keepMid)
                        refreshProviderUi()
                        FloatingQuizService.refreshModelList()
                    }
                    tvConnStatus.text = "✓ [${custom.name}] ${res.message}"
                    tvConnStatus.setTextColor(0xFF4ADE80.toInt())
                } else {
                    tvConnStatus.text = "✗ [${custom.name}] ${res.message}"
                    tvConnStatus.setTextColor(0xFFFCA5A5.toInt())
                }
            }
            return
        }

        val url = prefs.serverUrl
        val token = prefs.apiToken
        uiScope.launch {
            val res = withContext(Dispatchers.IO) {
                apiClient.testConnection(url, token)
            }
            if (res.ok) {
                if (res.models.isNotEmpty()) {
                    prefs.saveModels(res.models)
                    val curServerId = (prefs.resolveRoute() as? SolveRoute.SelfHosted)?.serverModelId ?: prefs.modelId
                    val target = if (res.models.any { it.id == curServerId }) {
                        curServerId
                    } else {
                        res.defaultModel ?: res.models.first().id
                    }
                    prefs.selectedUnifiedModelId = target
                    refreshProviderUi()
                    FloatingQuizService.refreshModelList()
                }
                tvConnStatus.text = "✓ ${res.message}"
                tvConnStatus.setTextColor(0xFF4ADE80.toInt())
            } else {
                tvConnStatus.text = "✗ ${res.message}"
                tvConnStatus.setTextColor(0xFFFCA5A5.toInt())
            }
        }
    }

    private fun runUpdateCheck(silent: Boolean) {
        if (!silent) {
            tvUpdateStatus.text = "正在检查更新…"
            tvUpdateStatus.setTextColor(0xFF38BDF8.toInt())
            btnCheckUpdate.isEnabled = false
        }
        val url = prefs.serverUrl
        val token = prefs.apiToken
        uiScope.launch {
            val res = withContext(Dispatchers.IO) {
                UpdateChecker.checkLatest(url, token)
            }
            btnCheckUpdate.isEnabled = true
            when (res) {
                is UpdateCheckResult.UpdateAvailable -> {
                    tvUpdateStatus.text = "发现新版本 v${res.info.versionName}（${res.info.sourceName}）"
                    tvUpdateStatus.setTextColor(0xFF4ADE80.toInt())
                    showUpdateDialog(res.info)
                }
                is UpdateCheckResult.UpToDate -> {
                    tvUpdateStatus.text = "已是最新版本 v${res.currentVersion}（来源: ${res.sourceName}）"
                    tvUpdateStatus.setTextColor(0xFF94A3B8.toInt())
                    if (!silent) {
                        Toast.makeText(this@MainActivity, "当前已是最新版本 v${res.currentVersion}", Toast.LENGTH_SHORT).show()
                    }
                }
                is UpdateCheckResult.Failed -> {
                    if (!silent) {
                        tvUpdateStatus.text = "检查更新失败: ${res.error.take(60)}"
                        tvUpdateStatus.setTextColor(0xFFFCA5A5.toInt())
                    }
                }
            }
        }
    }

    private fun showUpdateDialog(info: UpdateInfo) {
        if (isFinishing || isDestroyed) return
        val sizeText = if (info.sizeBytes > 0) {
            String.format(Locale.US, "%.2f MB", info.sizeBytes / (1024.0 * 1024.0))
        } else {
            "未知大小"
        }
        val msg = buildString {
            append("当前版本：v${BuildConfig.VERSION_NAME}\n")
            append("最新版本：v${info.versionName}（$sizeText）\n")
            append("更新来源：${info.sourceName}\n")
            if (info.releaseNotes.isNotBlank()) {
                append("\n更新内容：\n")
                append(info.releaseNotes.trim())
            }
        }

        AlertDialog.Builder(this)
            .setTitle("发现新版本 v${info.versionName}")
            .setMessage(msg)
            .setPositiveButton("立即下载更新") { _, _ ->
                startDownloadAndInstall(info)
            }
            .setNegativeButton("稍后", null)
            .show()
    }

    private fun startDownloadAndInstall(info: UpdateInfo) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(56, 36, 56, 24)
        }
        val tvProgress = TextView(this).apply {
            text = "正在连接下载…"
            textSize = 13.5f
        }
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = false
            max = 100
            progress = 0
        }
        container.addView(tvProgress)
        container.addView(bar)

        val dlg = AlertDialog.Builder(this)
            .setTitle("正在下载 v${info.versionName}")
            .setView(container)
            .setCancelable(false)
            .show()

        val token = prefs.apiToken
        uiScope.launch {
            try {
                val apkFile = withContext(Dispatchers.IO) {
                    UpdateChecker.downloadApk(this@MainActivity, info, token) { done, total ->
                        runOnUiThread {
                            if (total > 0) {
                                val pct = ((done * 100) / total).toInt().coerceIn(0, 100)
                                bar.isIndeterminate = false
                                bar.progress = pct
                                tvProgress.text = String.format(
                                    Locale.US,
                                    "已下载 %d%% (%.2f / %.2f MB)",
                                    pct,
                                    done / (1024.0 * 1024.0),
                                    total / (1024.0 * 1024.0)
                                )
                            } else {
                                bar.isIndeterminate = true
                                tvProgress.text = String.format(
                                    Locale.US,
                                    "已下载 %.2f MB…",
                                    done / (1024.0 * 1024.0)
                                )
                            }
                        }
                    }
                }
                dlg.dismiss()
                requestInstallApk(apkFile)
            } catch (e: Throwable) {
                dlg.dismiss()
                Toast.makeText(
                    this@MainActivity,
                    "下载更新失败: ${e.message ?: e.javaClass.simpleName}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun requestInstallApk(apkFile: File) {
        if (!packageManager.canRequestPackageInstalls()) {
            pendingInstallApk = apkFile
            Toast.makeText(this, "请先开启“允许安装未知应用”开关，开启后将自动继续安装", Toast.LENGTH_LONG).show()
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:$packageName")
            )
            installPermissionLauncher.launch(intent)
            return
        }
        launchApkInstaller(apkFile)
    }

    private fun launchApkInstaller(apkFile: File) {
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(intent)
    }
}
