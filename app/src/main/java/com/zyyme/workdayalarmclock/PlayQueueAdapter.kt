package com.zyyme.workdayalarmclock

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

/** 待播放列表适配器：DeskActivity 和 ClockActivity 共用 */
class PlayQueueAdapter(
    private val onClick: (PlayQueueItem) -> Unit
) : RecyclerView.Adapter<PlayQueueAdapter.Holder>() {

    private var items: List<PlayQueueItem> = emptyList()
    private var firstIndex = 0

    init {
        // 稳定 ID 让 RecyclerView 默认的 item 动画在列表刷新/高亮切换时生效
        setHasStableIds(true)
    }

    fun submit(list: List<PlayQueueItem>, first: Int) {
        if (list == items && first == firstIndex) return
        items = list
        firstIndex = first
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun getItemId(position: Int): Long = items[position].index.toLong()

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_queue_row, parent, false)
        return Holder(view as TextView)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = items[position]
        val current = item.index == firstIndex
        holder.name.text = if (item.name.isNotEmpty()) item.name else "歌曲 #${item.index}"
        holder.name.isSelected = current
        holder.name.paint.isFakeBoldText = current
        holder.name.setOnClickListener { onClick(item) }
    }

    class Holder(val name: TextView) : RecyclerView.ViewHolder(name)
}
