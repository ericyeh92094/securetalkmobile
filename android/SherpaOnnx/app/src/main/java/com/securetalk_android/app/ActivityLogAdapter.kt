package com.securetalk_android.app

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ActivityLogAdapter(
    private var items: List<ActivityItem>,
    private val onItemClick: (ActivityItem) -> Unit
) : RecyclerView.Adapter<ActivityLogAdapter.ViewHolder>() {

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val icon: ImageView = view.findViewById(R.id.activity_icon)
        val title: TextView = view.findViewById(R.id.activity_title)
        val date: TextView = view.findViewById(R.id.activity_date)
        val indicatorTranscript: TextView = view.findViewById(R.id.indicator_transcript)
        val indicatorTranslation: TextView = view.findViewById(R.id.indicator_translation)
        val indicatorSummary: TextView = view.findViewById(R.id.indicator_summary)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.activity_log_item, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = items[position]
        holder.title.text = item.title
        
        val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
        holder.date.text = sdf.format(Date(item.createdAt))

        // Set icon based on type
        when (item.type) {
            ActivityType.OFFLINE_TRANSCRIPTION -> holder.icon.setImageResource(android.R.drawable.ic_menu_save)
            ActivityType.REALTIME_TRANSCRIPTION_AND_TRANSLATION -> holder.icon.setImageResource(android.R.drawable.ic_btn_speak_now)
            ActivityType.CONVERSATION_TRANSLATION -> holder.icon.setImageResource(android.R.drawable.ic_menu_send)
            ActivityType.DICTATION_INPUT -> holder.icon.setImageResource(android.R.drawable.ic_menu_edit)
        }

        // Set indicators
        holder.indicatorTranscript.visibility = if (item.generatedFiles.any { it.kind == ActivityGeneratedFileKind.TRANSCRIPT }) View.VISIBLE else View.GONE
        holder.indicatorTranslation.visibility = if (item.generatedFiles.any { it.kind == ActivityGeneratedFileKind.TRANSLATION }) View.VISIBLE else View.GONE
        holder.indicatorSummary.visibility = if (item.generatedFiles.any { it.kind == ActivityGeneratedFileKind.SUMMARY }) View.VISIBLE else View.GONE

        holder.itemView.setOnClickListener { onItemClick(item) }
    }

    override fun getItemCount() = items.size

    fun updateItems(newItems: List<ActivityItem>) {
        items = newItems
        notifyDataSetChanged()
    }
}
