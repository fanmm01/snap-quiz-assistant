package com.snapquiz.app

import android.app.AlertDialog
import android.os.Bundle
import android.text.InputType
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
    private lateinit var listContainer: LinearLayout
    private val directClient = DirectApiClient()
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_provider_manager)
        prefs = Prefs(this)
        listContainer = findViewById(R.id.providerListContainer)

        findViewById<View>(R.id.btnProvBack).setOnClickListener { finish() }
        findViewById<View>(R.id.btnAddProvider).setOnClickListener { showPresetPickerDialog() }

        renderProviders()
    }

    override fun onDestroy() {
        directClient.cancelCurrent()
        uiScope.cancel()
        super.onDestroy()
    }

    private fun renderProviders() {
        listContainer.removeAllViews()
        val activeId = prefs.activeProviderId
        val inflater = LayoutInflater.from(this)

        // 1. Built-in SnapQuiz Self-Hosted Server card
        val serverRow = inflater.inflate(R.layout.item_provider_profile, listContainer, false)
        val isServerActive = activeId == ProviderProfile.BUILTIN_SERVER_ID
        serverRow.findViewById<TextView>(R.id.tvProvName).text = "SnapQuiz 自建服务器（内置）"
        serverRow.findViewById<TextView>(R.id.tvProvMeta).text =
            "地址：${prefs.serverUrl}\n引擎：远端 agy acp / Codex · 支持 logai Bridge 归档"
        serverRow.findViewById<View>(R.id.tvProvActiveBadge).visibility = if (isServerActive) View.VISIBLE else View.GONE
        val btnUseServer = serverRow.findViewById<TextView>(R.id.btnProvUse)
        btnUseServer.visibility = if (isServerActive) View.GONE else View.VISIBLE
        btnUseServer.setOnClickListener {
            prefs.activeProviderId = ProviderProfile.BUILTIN_SERVER_ID
            renderProviders()
            Toast.makeText(this, "已切换为：SnapQuiz 自建服务器", Toast.LENGTH_SHORT).show()
        }
        serverRow.findViewById<View>(R.id.btnProvEdit).visibility = View.GONE
        serverRow.findViewById<View>(R.id.btnProvDelete).visibility = View.GONE
        listContainer.addView(serverRow)

        // 2. User-configured custom API providers
        val customs = prefs.getCustomProviders()
        for (p in customs) {
            val row = inflater.inflate(R.layout.item_provider_profile, listContainer, false)
            val isActive = activeId == p.id
            row.findViewById<TextView>(R.id.tvProvName).text = p.name
            val maskedKey = if (p.apiKey.length > 8) {
                p.apiKey.take(4) + "••••" + p.apiKey.takeLast(4)
            } else if (p.apiKey.isNotEmpty()) {
                "••••"
            } else {
                "未填写"
            }
            row.findViewById<TextView>(R.id.tvProvMeta).text =
                "${p.type.displayName} · Key: $maskedKey\nBase URL: ${p.baseUrl}\n已配置 ${p.models.size} 个模型（当前：${p.effectiveModelId()}）"
            row.findViewById<View>(R.id.tvProvActiveBadge).visibility = if (isActive) View.VISIBLE else View.GONE

            val btnUse = row.findViewById<TextView>(R.id.btnProvUse)
            btnUse.visibility = if (isActive) View.GONE else View.VISIBLE
            btnUse.setOnClickListener {
                prefs.activeProviderId = p.id
                renderProviders()
                Toast.makeText(this, "已切换为：${p.name}", Toast.LENGTH_SHORT).show()
            }
            row.findViewById<View>(R.id.btnProvEdit).setOnClickListener {
                showEditProviderDialog(existing = p, preset = null)
            }
            row.findViewById<View>(R.id.btnProvDelete).setOnClickListener {
                AlertDialog.Builder(this)
                    .setTitle("删除配置「${p.name}」？")
                    .setMessage("删除后无法恢复，如当前正在使用将自动切回 SnapQuiz 自建服务器。")
                    .setPositiveButton("删除") { _, _ ->
                        val remaining = prefs.getCustomProviders().filterNot { it.id == p.id }
                        prefs.saveCustomProviders(remaining)
                        if (prefs.activeProviderId == p.id) {
                            prefs.activeProviderId = ProviderProfile.BUILTIN_SERVER_ID
                        }
                        renderProviders()
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
            listContainer.addView(row)
        }
    }

    private fun showPresetPickerDialog() {
        val titles = ProviderProfile.PRESETS.map { "${it.title}（${it.type.displayName}）" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("选择自定义 API 模板")
            .setItems(titles) { _, which ->
                showEditProviderDialog(existing = null, preset = ProviderProfile.PRESETS[which])
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showEditProviderDialog(existing: ProviderProfile?, preset: ProviderPreset?) {
        val density = resources.displayMetrics.density
        val pad = (16 * density).toInt()
        val scroll = ScrollView(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (10 * density).toInt(), pad, pad)
        }
        scroll.addView(box)

        fun addLabel(txt: String) {
            box.addView(TextView(this).apply {
                text = txt
                textSize = 12f
                setTextColor(0xFF94A3B8.toInt())
                setPadding(0, (8 * density).toInt(), 0, (4 * density).toInt())
            })
        }

        val etName = EditText(this).apply {
            hint = "如 OpenRouter / DeepSeek / 我的中转站"
            setText(existing?.name ?: preset?.title.orEmpty())
            setSingleLine(true)
        }
        val types = listOf(ProviderType.OPENAI_COMPAT, ProviderType.GEMINI_NATIVE, ProviderType.ANTHROPIC_NATIVE)
        val spType = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@ProviderManagerActivity,
                android.R.layout.simple_spinner_dropdown_item,
                types.map { it.displayName }
            )
            val initType = existing?.type ?: preset?.type ?: ProviderType.OPENAI_COMPAT
            setSelection(types.indexOf(initType).coerceAtLeast(0))
        }
        val etBaseUrl = EditText(this).apply {
            hint = "https://api.openai.com/v1"
            setText(existing?.baseUrl ?: preset?.baseUrl.orEmpty())
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
        }
        val etApiKey = EditText(this).apply {
            hint = "输入 API Key (sk-... / AIza...)"
            setText(existing?.apiKey.orEmpty())
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            setSingleLine(true)
        }
        val etModels = EditText(this).apply {
            hint = "多个模型用英文逗号分隔，如 gpt-4o,gpt-4o-mini"
            val initCsv = existing?.models?.joinToString(",") { it.id } ?: preset?.defaultModelsCsv.orEmpty()
            setText(initCsv)
            minLines = 2
            maxLines = 4
        }
        val tvTestStatus = TextView(this).apply {
            text = "点击下方「测试连接并拉取模型」可自动填充模型列表"
            textSize = 12f
            setTextColor(0xFF94A3B8.toInt())
            setPadding(0, (6 * density).toInt(), 0, (6 * density).toInt())
        }
        val btnTestFetch = Button(this).apply {
            text = "测试连接 / 自动拉取模型"
            isAllCaps = false
        }

        addLabel("配置名称")
        box.addView(etName)
        addLabel("接口协议")
        box.addView(spType)
        addLabel("Base URL")
        box.addView(etBaseUrl)
        addLabel("API Key")
        box.addView(etApiKey)
        addLabel("可用视觉模型列表（逗号分隔）")
        box.addView(etModels)
        box.addView(tvTestStatus)
        box.addView(btnTestFetch)

        var fetchedModels: List<ModelOption>? = null

        btnTestFetch.setOnClickListener {
            val probeProfile = ProviderProfile.newCustom(
                name = etName.text.toString(),
                type = types[spType.selectedItemPosition],
                baseUrl = etBaseUrl.text.toString(),
                apiKey = etApiKey.text.toString(),
                models = ProviderProfile.parseModelsCsv(etModels.text.toString())
            )
            tvTestStatus.text = "正在测试连接…"
            tvTestStatus.setTextColor(0xFF38BDF8.toInt())
            btnTestFetch.isEnabled = false

            uiScope.launch {
                val res = withContext(Dispatchers.IO) {
                    directClient.testAndFetchModels(probeProfile)
                }
                btnTestFetch.isEnabled = true
                if (res.ok) {
                    tvTestStatus.text = "✓ ${res.message}"
                    tvTestStatus.setTextColor(0xFF4ADE80.toInt())
                    if (res.models.isNotEmpty()) {
                        fetchedModels = res.models
                        etModels.setText(res.models.take(30).joinToString(",") { it.id })
                    }
                } else {
                    tvTestStatus.text = "✗ ${res.message}"
                    tvTestStatus.setTextColor(0xFFFCA5A5.toInt())
                }
            }
        }

        AlertDialog.Builder(this)
            .setTitle(if (existing == null) "添加自定义 API" else "编辑「${existing.name}」")
            .setView(scroll)
            .setPositiveButton("保存并启用") { _, _ ->
                val baseUrl = etBaseUrl.text.toString().trim().trimEnd('/')
                val apiKey = etApiKey.text.toString().trim()
                if (!baseUrl.startsWith("http")) {
                    Toast.makeText(this, "保存失败：Base URL 必须以 http:// 或 https:// 开头", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                if (apiKey.isEmpty()) {
                    Toast.makeText(this, "保存失败：API Key 不能为空", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                val parsedModels = ProviderProfile.parseModelsCsv(etModels.text.toString())
                val finalModels = if (fetchedModels != null && parsedModels.isEmpty()) {
                    fetchedModels!!
                } else {
                    parsedModels.ifEmpty { ProviderProfile.parseModelsCsv("gpt-4o") }
                }
                val chosenType = types[spType.selectedItemPosition]
                val list = prefs.getCustomProviders().toMutableList()
                val saved = if (existing != null) {
                    val keepSel = if (finalModels.any { it.id == existing.selectedModelId }) {
                        existing.selectedModelId
                    } else {
                        finalModels.first().id
                    }
                    existing.copy(
                        name = etName.text.toString().trim().ifBlank { chosenType.displayName },
                        type = chosenType,
                        baseUrl = baseUrl,
                        apiKey = apiKey,
                        models = finalModels,
                        selectedModelId = keepSel
                    ).also { updated ->
                        val idx = list.indexOfFirst { it.id == existing.id }
                        if (idx >= 0) list[idx] = updated else list.add(updated)
                    }
                } else {
                    ProviderProfile.newCustom(
                        name = etName.text.toString(),
                        type = chosenType,
                        baseUrl = baseUrl,
                        apiKey = apiKey,
                        models = finalModels
                    ).also { list.add(it) }
                }

                prefs.saveCustomProviders(list)
                prefs.activeProviderId = saved.id
                renderProviders()
                Toast.makeText(this, "已保存并切换至：${saved.name}", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }
}
