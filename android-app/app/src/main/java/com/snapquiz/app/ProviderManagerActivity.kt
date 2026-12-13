package com.snapquiz.app

import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ProviderManagerActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs
    private lateinit var svMain: ScrollView
    private lateinit var presetChipRow: LinearLayout
    private lateinit var cardEditor: View
    private lateinit var tvEditorTitle: TextView
    private lateinit var etEditName: EditText
    private lateinit var spEditType: Spinner
    private lateinit var etEditBaseUrl: EditText
    private lateinit var etEditApiKey: EditText
    private lateinit var etEditModels: EditText
    private lateinit var btnEditTest: TextView
    private lateinit var tvEditTestStatus: TextView
    private lateinit var listContainer: LinearLayout

    private val directClient = DirectApiClient()
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val providerTypes = listOf(
        ProviderType.OPENAI_COMPAT,
        ProviderType.GEMINI_NATIVE,
        ProviderType.ANTHROPIC_NATIVE
    )

    private var editingProfileId: String? = null
    private var fetchedModels: List<ModelOption>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_provider_manager)
        prefs = Prefs(this)

        svMain = findViewById(R.id.svProviderMain)
        presetChipRow = findViewById(R.id.presetChipRow)
        cardEditor = findViewById(R.id.cardEditor)
        tvEditorTitle = findViewById(R.id.tvEditorTitle)
        etEditName = findViewById(R.id.etEditName)
        spEditType = findViewById(R.id.spEditType)
        etEditBaseUrl = findViewById(R.id.etEditBaseUrl)
        etEditApiKey = findViewById(R.id.etEditApiKey)
        etEditModels = findViewById(R.id.etEditModels)
        btnEditTest = findViewById(R.id.btnEditTest)
        tvEditTestStatus = findViewById(R.id.tvEditTestStatus)
        listContainer = findViewById(R.id.providerListContainer)

        setupProtocolSpinner()
        setupPresetChips()

        findViewById<View>(R.id.btnProvBack).setOnClickListener { finish() }
        findViewById<View>(R.id.btnAddProvider).setOnClickListener {
            openEditor(existing = null, preset = ProviderProfile.PRESETS.last())
        }
        findViewById<View>(R.id.btnCloseEditor).setOnClickListener {
            cardEditor.visibility = View.GONE
            editingProfileId = null
        }
        findViewById<View>(R.id.btnPasteApiKey).setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clipText = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
            if (clipText.isEmpty()) {
                Toast.makeText(this, "剪贴板为空", Toast.LENGTH_SHORT).show()
            } else {
                etEditApiKey.setText(clipText)
                etEditApiKey.setSelection(clipText.length)
                Toast.makeText(this, "已粘贴 API Key", Toast.LENGTH_SHORT).show()
            }
        }
        btnEditTest.setOnClickListener { runEditorConnectionTest() }
        findViewById<Button>(R.id.btnEditSave).setOnClickListener { saveEditorForm(selectImmediately = false) }
        findViewById<Button>(R.id.btnEditSaveAndUse).setOnClickListener { saveEditorForm(selectImmediately = true) }

        renderProviders()

        // Auto-open the inline API Key form if caller asked to add OR no custom providers exist yet
        val forceOpenAdd = intent?.getBooleanExtra(EXTRA_OPEN_ADD, false) == true
        if (forceOpenAdd || prefs.getCustomProviders().isEmpty()) {
            openEditor(existing = null, preset = ProviderProfile.PRESETS.first())
        }
    }

    override fun onDestroy() {
        directClient.cancelCurrent()
        uiScope.cancel()
        super.onDestroy()
    }

    private fun setupProtocolSpinner() {
        val adapter = object : ArrayAdapter<String>(
            this,
            android.R.layout.simple_spinner_item,
            providerTypes.map { it.displayName }
        ) {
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
                v.setPadding(28, 22, 28, 22)
                v.textSize = 13.5f
                return v
            }
        }
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spEditType.adapter = adapter
    }

    private fun setupPresetChips() {
        presetChipRow.removeAllViews()
        val density = resources.displayMetrics.density
        for (preset in ProviderProfile.PRESETS) {
            val chip = TextView(this).apply {
                text = "+ ${preset.shortChip}"
                setTextColor(0xFFE0F2FE.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setBackgroundResource(R.drawable.bg_pill_model_item)
                val hPad = (11 * density).toInt()
                val vPad = (7 * density).toInt()
                setPadding(hPad, vPad, hPad, vPad)
                setOnClickListener { openEditor(existing = null, preset = preset) }
            }
            presetChipRow.addView(
                chip,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = (6 * density).toInt() }
            )
        }
    }

    private fun openEditor(existing: ProviderProfile?, preset: ProviderPreset?) {
        editingProfileId = existing?.id
        fetchedModels = null
        cardEditor.visibility = View.VISIBLE
        tvEditorTitle.text = if (existing != null) {
            "✏️ 编辑「${existing.name}」"
        } else {
            "🔑 添加自定义 API（${preset?.shortChip ?: "自定义"}）"
        }

        etEditName.setText(existing?.name ?: preset?.title.orEmpty())
        val initType = existing?.type ?: preset?.type ?: ProviderType.OPENAI_COMPAT
        spEditType.setSelection(providerTypes.indexOf(initType).coerceAtLeast(0))
        etEditBaseUrl.setText(existing?.baseUrl ?: preset?.baseUrl.orEmpty())
        etEditApiKey.setText(existing?.apiKey.orEmpty())
        val initModelsCsv = existing?.models?.joinToString(",") { it.id } ?: preset?.defaultModelsCsv.orEmpty()
        etEditModels.setText(initModelsCsv)
        tvEditTestStatus.text = "填入 API Key 后可点左侧测连并自动拉取模型"
        tvEditTestStatus.setTextColor(0xFF94A3B8.toInt())

        svMain.post {
            svMain.smoothScrollTo(0, cardEditor.top)
            if (existing == null) {
                etEditApiKey.requestFocus()
            }
        }
    }

    private fun runEditorConnectionTest() {
        val baseUrl = etEditBaseUrl.text.toString().trim().trimEnd('/')
        val apiKey = etEditApiKey.text.toString().trim()
        if (!baseUrl.startsWith("http")) {
            tvEditTestStatus.text = "✗ Base URL 需以 http:// 或 https:// 开头"
            tvEditTestStatus.setTextColor(0xFFFCA5A5.toInt())
            return
        }
        if (apiKey.isEmpty()) {
            tvEditTestStatus.text = "✗ 请先填写 API Key"
            tvEditTestStatus.setTextColor(0xFFFCA5A5.toInt())
            etEditApiKey.requestFocus()
            return
        }

        val probeProfile = ProviderProfile.newCustom(
            name = etEditName.text.toString(),
            type = providerTypes[spEditType.selectedItemPosition],
            baseUrl = baseUrl,
            apiKey = apiKey,
            models = ProviderProfile.parseModelsCsv(etEditModels.text.toString())
        )
        tvEditTestStatus.text = "正在测试连接…"
        tvEditTestStatus.setTextColor(0xFF38BDF8.toInt())
        btnEditTest.isEnabled = false

        uiScope.launch {
            val res = withContext(Dispatchers.IO) {
                directClient.testAndFetchModels(probeProfile)
            }
            btnEditTest.isEnabled = true
            if (res.ok) {
                tvEditTestStatus.text = "✓ ${res.message}"
                tvEditTestStatus.setTextColor(0xFF4ADE80.toInt())
                if (res.models.isNotEmpty()) {
                    fetchedModels = res.models
                    etEditModels.setText(res.models.take(30).joinToString(",") { it.id })
                }
            } else {
                tvEditTestStatus.text = "✗ ${res.message}"
                tvEditTestStatus.setTextColor(0xFFFCA5A5.toInt())
            }
        }
    }

    private fun saveEditorForm(selectImmediately: Boolean) {
        val baseUrl = etEditBaseUrl.text.toString().trim().trimEnd('/')
        val apiKey = etEditApiKey.text.toString().trim()
        if (!baseUrl.startsWith("http")) {
            Toast.makeText(this, "保存失败：Base URL 必须以 http:// 或 https:// 开头", Toast.LENGTH_LONG).show()
            return
        }
        if (apiKey.isEmpty()) {
            Toast.makeText(this, "保存失败：API Key 不能为空", Toast.LENGTH_LONG).show()
            etEditApiKey.requestFocus()
            return
        }
        val parsedModels = ProviderProfile.parseModelsCsv(etEditModels.text.toString())
        val finalModels = if (fetchedModels != null && parsedModels.isEmpty()) {
            fetchedModels!!
        } else {
            parsedModels.ifEmpty { ProviderProfile.parseModelsCsv("gpt-4o") }
        }
        val chosenType = providerTypes[spEditType.selectedItemPosition]
        val list = prefs.getCustomProviders().toMutableList()
        val existing = editingProfileId?.let { eid -> list.firstOrNull { it.id == eid } }

        val saved = if (existing != null) {
            val keepSel = if (finalModels.any { it.id == existing.selectedModelId }) {
                existing.selectedModelId
            } else {
                finalModels.first().id
            }
            existing.copy(
                name = etEditName.text.toString().trim().ifBlank { chosenType.displayName },
                type = chosenType,
                baseUrl = baseUrl,
                apiKey = apiKey,
                models = finalModels,
                selectedModelId = keepSel,
                enabled = true
            ).also { updated ->
                val idx = list.indexOfFirst { it.id == existing.id }
                if (idx >= 0) list[idx] = updated else list.add(updated)
            }
        } else {
            ProviderProfile.newCustom(
                name = etEditName.text.toString(),
                type = chosenType,
                baseUrl = baseUrl,
                apiKey = apiKey,
                models = finalModels,
                enabled = true
            ).also { list.add(it) }
        }

        prefs.saveCustomProviders(list)
        if (selectImmediately) {
            prefs.selectedUnifiedModelId = ProviderProfile.makeCustomUnifiedId(saved.id, saved.effectiveModelId())
        }
        FloatingQuizService.refreshModelList()

        editingProfileId = null
        cardEditor.visibility = View.GONE
        renderProviders()
        val msg = if (selectImmediately) {
            "已保存「${saved.name}」并切换为当前答题模型（仍与自建服务器共存）"
        } else {
            "已保存「${saved.name}」并纳入统一模型列表（共 ${saved.models.size} 个模型）"
        }
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    private fun renderProviders() {
        listContainer.removeAllViews()
        val inflater = LayoutInflater.from(this)
        val currentRoute = prefs.resolveRoute()
        val serverModels = prefs.getModels()

        // 1. Built-in SnapQuiz Self-Hosted Server card (always coexists!)
        val serverRow = inflater.inflate(R.layout.item_provider_profile, listContainer, false)
        val isUsingServer = currentRoute is SolveRoute.SelfHosted
        val geminiCnt = serverModels.count { AutoFallbackPlanner.classifyFamily(it.id) == ProviderFamily.GEMINI }
        val codexCnt = serverModels.count { AutoFallbackPlanner.classifyFamily(it.id) == ProviderFamily.CODEX }
        val claudeCnt = serverModels.count { AutoFallbackPlanner.classifyFamily(it.id) == ProviderFamily.CLAUDE }
        serverRow.findViewById<TextView>(R.id.tvProvName).text = "SnapQuiz 自建服务器（内置共存）"
        serverRow.findViewById<TextView>(R.id.tvProvMeta).text =
            "地址：${prefs.serverUrl}\n已同步模型：Gemini($geminiCnt) · Codex($codexCnt) · Claude($claudeCnt) · 支持 logai Bridge"
        val badgeServer = serverRow.findViewById<TextView>(R.id.tvProvActiveBadge)
        badgeServer.text = if (isUsingServer) "当前选用 · 共存中" else "已纳入列表 ✓"
        badgeServer.setBackgroundResource(if (isUsingServer) R.drawable.bg_btn_next else R.drawable.bg_pill_model_active)
        serverRow.findViewById<View>(R.id.boxProvActions).visibility = View.GONE
        listContainer.addView(serverRow)

        // 2. User-configured custom API providers
        val customs = prefs.getCustomProviders()
        if (customs.isEmpty()) {
            val emptyHint = TextView(this).apply {
                text = "暂未添加自定义 API Key。点击上方任意模板或「+ 新建 API」填写后，将直接并入主页与悬浮窗的模型列表。"
                setTextColor(0xFF94A3B8.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                val pad = (12 * resources.displayMetrics.density).toInt()
                setPadding(pad, pad, pad, pad)
            }
            listContainer.addView(emptyHint)
            return
        }

        for (p in customs) {
            val row = inflater.inflate(R.layout.item_provider_profile, listContainer, false)
            val isCurrent = (currentRoute as? SolveRoute.CustomApi)?.profile?.id == p.id
            row.findViewById<TextView>(R.id.tvProvName).text = "🔌 ${p.name}"
            val maskedKey = when {
                p.apiKey.length > 8 -> p.apiKey.take(4) + "••••" + p.apiKey.takeLast(4)
                p.apiKey.isNotEmpty() -> "••••"
                else -> "未填写"
            }
            row.findViewById<TextView>(R.id.tvProvMeta).text =
                "${p.type.displayName} · Key: $maskedKey\nBase URL: ${p.baseUrl}\n已配置 ${p.models.size} 个模型（默认：${p.effectiveModelId()}）"

            val badge = row.findViewById<TextView>(R.id.tvProvActiveBadge)
            when {
                !p.enabled -> {
                    badge.text = "已停用"
                    badge.setBackgroundResource(R.drawable.bg_pill_model_item)
                }
                isCurrent -> {
                    badge.text = "当前选用 · 共存中"
                    badge.setBackgroundResource(R.drawable.bg_btn_next)
                }
                else -> {
                    badge.text = "已纳入列表 ✓"
                    badge.setBackgroundResource(R.drawable.bg_pill_model_active)
                }
            }

            val btnToggle = row.findViewById<TextView>(R.id.btnProvToggleEnabled)
            btnToggle.text = if (p.enabled) "✓ 已纳入" else "启用"
            btnToggle.setBackgroundResource(if (p.enabled) R.drawable.bg_pill_model_active else R.drawable.bg_pill_model_item)
            btnToggle.setOnClickListener {
                val updatedList = prefs.getCustomProviders().map {
                    if (it.id == p.id) it.copy(enabled = !p.enabled) else it
                }
                prefs.saveCustomProviders(updatedList)
                FloatingQuizService.refreshModelList()
                renderProviders()
            }

            val btnUse = row.findViewById<TextView>(R.id.btnProvUse)
            btnUse.visibility = if (p.enabled && !isCurrent) View.VISIBLE else View.GONE
            btnUse.setOnClickListener {
                prefs.selectedUnifiedModelId = ProviderProfile.makeCustomUnifiedId(p.id, p.effectiveModelId())
                FloatingQuizService.refreshModelList()
                renderProviders()
                Toast.makeText(this, "已设为当前模型：${p.name} · ${p.effectiveModelId()}", Toast.LENGTH_SHORT).show()
            }

            row.findViewById<View>(R.id.btnProvEdit).setOnClickListener {
                openEditor(existing = p, preset = null)
            }
            row.findViewById<View>(R.id.btnProvDelete).setOnClickListener {
                AlertDialog.Builder(this)
                    .setTitle("删除配置「${p.name}」？")
                    .setMessage("删除后该提供商的模型将从统一模型列表中移除。")
                    .setPositiveButton("删除") { _, _ ->
                        val remaining = prefs.getCustomProviders().filterNot { it.id == p.id }
                        prefs.saveCustomProviders(remaining)
                        FloatingQuizService.refreshModelList()
                        renderProviders()
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
            listContainer.addView(row)
        }
    }

    companion object {
        const val EXTRA_OPEN_ADD = "extra_open_add"
    }
}
