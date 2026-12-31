package com.sixgod.localai.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sixgod.localai.R
import com.sixgod.localai.core.RustCore
import com.sixgod.localai.data.AppSettings
import com.sixgod.localai.data.McpServerConfig
import com.sixgod.localai.data.ServerNode
import com.sixgod.localai.data.StorageRepository
import com.sixgod.localai.network.McpClient
import com.sixgod.localai.network.OpenAiClient
import com.sixgod.localai.network.OpenWebUiClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

object NodeSettingsDialog {

    fun show(
        context: Context,
        scope: CoroutineScope,
        client: OpenAiClient,
        openWebUiClient: OpenWebUiClient,
        mcpClient: McpClient,
        repo: StorageRepository,
        nodes: MutableList<ServerNode>,
        mcpServers: MutableList<McpServerConfig>,
        settings: AppSettings,
        onChanged: () -> Unit
    ) {
        val dialog = BottomSheetDialog(context)
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_settings, null)
        dialog.setContentView(view)
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true

        val tvRustBadge: TextView = view.findViewById(R.id.tvRustEngineBadge)
        tvRustBadge.text = if (RustCore.isNativeLoaded) {
            "🦀 Rust 原生引擎已激活 · ${RustCore.engineVersion()} (JNI 音频 DSP / 流式解析 / 极速搜索)"
        } else {
            "⚡ 核心引擎 · ${RustCore.engineVersion()}"
        }

        val nodesContainer: LinearLayout = view.findViewById(R.id.nodesContainer)
        val mcpContainer: LinearLayout = view.findViewById(R.id.mcpContainer)
        val btnSettingsGuide: TextView = view.findViewById(R.id.btnSettingsGuide)
        val btnAddNode: TextView = view.findViewById(R.id.btnAddNode)
        val btnAddMcp: TextView = view.findViewById(R.id.btnAddMcp)
        btnSettingsGuide.setOnClickListener { GuideSheet.show(context, onOpenSettings = null) }

        val btnImportJson: MaterialButton = view.findViewById(R.id.btnImportJson)
        val btnExportJson: MaterialButton = view.findViewById(R.id.btnExportJson)

        val etSystemPrompt: EditText = view.findViewById(R.id.etSystemPrompt)
        val etTemperature: EditText = view.findViewById(R.id.etTemperature)
        val etMaxTokens: EditText = view.findViewById(R.id.etMaxTokens)
        val etContextTurns: EditText = view.findViewById(R.id.etContextTurns)
        val btnSaveSettings: MaterialButton = view.findViewById(R.id.btnSaveSettings)

        val presetDefault: TextView = view.findViewById(R.id.presetDefault)
        val presetDirect: TextView = view.findViewById(R.id.presetDirect)
        val presetSre: TextView = view.findViewById(R.id.presetSre)

        etSystemPrompt.setText(settings.systemPrompt)
        etTemperature.setText(settings.temperature.toString())
        etMaxTokens.setText(settings.maxTokens.toString())
        etContextTurns.setText(settings.contextTurns.toString())

        presetDefault.setOnClickListener { etSystemPrompt.setText("") }
        presetDirect.setOnClickListener {
            etSystemPrompt.setText("请用简洁、直接、自然的中文回答，不要说教，直击重点。")
        }
        presetSre.setOnClickListener {
            etSystemPrompt.setText("你是资深 Linux / 网络 / HomeLab SRE 运维专家。若已启用 MCP 工具，优先调用工具核查真实状态再给出结论，中文回复。")
        }

        val dp = context.resources.displayMetrics.density

