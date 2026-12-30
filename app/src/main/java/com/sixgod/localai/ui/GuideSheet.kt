package com.sixgod.localai.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.sixgod.localai.R
import com.sixgod.localai.core.RustCore

object GuideSheet {

    private const val SAMPLE_JSON = """[
  {
    "name": "本地电脑 Ollama",
    "baseUrl": "http://192.168.1.100:11434/v1",
    "apiKey": "",
    "note": "同 Wi-Fi 局域网直连，免费零延迟"
  },
  {
    "name": "自建全栈节点 (LLM+语音+视觉)",
    "baseUrl": "https://your-llm.example.com/v1",
    "apiKey": "sk-your-api-key",
    "note": "llama.cpp / llama-swap / vLLM"
  }
]"""

    fun show(
        context: Context,
        onOpenSettings: (() -> Unit)? = null
    ) {
        val dialog = BottomSheetDialog(context)
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_guide, null)
        dialog.setContentView(view)
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true

        val tvBody: TextView = view.findViewById(R.id.tvGuideBody)
        val btnCopyTemplate: MaterialButton = view.findViewById(R.id.btnCopyTemplate)
        val btnGoSettings: MaterialButton = view.findViewById(R.id.btnGuideGoSettings)

        val guideText = """
### 1. Local AI 是什么？
**Local AI** 是一款 **Rust 原生核心 + 原生安卓界面** 打造的零第三方私密大模型全能终端（引擎：`""" + RustCore.engineVersion() + """`）。支持直连本地电脑与私有云大模型，集 **流式文字 + 视觉识图 + 零第三方语音通话 + 多模型并发 PK + MCP 连设备工具调用** 于一身。

### 2. 三步快速上手（1 分钟）
- **第一步**：点右上角 **⚙ 设置 → + 添加节点**，填入你的 OpenAI 兼容 `/v1` 地址（如 `http://192.168.1.100:11434/v1` 或 `https://你的域名/v1`）。
- **第二步**：保存后自动测速并拉取全部在线模型；也可以点 **「导入 JSON 配置」** 一次导入多台服务器。
- **第三步**：点顶部模型胶囊切换模型即可开聊！

### 3. 连接家里电脑 Ollama（新手必看）
- 手机和电脑需连在同一 Wi-Fi。
- 电脑端先设置环境变量 `OLLAMA_HOST=0.0.0.0:11434` 并放行防火墙 11434 端口，重启 Ollama。
- 在 App 里填 `http://电脑局域网IP:11434/v1`，API Key 留空即可。

### 4. 五大特色功能怎么用
- **🖼️ 视觉识图（发图提问）**：点输入框左侧图片图标选图，直接配合 Qwen4 / Gemma4 / LLaVA 等视觉模型看图排障、读截图、识文字。
- **🎙️ 零第三方私密语音通话**：点输入框右侧绿色话筒即可进入语音通话（需服务端部署仓库 `server/voice_gateway.py`），内置 Rust DSP 自适应人声检测与防破音响度增益，点击小机器人头像可随时打断。
- **⚔️ 多模型并发 PK**：点右上角 **PK** 勾选 2–3 个模型，同时对比回答质量与真实 `tok/s`，点「设为上下文」继续追问。
- **🔧 MCP 连设备干活**：在 **⚙ 设置 → MCP 工具服务器** 添加你的 Streamable HTTP MCP 端点，聊天栏开启 **「MCP: 开」** 后，AI 即可直接调用工具查状态、跑脚本、管设备（默认弹窗确认，安全可控）。
- **🔍 搜索与导出**：左滑抽屉支持实时全文搜索历史记录，并可一键导出当前对话为 Markdown。
        """.trimIndent()

        tvBody.text = MarkdownFormatter.format(guideText)

        btnCopyTemplate.setOnClickListener {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("local_ai_node_template", SAMPLE_JSON))
            Toast.makeText(context, "已复制 JSON 示例模板，去设置里点「导入 JSON」即可", Toast.LENGTH_SHORT).show()
        }

        if (onOpenSettings == null) {
            btnGoSettings.visibility = View.GONE
        } else {
            btnGoSettings.setOnClickListener {
                dialog.dismiss()
                onOpenSettings()
            }
        }

        dialog.show()
    }
}
