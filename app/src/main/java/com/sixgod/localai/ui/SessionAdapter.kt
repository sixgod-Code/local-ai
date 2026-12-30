package com.sixgod.localai.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.sixgod.localai.R
import com.sixgod.localai.data.ChatSession
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SessionAdapter(
    private var sessions: List<ChatSession>,
    private var currentSessionId: String,
    private val onSelect: (ChatSession) -> Unit,
    private val onRename: (ChatSession) -> Unit,
    private val onDelete: (ChatSession) -> Unit
) : RecyclerView.Adapter<SessionAdapter.VH>() {

    private val timeFmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())

    fun update(newSessions: List<ChatSession>, activeId: String) {
        sessions = newSessions
        currentSessionId = activeId
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = sessions.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_session, parent, false)
        return VH(view)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val session = sessions[position]
        val isSelected = session.id == currentSessionId
        holder.row.setBackgroundResource(if (isSelected) R.drawable.bg_pill_active else R.drawable.bg_card)
        holder.tvTitle.text = session.title.ifBlank { "新对话" }
        val modeTag = if (session.compareMode) "PK" else session.selectedModelId.substringAfterLast('/')
        holder.tvMeta.text = "${session.messages.size} 条 · ${modeTag.ifBlank { "未选" }} · ${timeFmt.format(Date(session.updatedAt))}"
        holder.row.setOnClickListener { onSelect(session) }
        holder.row.setOnLongClickListener {
            onRename(session)
            true
        }
        holder.btnDelete.setOnClickListener { onDelete(session) }
    }

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val row: View = view.findViewById(R.id.sessionRow)
        val tvTitle: TextView = view.findViewById(R.id.tvSessionTitle)
        val tvMeta: TextView = view.findViewById(R.id.tvSessionMeta)
        val btnDelete: ImageButton = view.findViewById(R.id.btnDeleteSession)
    }
}