        fun makeActionPill(label: String, colorHex: String, onClick: () -> Unit): TextView = TextView(context).apply {
            text = label
            setTextColor(Color.parseColor(colorHex))
            textSize = 12f
            setBackgroundResource(R.drawable.bg_pill)
            setPadding((10 * dp).toInt(), (5 * dp).toInt(), (10 * dp).toInt(), (5 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = (8 * dp).toInt() }
            setOnClickListener { onClick() }
        }

        suspend fun syncSingleNode(index: Int, node: ServerNode): String? {
            return if (node.isOpenWebUi) {
                val res = openWebUiClient.fetchModels(node)
                if (res.error != null) return res.error
                nodes[index] = node.copy(
                    models = res.models,
                    modelToolIds = res.toolIdsByModel,
                    apiKey = res.refreshedToken ?: node.apiKey,
                    lastLatencyMs = res.latencyMs
                )
                repo.saveNodes(nodes)
                null
            } else {
                val res = client.fetchModels(node)
                if (res.error != null) return res.error
                nodes[index] = node.copy(models = res.models, lastLatencyMs = res.latencyMs)
                repo.saveNodes(nodes)
                null
            }
        }

        fun renderNodes() {
            nodesContainer.removeAllViews()
            if (nodes.isEmpty()) {
                val empty = TextView(context).apply {
                    text = "暂无节点。点击右上角「+ 添加节点」填入 Ollama / LM Studio / OpenAI /v1，或切换「Open WebUI 后端模式」直连服务端 MCP 与云端历史。"
                    setTextColor(Color.parseColor("#94A3B8"))
                    textSize = 12.5f
                    setPadding(0, (8 * dp).toInt(), 0, (10 * dp).toInt())
                }
                nodesContainer.addView(empty)
                return
            }

            nodes.forEachIndexed { index, node ->
                val card = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundResource(R.drawable.bg_card)
                    setPadding((12 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt(), (10 * dp).toInt())
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = (8 * dp).toInt() }
                }
                val lat = if (node.lastLatencyMs > 0) " · ${node.lastLatencyMs}ms" else ""
                val badge = if (node.isOpenWebUi) {
                    val toolCount = node.modelToolIds.values.flatten().distinct().size
                    " [Open WebUI${if (toolCount > 0) " · ${toolCount}服务端MCP" else ""}]"
                } else ""
                card.addView(TextView(context).apply {
                    text = "${node.name}$badge (${node.models.size} 模型$lat)"
                    setTextColor(Color.parseColor(if (node.isOpenWebUi) "#38BDF8" else "#F1F5F9"))
                    textSize = 14f
                })
                card.addView(TextView(context).apply {
                    text = node.baseUrl
                    setTextColor(Color.parseColor("#94A3B8"))
                    textSize = 11.5f
                })
                val actionRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = (8 * dp).toInt() }
                }
                actionRow.addView(makeActionPill("测速拉取", "#34D399") {
                    Toast.makeText(context, "正在连接 ${node.name}…", Toast.LENGTH_SHORT).show()
                    scope.launch {
                        val err = syncSingleNode(index, node)
                        if (err != null) {
                            Toast.makeText(context, "失败: $err", Toast.LENGTH_LONG).show()
                        } else {
                            val updated = nodes[index]
                            renderNodes()
                            onChanged()
                            Toast.makeText(context, "已同步 ${updated.models.size} 个模型 (${updated.lastLatencyMs}ms)", Toast.LENGTH_SHORT).show()
                        }
                    }
                })
                actionRow.addView(makeActionPill("编辑", "#38BDF8") {
                    showEditNodeDialog(context, node) { updated ->
                        nodes[index] = updated
                        repo.saveNodes(nodes)
                        renderNodes()
                        onChanged()
                    }
                })
                actionRow.addView(makeActionPill("删除", "#FB7185") {
                    nodes.removeAt(index)
                    repo.saveNodes(nodes)
                    renderNodes()
                    onChanged()
                })
                card.addView(actionRow)
                nodesContainer.addView(card)
            }
        }

        fun renderMcpServers() {
            mcpContainer.removeAllViews()
            if (mcpServers.isEmpty()) {
                val empty = TextView(context).apply {
                    text = "可选功能：添加任意 Streamable HTTP MCP 服务（或直接使用「Open WebUI 模式」节点自动继承服务端内网 MCP）。"
                    setTextColor(Color.parseColor("#94A3B8"))
                    textSize = 12f
                    setPadding(0, (6 * dp).toInt(), 0, (6 * dp).toInt())
                }
                mcpContainer.addView(empty)
                return
            }

            mcpServers.forEachIndexed { index, srv ->
                val card = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundResource(R.drawable.bg_card)
                    setPadding((12 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt(), (10 * dp).toInt())
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = (8 * dp).toInt() }
                }
                val modeTag = if (srv.requireApproval) "🔒 执行需确认" else "⚡ 自动执行"
                val enTag = if (srv.enabled) "已启用" else "已停用"
                card.addView(TextView(context).apply {
                    text = "${srv.name} · ${srv.cachedTools.size} 工具 · $modeTag ($enTag)"
                    setTextColor(Color.parseColor(if (srv.enabled) "#C084FC" else "#64748B"))
                    textSize = 13.5f
                })
                card.addView(TextView(context).apply {
                    text = srv.url
                    setTextColor(Color.parseColor("#94A3B8"))
                    textSize = 11.5f
                })
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = (8 * dp).toInt() }
                }
                row.addView(makeActionPill("探测工具", "#34D399") {
                    Toast.makeText(context, "正在连接 MCP ${srv.name}…", Toast.LENGTH_SHORT).show()
                    scope.launch {
                        val res = mcpClient.discoverTools(srv)
                        if (res.error != null) {
                            Toast.makeText(context, "MCP 连接失败: ${res.error}", Toast.LENGTH_LONG).show()
                        } else {
                            mcpServers[index] = srv.copy(cachedTools = res.tools.map { it.originalName })
                            repo.saveMcpServers(mcpServers)
                            renderMcpServers()
                            onChanged()
                            Toast.makeText(context, "发现 ${res.tools.size} 个 MCP 工具 (${res.latencyMs}ms)", Toast.LENGTH_SHORT).show()
                        }
                    }
                })
                row.addView(makeActionPill("编辑", "#38BDF8") {
                    showEditMcpDialog(context, srv) { updated ->
                        mcpServers[index] = updated
                        repo.saveMcpServers(mcpServers)
                        renderMcpServers()
                        onChanged()
                    }
                })
                row.addView(makeActionPill("删除", "#FB7185") {
                    mcpServers.removeAt(index)
                    repo.saveMcpServers(mcpServers)
                    renderMcpServers()
                    onChanged()
                })
                card.addView(row)
                mcpContainer.addView(card)
            }
        }

        renderNodes()
        renderMcpServers()

        btnAddNode.setOnClickListener {
            showEditNodeDialog(context, null) { created ->
                nodes.add(created)
                repo.saveNodes(nodes)
                renderNodes()
                onChanged()
                scope.launch {
                    val idx = nodes.indexOfFirst { it.id == created.id }
                    if (idx >= 0) {
                        val err = syncSingleNode(idx, nodes[idx])
                        if (err == null) {
                            renderNodes()
                            onChanged()
                            Toast.makeText(context, "已自动拉取 ${nodes[idx].models.size} 个模型", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(context, "节点已保存，拉取失败: $err", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
        }

        btnAddMcp.setOnClickListener {
            showEditMcpDialog(context, null) { created ->
                mcpServers.add(created)
                repo.saveMcpServers(mcpServers)
                renderMcpServers()
                onChanged()
                scope.launch {
                    val res = mcpClient.discoverTools(created)
                    val idx = mcpServers.indexOfFirst { it.id == created.id }
                    if (idx >= 0 && res.error == null) {
                        mcpServers[idx] = mcpServers[idx].copy(cachedTools = res.tools.map { it.originalName })
                        repo.saveMcpServers(mcpServers)
                        renderMcpServers()
                        onChanged()
                        Toast.makeText(context, "MCP 已就绪：发现 ${res.tools.size} 个工具", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        btnExportJson.setOnClickListener {
            val json = repo.exportNodesJson(nodes)
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("local_ai_nodes", json))
            Toast.makeText(context, "已复制节点 JSON（含密钥，请勿外传）", Toast.LENGTH_SHORT).show()
        }

        btnImportJson.setOnClickListener {
            val input = EditText(context).apply {
                hint = "粘贴节点 JSON 数组"
                minLines = 5
                setTextColor(Color.WHITE)
                setHintTextColor(Color.parseColor("#64748B"))
                textSize = 12.5f
            }
            MaterialAlertDialogBuilder(context)
                .setTitle("导入节点 JSON")
                .setView(input)
                .setPositiveButton("导入") { _, _ ->
                    try {
                        val parsed = repo.importNodesJson(input.text.toString())
                        if (parsed.isEmpty()) {
                            Toast.makeText(context, "未解析到有效节点", Toast.LENGTH_SHORT).show()
                        } else {
                            nodes.clear()
                            nodes.addAll(parsed)
                            renderNodes()
                            onChanged()
                            Toast.makeText(context, "已导入 ${parsed.size} 个节点", Toast.LENGTH_SHORT).show()
                        }
                    } catch (e: Exception) {
                        Toast.makeText(context, "JSON 格式错误: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
                .setNegativeButton("取消", null)
                .show()
        }

        btnSaveSettings.setOnClickListener {
            settings.systemPrompt = etSystemPrompt.text.toString().trim()
            settings.temperature = etTemperature.text.toString().toDoubleOrNull()?.coerceIn(0.0, 2.0) ?: 0.7
            settings.maxTokens = etMaxTokens.text.toString().toIntOrNull()?.coerceIn(64, 32768) ?: 4096
            settings.contextTurns = etContextTurns.text.toString().toIntOrNull()?.coerceIn(1, 50) ?: 12
            repo.saveSettings(settings)
            onChanged()
            Toast.makeText(context, "参数已保存", Toast.LENGTH_SHORT).show()
            dialog.dismiss()
        }

        dialog.show()
    }

    private fun showEditNodeDialog(
        context: Context,
        existing: ServerNode?,
        onSave: (ServerNode) -> Unit
    ) {
        val dp = context.resources.displayMetrics.density
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((18 * dp).toInt(), (10 * dp).toInt(), (18 * dp).toInt(), (4 * dp).toInt())
        }
        fun makeField(hint: String, value: String, password: Boolean = false): EditText = EditText(context).apply {
            this.hint = hint
            setText(value)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#64748B"))
            textSize = 14f
            if (password) {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
        }

        val rgType = RadioGroup(context).apply { orientation = LinearLayout.HORIZONTAL }
        val rbOpenAi = RadioButton(context).apply {
            text = "OpenAI /v1 直连"
            setTextColor(Color.parseColor("#F1F5F9"))
            textSize = 13f
            id = View.generateViewId()
        }
        val rbOpenWebUi = RadioButton(context).apply {
            text = "Open WebUI (服务端MCP+同步)"
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 13f
            id = View.generateViewId()
        }
        rgType.addView(rbOpenAi)
        rgType.addView(rbOpenWebUi)
        if (existing?.isOpenWebUi == true) rbOpenWebUi.isChecked = true else rbOpenAi.isChecked = true

        val etName = makeField("节点名称（如：家里核显 / 东京 Root Agent）", existing?.name.orEmpty())
        val etUrl = makeField("地址（如：http://192.168.1.100/v1 或 https://example.com）", existing?.baseUrl.orEmpty())
        val etKey = makeField("API Key（Ollama 留空；Open WebUI 填邮箱密码可留空）", existing?.apiKey.orEmpty())
        val etEmail = makeField("Open WebUI 登录邮箱（如：admin@example.local）", existing?.email.orEmpty())
        val etPass = makeField("Open WebUI 登录密码（自动换取 JWT）", existing?.password.orEmpty(), password = true)
        val etNote = makeField("备注（可选）", existing?.note.orEmpty())

        fun updateOwuiFields(isOwui: Boolean) {
            val vis = if (isOwui) View.VISIBLE else View.GONE
            etEmail.visibility = vis
            etPass.visibility = vis
        }
        updateOwuiFields(existing?.isOpenWebUi == true)
        rgType.setOnCheckedChangeListener { _, checkedId ->
            updateOwuiFields(checkedId == rbOpenWebUi.id)
        }

        layout.addView(rgType)
        layout.addView(etName)
        layout.addView(etUrl)
        layout.addView(etEmail)
        layout.addView(etPass)
        layout.addView(etKey)
        layout.addView(etNote)

        MaterialAlertDialogBuilder(context)
            .setTitle(if (existing == null) "添加模型节点" else "编辑节点")
            .setView(layout)
            .setPositiveButton("保存") { _, _ ->
                val url = etUrl.text.toString().trim()
                if (url.isBlank()) {
                    Toast.makeText(context, "节点地址不能为空", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val isOwui = rbOpenWebUi.isChecked
                val name = etName.text.toString().trim().ifBlank { url }
                val updated = existing?.copy(
                    name = name,
                    baseUrl = url,
                    apiKey = etKey.text.toString().trim(),
                    note = etNote.text.toString().trim(),
                    nodeType = if (isOwui) ServerNode.NODE_TYPE_OPENWEBUI else ServerNode.NODE_TYPE_OPENAI,
                    email = etEmail.text.toString().trim(),
                    password = etPass.text.toString()
                ) ?: ServerNode(
                    name = name,
                    baseUrl = url,
                    apiKey = etKey.text.toString().trim(),
                    note = etNote.text.toString().trim(),
                    nodeType = if (isOwui) ServerNode.NODE_TYPE_OPENWEBUI else ServerNode.NODE_TYPE_OPENAI,
                    email = etEmail.text.toString().trim(),
                    password = etPass.text.toString()
                )
                onSave(updated)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showEditMcpDialog(
        context: Context,
        existing: McpServerConfig?,
        onSave: (McpServerConfig) -> Unit
    ) {
        val dp = context.resources.displayMetrics.density
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((18 * dp).toInt(), (10 * dp).toInt(), (18 * dp).toInt(), (4 * dp).toInt())
        }
        fun makeField(hint: String, value: String): EditText = EditText(context).apply {
            this.hint = hint
            setText(value)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#64748B"))
            textSize = 14f
        }
        val etName = makeField("名称（如：家里 HomeLab 运维）", existing?.name.orEmpty())
        val etUrl = makeField("MCP URL（如：http://192.168.1.100:8095/mcp）", existing?.url.orEmpty())
        val etToken = makeField("Bearer Token（若服务无鉴权可留空）", existing?.bearerToken.orEmpty())
        val cbEnabled = CheckBox(context).apply {
            text = "启用此 MCP 服务器"
            setTextColor(Color.parseColor("#F1F5F9"))
            isChecked = existing?.enabled ?: true
        }
        val cbApproval = CheckBox(context).apply {
            text = "每次调用工具前弹窗确认（推荐开启，防误操作）"
            setTextColor(Color.parseColor("#FBBF24"))
            isChecked = existing?.requireApproval ?: true
        }
        layout.addView(etName)
        layout.addView(etUrl)
        layout.addView(etToken)
        layout.addView(cbEnabled)
        layout.addView(cbApproval)

        MaterialAlertDialogBuilder(context)
            .setTitle(if (existing == null) "添加 MCP 工具服务器" else "编辑 MCP 服务器")
            .setView(layout)
            .setPositiveButton("保存") { _, _ ->
                val url = etUrl.text.toString().trim()
                if (url.isBlank()) {
                    Toast.makeText(context, "MCP URL 不能为空", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val name = etName.text.toString().trim().ifBlank { "MCP" }
                val updated = existing?.copy(
                    name = name,
                    url = url,
                    bearerToken = etToken.text.toString().trim(),
                    enabled = cbEnabled.isChecked,
                    requireApproval = cbApproval.isChecked
                ) ?: McpServerConfig(
                    name = name,
                    url = url,
                    bearerToken = etToken.text.toString().trim(),
                    enabled = cbEnabled.isChecked,
                    requireApproval = cbApproval.isChecked
                )
                onSave(updated)
            }
            .setNegativeButton("取消", null)
            .show()
    }
}
