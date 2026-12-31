package com.sixgod.localai.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.util.Base64
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.sixgod.localai.R
import com.sixgod.localai.data.ChatMessage
import com.sixgod.localai.data.CompareEntry
import com.sixgod.localai.data.MessageRole
import java.io.File

class ChatAdapter(
    private val messages: MutableList<ChatMessage>,
    private val onCopyText: (String) -> Unit,
    private val onEditResend: (ChatMessage) -> Unit,
    private val onDeleteMessage: (ChatMessage) -> Unit,
    private val onRegenerate: (ChatMessage) -> Unit,
    private val onAdoptCompareEntry: (ChatMessage, CompareEntry) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private val thumbCache = object : LruCache<String, Bitmap>(16) {}

    companion object {
        const val PAYLOAD_STREAM = "STREAM_UPDATE"

        private const val TYPE_USER = 1
        private const val TYPE_ASSISTANT = 2
        private const val TYPE_COMPARE = 3

        fun schoolColor(modelId: String): Int = when {
            modelId.startsWith("huihui/", ignoreCase = true) -> Color.parseColor("#38BDF8")
            modelId.startsWith("hauhau/", ignoreCase = true) -> Color.parseColor("#FBBF24")
            modelId.startsWith("heretic/", ignoreCase = true) -> Color.parseColor("#C084FC")
            else -> Color.parseColor("#34D399")
        }
    }

    override fun getItemViewType(position: Int): Int = when (messages[position].role) {
        MessageRole.USER -> TYPE_USER
        MessageRole.ASSISTANT -> TYPE_ASSISTANT
        MessageRole.COMPARE -> TYPE_COMPARE
    }

    override fun getItemCount(): Int = messages.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            TYPE_USER -> UserVH(inflater.inflate(R.layout.item_message_user, parent, false))
            TYPE_COMPARE -> CompareVH(inflater.inflate(R.layout.item_message_compare, parent, false))
            else -> AssistantVH(inflater.inflate(R.layout.item_message_assistant, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val msg = messages[position]
        when (holder) {
            is UserVH -> holder.bind(msg)
            is AssistantVH -> holder.bind(msg, isStreamPayload = false)
            is CompareVH -> holder.bind(msg, isStreamPayload = false)
        }
    }

    override fun onBindViewHolder(
        holder: RecyclerView.ViewHolder,
        position: Int,
        payloads: MutableList<Any>
    ) {
        if (payloads.contains(PAYLOAD_STREAM)) {
            val msg = messages[position]
            when (holder) {
                is AssistantVH -> holder.bind(msg, isStreamPayload = true)
                is CompareVH -> holder.bind(msg, isStreamPayload = true)
                else -> super.onBindViewHolder(holder, position, payloads)
            }
        } else {
            super.onBindViewHolder(holder, position, payloads)
        }
    }

    private fun decodeThumbnail(msg: ChatMessage): Bitmap? {
        val key = msg.imagePath?.takeIf { it.isNotBlank() } ?: msg.id
        thumbCache.get(key)?.let { return it }
        val bmp = when {
            !msg.imagePath.isNullOrBlank() && File(msg.imagePath!!).exists() -> runCatching {
                val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
                BitmapFactory.decodeFile(msg.imagePath, opts)
            }.getOrNull()
            !msg.imageBase64.isNullOrBlank() -> runCatching {
                val bytes = Base64.decode(msg.imageBase64, Base64.DEFAULT)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }.getOrNull()
            else -> null
        }
        if (bmp != null) thumbCache.put(key, bmp)
        return bmp
    }

    inner class UserVH(view: View) : RecyclerView.ViewHolder(view) {
        private val ivImage: ImageView = view.findViewById(R.id.ivUserImage)
        private val tvAttachmentBadge: TextView = view.findViewById(R.id.tvUserAttachmentBadge)
        private val tvContent: TextView = view.findViewById(R.id.tvUserContent)
        private val btnEdit: TextView = view.findViewById(R.id.btnUserEdit)
        private val btnCopy: TextView = view.findViewById(R.id.btnUserCopy)
        private val btnDelete: TextView = view.findViewById(R.id.btnUserDelete)

        fun bind(msg: ChatMessage) {
            val bmp = decodeThumbnail(msg)
            if (bmp != null) {
                ivImage.visibility = View.VISIBLE
                ivImage.setImageBitmap(bmp)
            } else {
                ivImage.visibility = View.GONE
            }

            if (!msg.attachmentName.isNullOrBlank()) {
                tvAttachmentBadge.visibility = View.VISIBLE
                val lenInfo = msg.attachmentText?.length?.let { " (${it}字)" }.orEmpty()
                tvAttachmentBadge.text = "📄 ${msg.attachmentName}$lenInfo"
            } else {
                tvAttachmentBadge.visibility = View.GONE
            }

            tvContent.text = msg.content.ifBlank {
                if (!msg.attachmentName.isNullOrBlank()) "[附带文档]" else "[图片]"
            }

            btnEdit.setOnClickListener { onEditResend(msg) }
            btnCopy.setOnClickListener {
                if (msg.content.isNotBlank()) onCopyText(msg.content)
            }
            btnDelete.setOnClickListener { onDeleteMessage(msg) }
        }
    }

    inner class AssistantVH(view: View) : RecyclerView.ViewHolder(view) {
        private val tvModelBadge: TextView = view.findViewById(R.id.tvModelBadge)
        private val tvSpeedBadge: TextView = view.findViewById(R.id.tvSpeedBadge)
        private val toolTracesContainer: LinearLayout = view.findViewById(R.id.toolTracesContainer)
        private val layoutThinking: View = view.findViewById(R.id.layoutThinking)
        private val btnToggleThinking: View = view.findViewById(R.id.btnToggleThinking)
        private val tvThinkingHeader: TextView = view.findViewById(R.id.tvThinkingHeader)
        private val ivThinkingChevron: ImageView = view.findViewById(R.id.ivThinkingChevron)
        private val tvThinkingBody: TextView = view.findViewById(R.id.tvThinkingBody)
        private val tvContent: TextView = view.findViewById(R.id.tvAssistantContent)
        private val tvError: TextView = view.findViewById(R.id.tvError)
        private val layoutActions: View = view.findViewById(R.id.layoutActions)
        private val btnCopy: TextView = view.findViewById(R.id.btnCopy)
        private val btnCopyCode: TextView = view.findViewById(R.id.btnCopyCode)
        private val btnRegenerate: TextView = view.findViewById(R.id.btnRegenerate)
        private val btnDelete: TextView = view.findViewById(R.id.btnDeleteMsg)
        private val tvMetaFooter: TextView = view.findViewById(R.id.tvMetaFooter)

        fun bind(msg: ChatMessage, isStreamPayload: Boolean) {
            val header = if (msg.nodeName.isNotBlank()) "${msg.modelId} · ${msg.nodeName}" else msg.modelId
            tvModelBadge.text = header
            tvModelBadge.setTextColor(schoolColor(msg.modelId))

            tvSpeedBadge.text = when {
                msg.isStreaming -> msg.statusText.ifBlank { "生成中…" }
                msg.tokensPerSec > 0.0 -> String.format("%.1f tok/s", msg.tokensPerSec)
                msg.error != null -> "失败"
                else -> ""
            }
            tvSpeedBadge.setTextColor(
                if (msg.error != null) Color.parseColor("#FB7185")
                else if (msg.isStreaming) Color.parseColor("#FBBF24")
                else Color.parseColor("#34D399")
            )

            // Render MCP Tool Call Traces (both direct client MCP and Open WebUI server-side MCP)
            if (msg.toolTraces.isNotEmpty()) {
                toolTracesContainer.visibility = View.VISIBLE
                toolTracesContainer.removeAllViews()
                val dp = itemView.context.resources.displayMetrics.density
                msg.toolTraces.forEach { trace ->
                    val box = LinearLayout(itemView.context).apply {
                        orientation = LinearLayout.VERTICAL
                        setBackgroundResource(R.drawable.bg_thinking_box)
                        setPadding((10 * dp).toInt(), (7 * dp).toInt(), (10 * dp).toInt(), (7 * dp).toInt())
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = (5 * dp).toInt() }
                    }
                    val statusIcon = when (trace.status) {
                        "done" -> "✅"
                        "denied" -> "🚫"
                        "error" -> "❌"
                        else -> "⚙️"
                    }
                    val dur = if (trace.durationMs > 0) " · ${trace.durationMs}ms" else ""
                    val titleTv = TextView(itemView.context).apply {
                        text = "$statusIcon MCP [${trace.serverName}] ${trace.toolName}$dur (${if (trace.expanded) "收起" else "展开"})"
                        setTextColor(Color.parseColor("#22D3EE"))
                        textSize = 11.5f
                    }
                    val detailTv = TextView(itemView.context).apply {
                        text = buildString {
                            append("参数: ").append(trace.argumentsJson.take(400))
                            if (trace.resultText.isNotBlank()) {
                                append("\n\n返回:\n").append(trace.resultText.take(1500))
                            }
                        }
                        setTextColor(Color.parseColor("#94A3B8"))
                        textSize = 11f
                        setPadding(0, (5 * dp).toInt(), 0, 0)
                        visibility = if (trace.expanded) View.VISIBLE else View.GONE
                    }
                    box.setOnClickListener {
                        val pos = bindingAdapterPosition
                        if (pos != RecyclerView.NO_POSITION) {
                            trace.expanded = !trace.expanded
                            notifyItemChanged(pos)
                        }
                    }
                    box.addView(titleTv)
                    box.addView(detailTv)
                    toolTracesContainer.addView(box)
                }
            } else {
                toolTracesContainer.visibility = View.GONE
            }

            val shouldBeSelectable = !msg.isStreaming
            if (tvContent.isTextSelectable != shouldBeSelectable) tvContent.setTextIsSelectable(shouldBeSelectable)
            if (tvThinkingBody.isTextSelectable != shouldBeSelectable) tvThinkingBody.setTextIsSelectable(shouldBeSelectable)

            val thinkingOnlyDone = !msg.isStreaming && msg.content.isEmpty() && msg.thinking.isNotEmpty() && msg.error == null
            if (msg.thinking.isNotEmpty()) {
                layoutThinking.visibility = View.VISIBLE
                val expanded = msg.thinkingExpanded || thinkingOnlyDone || (msg.isStreaming && msg.content.isEmpty())
                tvThinkingBody.visibility = if (expanded) View.VISIBLE else View.GONE
                tvThinkingBody.text = msg.thinking
                ivThinkingChevron.rotation = if (expanded) 180f else 0f
                tvThinkingHeader.text = if (msg.isStreaming && msg.content.isEmpty()) {
                    "💭 正在深度思考… (${msg.thinking.length} 字)"
                } else {
                    "💭 思考过程 (${msg.thinking.length} 字 · ${if (expanded) "点击收起" else "点击展开"})"
                }
                if (!isStreamPayload) {
                    btnToggleThinking.setOnClickListener {
                        val pos = bindingAdapterPosition
                        if (pos != RecyclerView.NO_POSITION) {
                            msg.thinkingExpanded = !expanded
                            notifyItemChanged(pos)
                        }
                    }
                }
            } else {
                layoutThinking.visibility = View.GONE
            }

            if (msg.content.isNotEmpty()) {
                tvContent.visibility = View.VISIBLE
                tvContent.text = if (msg.isStreaming) msg.content + " ▍" else MarkdownFormatter.format(msg.content)
            } else if (msg.isStreaming && msg.thinking.isEmpty()) {
                tvContent.visibility = View.VISIBLE
                tvContent.text = msg.statusText.ifBlank { "正在等待模型响应…" }
            } else if (thinkingOnlyDone) {
                tvContent.visibility = View.VISIBLE
                tvContent.text = "（模型在思考阶段达到 Max Tokens 上限，未输出正文；可在 ⚙ 调大 Max Tokens 或关闭思考）"
            } else {
                tvContent.visibility = View.GONE
            }

            if (!msg.error.isNullOrBlank()) {
                tvError.visibility = View.VISIBLE
                tvError.text = "⚠ ${msg.error}"
            } else {
                tvError.visibility = View.GONE
            }

            layoutActions.visibility = if (msg.isStreaming) View.GONE else View.VISIBLE
            if (!isStreamPayload) {
                val hasCode = !msg.isStreaming && MarkdownFormatter.hasCodeBlock(msg.content)
                btnCopyCode.visibility = if (hasCode) View.VISIBLE else View.GONE
                btnCopyCode.setOnClickListener {
                    val code = MarkdownFormatter.extractCodeBlocks(msg.content)
                    if (code.isNotBlank()) onCopyText(code)
                }
                btnCopy.setOnClickListener {
                    val toCopy = msg.content.ifBlank { msg.thinking }
                    if (toCopy.isNotBlank()) onCopyText(toCopy)
                }
                btnRegenerate.setOnClickListener { onRegenerate(msg) }
                btnDelete.setOnClickListener { onDeleteMessage(msg) }
            }

            val secStr = if (msg.elapsedMs > 0) String.format("%.1fs", msg.elapsedMs / 1000.0) else ""
            val tokStr = if (msg.tokenCount > 0) "${msg.tokenCount} tok" else ""
            tvMetaFooter.text = listOf(tokStr, secStr).filter { it.isNotEmpty() }.joinToString(" · ")
        }
    }

    inner class CompareVH(view: View) : RecyclerView.ViewHolder(view) {
        private val tvTitle: TextView = view.findViewById(R.id.tvCompareTitle)
        private val btnCompareRegen: TextView = view.findViewById(R.id.btnCompareRegenerate)
        private val container: LinearLayout = view.findViewById(R.id.compareContainer)

        fun bind(msg: ChatMessage, isStreamPayload: Boolean) {
            tvTitle.text = "⚔️ 多模型并发 PK · ${msg.compareEntries.size} 路对比"
            btnCompareRegen.visibility = if (msg.isStreaming) View.GONE else View.VISIBLE
            if (!isStreamPayload) {
                btnCompareRegen.setOnClickListener { onRegenerate(msg) }
            }

            val inflater = LayoutInflater.from(itemView.context)
            while (container.childCount > msg.compareEntries.size) {
                container.removeViewAt(container.childCount - 1)
            }
            while (container.childCount < msg.compareEntries.size) {
                container.addView(inflater.inflate(R.layout.item_compare_card, container, false))
            }

            msg.compareEntries.forEachIndexed { idx, entry ->
                val card = container.getChildAt(idx)
                val tvModel: TextView = card.findViewById(R.id.tvEntryModel)
                val tvSpeed: TextView = card.findViewById(R.id.tvEntrySpeed)
                val layoutThink: View = card.findViewById(R.id.layoutEntryThinking)
                val tvThinkHeader: TextView = card.findViewById(R.id.tvEntryThinkingHeader)
                val tvThinkBody: TextView = card.findViewById(R.id.tvEntryThinkingBody)
                val tvContent: TextView = card.findViewById(R.id.tvEntryContent)
                val tvError: TextView = card.findViewById(R.id.tvEntryError)
                val btnCopy: TextView = card.findViewById(R.id.btnEntryCopy)
                val btnAdopt: TextView = card.findViewById(R.id.btnEntryAdopt)

                tvModel.text = "${entry.modelId} · ${entry.nodeName}"
                tvModel.setTextColor(schoolColor(entry.modelId))

                tvSpeed.text = when {
                    entry.isStreaming -> entry.statusText.ifBlank { "生成中…" }
                    entry.error != null -> "失败"
                    entry.tokensPerSec > 0.0 -> String.format("%.1f tok/s · %.1fs", entry.tokensPerSec, entry.elapsedMs / 1000.0)
                    else -> "完成"
                }
                tvSpeed.setTextColor(
                    if (entry.error != null) Color.parseColor("#FB7185")
                    else if (entry.isStreaming) Color.parseColor("#FBBF24")
                    else Color.parseColor("#34D399")
                )

                val selectable = !entry.isStreaming
                if (tvContent.isTextSelectable != selectable) tvContent.setTextIsSelectable(selectable)
                if (tvThinkBody.isTextSelectable != selectable) tvThinkBody.setTextIsSelectable(selectable)

                val thinkingOnlyDone = !entry.isStreaming && entry.content.isEmpty() && entry.thinking.isNotEmpty() && entry.error == null
                if (entry.thinking.isNotEmpty()) {
                    layoutThink.visibility = View.VISIBLE
                    val expanded = entry.thinkingExpanded || thinkingOnlyDone || (entry.isStreaming && entry.content.isEmpty())
                    tvThinkBody.visibility = if (expanded) View.VISIBLE else View.GONE
                    tvThinkBody.text = entry.thinking
                    tvThinkHeader.text = if (entry.isStreaming && entry.content.isEmpty()) {
                        "💭 思考中… (${entry.thinking.length} 字)"
                    } else {
                        "💭 思考 (${entry.thinking.length} 字 · ${if (expanded) "收起" else "展开"})"
                    }
                    if (!isStreamPayload) {
                        tvThinkHeader.setOnClickListener {
                            val pos = bindingAdapterPosition
                            if (pos != RecyclerView.NO_POSITION) {
                                entry.thinkingExpanded = !expanded
                                notifyItemChanged(pos)
                            }
                        }
                    }
                } else {
                    layoutThink.visibility = View.GONE
                }

                if (entry.content.isNotEmpty()) {
                    tvContent.visibility = View.VISIBLE
                    tvContent.text = if (entry.isStreaming) entry.content + " ▍" else MarkdownFormatter.format(entry.content)
                } else if (entry.isStreaming && entry.thinking.isEmpty()) {
                    tvContent.visibility = View.VISIBLE
                    tvContent.text = entry.statusText.ifBlank { "等待节点响应…" }
                } else if (thinkingOnlyDone) {
                    tvContent.visibility = View.VISIBLE
                    tvContent.text = "（思考达到 Max Tokens 上限，未输出正文）"
                } else {
                    tvContent.visibility = View.GONE
                }

                if (!entry.error.isNullOrBlank()) {
                    tvError.visibility = View.VISIBLE
                    tvError.text = "⚠ ${entry.error}"
                } else {
                    tvError.visibility = View.GONE
                }

                if (!isStreamPayload) {
                    btnCopy.setOnClickListener {
                        val text = entry.content.ifBlank { entry.thinking }
                        if (text.isNotBlank()) onCopyText(text)
                    }
                    btnAdopt.setOnClickListener { onAdoptCompareEntry(msg, entry) }
                }

                if (entry.adopted) {
                    btnAdopt.text = "✓ 已选为上下文"
                    btnAdopt.setBackgroundResource(R.drawable.bg_pill_active)
                    btnAdopt.setTextColor(Color.parseColor("#38BDF8"))
                } else {
                    btnAdopt.text = "设为上下文"
                    btnAdopt.setBackgroundResource(R.drawable.bg_pill)
                    btnAdopt.setTextColor(Color.parseColor("#94A3B8"))
                }
            }
        }
    }
}
