package com.zyyme.workdayalarmclock

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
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
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = items[position]
        val current = item.index == firstIndex
        holder.name.text = if (item.name.isNotEmpty()) item.name else "歌曲 #${item.index}"
        holder.name.isSelected = current
        holder.name.paint.isFakeBoldText = current
        // 正在播放的那条在右侧显示收藏红心
        holder.like.visibility = if (current) View.VISIBLE else View.GONE
        holder.like.setOnClickListener(if (current) {
            object : View.OnClickListener {
                override fun onClick(v: View?) {
                    MeService.me?.toGo("like")
                    Toast.makeText(holder.itemView.context, "收藏成功", Toast.LENGTH_SHORT).show()
                }
            }
        } else {
            null
        })
        holder.itemView.setOnClickListener { onClick(item) }
    }

    class Holder(root: View) : RecyclerView.ViewHolder(root) {
        val name: TextView = root.findViewById(R.id.tv_queue_name)
        val like: ImageView = root.findViewById(R.id.iv_queue_like)
    }
}
