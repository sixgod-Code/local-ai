package com.sixgod.localai.ui

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.sixgod.localai.R
import com.sixgod.localai.data.ModelRef
import com.sixgod.localai.data.ServerNode

object ModelPickerSheet {

    fun show(
        context: Context,
        nodes: List<ServerNode>,
        compareMode: Boolean,
        currentSingleKey: String,
        currentCompareKeys: Set<String>,
        onRefreshAll: (onDone: (List<ServerNode>) -> Unit) -> Unit,
        onSingleSelected: (ModelRef) -> Unit,
        onCompareSelected: (List<ModelRef>) -> Unit
    ) {
        val dialog = BottomSheetDialog(context)
        val view = LayoutInflater.from(context).inflate(R.layout.sheet_model_picker, null)
        dialog.setContentView(view)
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true

        val tvTitle: TextView = view.findViewById(R.id.tvSheetTitle)
        val tvHint: TextView = view.findViewById(R.id.tvSheetHint)
        val btnRefresh: TextView = view.findViewById(R.id.btnRefreshModels)
        val container: LinearLayout = view.findViewById(R.id.modelListContainer)
        val btnConfirm: MaterialButton = view.findViewById(R.id.btnConfirmCompare)

        val selectedKeys = currentCompareKeys.toMutableSet()
        val allRefs = mutableMapOf<String, ModelRef>()

        tvTitle.text = if (compareMode) "选择 PK 对比模型（2–3 个）" else "切换对话模型"
        tvHint.text = if (compareMode) {
            "勾选 2–3 个模型并发盲测对比，直观比较回答质量与 tok/s"
        } else {
            "点击任意模型即刻切换，支持多节点自动路由（带 -web 为匿名联网版）"
        }
        btnConfirm.visibility = if (compareMode) View.VISIBLE else View.GONE

        fun render(nodeList: List<ServerNode>) {
            container.removeAllViews()
            allRefs.clear()
            val dp = context.resources.displayMetrics.density

            if (nodeList.isEmpty()) {
                val empty = TextView(context).apply {
                    text = "还没有配置模型节点，请点右上角 ⚙ 添加节点"
                    setTextColor(Color.parseColor("#94A3B8"))
                    textSize = 14f
                    setPadding(0, (24 * dp).toInt(), 0, (24 * dp).toInt())
                }
                container.addView(empty)
                return
            }

            nodeList.filter { it.enabled }.forEach { node ->
                val latencyStr = if (node.lastLatencyMs > 0) " · ${node.lastLatencyMs}ms" else ""
                val header = TextView(context).apply {
                    text = "${node.name} (${node.models.size} 模型$latencyStr)"
                    setTextColor(Color.parseColor("#94A3B8"))
                    textSize = 12f
                    setPadding((4 * dp).toInt(), (10 * dp).toInt(), 0, (6 * dp).toInt())
                }
                container.addView(header)

                if (node.note.isNotBlank()) {
                    val noteTv = TextView(context).apply {
                        text = node.note
                        setTextColor(Color.parseColor("#64748B"))
                        textSize = 11f
                        setPadding((4 * dp).toInt(), 0, 0, (6 * dp).toInt())
                    }
                    container.addView(noteTv)
                }

                if (node.models.isEmpty()) {
                    val noM = TextView(context).apply {
                        text = "暂无缓存模型，点击右上角「刷新在线模型」拉取"
                        setTextColor(Color.parseColor("#64748B"))
                        textSize = 12f
                        setPadding((8 * dp).toInt(), (6 * dp).toInt(), 0, (8 * dp).toInt())
                    }
                    container.addView(noM)
                }

                node.models.forEach { modelId ->
                    val ref = ModelRef(node.id, node.name, modelId)
                    allRefs[ref.compositeKey] = ref
                    val isChecked = if (compareMode) {
                        selectedKeys.contains(ref.compositeKey)
                    } else {
                        currentSingleKey == ref.compositeKey
                    }

                    val row = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setBackgroundResource(if (isChecked) R.drawable.bg_pill_active else R.drawable.bg_card)
                        setPadding((14 * dp).toInt(), (11 * dp).toInt(), (14 * dp).toInt(), (11 * dp).toInt())
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = (7 * dp).toInt() }
                    }

                    val nameTv = TextView(context).apply {
                        text = modelId
                        setTextColor(if (isChecked) Color.WHITE else ChatAdapter.schoolColor(modelId))
                        textSize = 14f
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    }

                    val badgeTv = TextView(context).apply {
                        text = when {
                            isChecked -> "✓ 已选"
                            modelId.endsWith("-web") -> "🌐 联网"
                            ref.schoolTag.isNotBlank() -> ref.schoolTag
                            else -> "可用"
                        }
                        setTextColor(if (isChecked) Color.parseColor("#38BDF8") else Color.parseColor("#64748B"))
                        textSize = 11.5f
                    }

                    row.addView(nameTv)
                    row.addView(badgeTv)

                    row.setOnClickListener {
                        if (!compareMode) {
                            onSingleSelected(ref)
                            dialog.dismiss()
                        } else {
                            if (selectedKeys.contains(ref.compositeKey)) {
                                selectedKeys.remove(ref.compositeKey)
                            } else {
                                if (selectedKeys.size >= 3) {
                                    Toast.makeText(context, "最多同时 PK 3 个模型", Toast.LENGTH_SHORT).show()
                                    return@setOnClickListener
                                }
                                selectedKeys.add(ref.compositeKey)
                            }
                            render(nodeList)
                        }
                    }

                    container.addView(row)
                }
            }

            if (compareMode) {
                btnConfirm.text = "确认 PK 模型 (${selectedKeys.size}/3)"
            }
        }

        render(nodes)

        btnRefresh.setOnClickListener {
            btnRefresh.text = "同步中…"
            btnRefresh.isEnabled = false
            onRefreshAll { updated ->
                btnRefresh.text = "刷新在线模型"
                btnRefresh.isEnabled = true
                render(updated)
            }
        }

        btnConfirm.setOnClickListener {
            val chosen = selectedKeys.mapNotNull { allRefs[it] }
            if (chosen.size < 2) {
                Toast.makeText(context, "请至少选择 2 个模型进行 PK", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            onCompareSelected(chosen)
            dialog.dismiss()
        }

        dialog.show()
    }
}
