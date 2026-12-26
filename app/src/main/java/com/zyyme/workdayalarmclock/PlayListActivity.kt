package com.zyyme.workdayalarmclock

import android.content.Context
import android.media.AudioManager
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * 独立的待播放列表页：给按键机用
 * 上下键移动焦点，左右键整屏上下翻，确认键切到焦点所在歌曲并播放，返回键退出
 */
class PlayListActivity : AppCompatActivity() {

    companion object {
        @JvmStatic
        var me: PlayListActivity? = null
    }

    private lateinit var queueList: RecyclerView
    private lateinit var queueAdapter: PlayListAdapter
    private lateinit var tvStatus: TextView
    private lateinit var emptyView: PlaylistEmptyView
    private lateinit var btnBack: ImageButton
    private lateinit var btnPlay: ImageButton
    private lateinit var btnLike: ImageButton
    private var items: List<PlayQueueItem> = emptyList()
    private var focusedPos = -1
    private var focusedQueueIndex = -1
    private var initialFocusDone = false

    private val queueListener = object : PlayQueueStore.Listener {
        override fun onQueueChanged() = refreshQueueUi()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_play_list)
        me = this

        btnBack = findViewById(R.id.btn_playlist_back)
        btnBack.setOnClickListener {
            onBackPressed()
        }
        btnPlay = findViewById(R.id.btn_playlist_play)
        btnPlay.setOnClickListener {
            MeService.me?.keyHandleAction(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
        }
        btnLike = findViewById(R.id.btn_playlist_like)
        btnLike.setOnClickListener {
            MeService.me?.toGo("like")
            Toast.makeText(this, "收藏成功", Toast.LENGTH_SHORT).show()
        }
        queueList = findViewById(R.id.rv_playlist)
        tvStatus = findViewById(R.id.tv_playlist_status)
        emptyView = findViewById(R.id.playlist_empty)
        queueList.layoutManager = LinearLayoutManager(this)
        queueAdapter = PlayListAdapter { item ->
            PlayQueueStore.jump(item.index)
            queueList.scrollToPosition(0)
        }
        queueList.adapter = queueAdapter
        queueList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy != 0 && !recyclerView.canScrollVertically(1)) {
                    PlayQueueStore.loadMore()
                }
            }
        })
        PlayQueueStore.addListener(queueListener)
        PlayQueueStore.setActive(true)
        refreshQueueUi()
    }

    override fun onResume() {
        super.onResume()
        PlayQueueStore.setActive(true)
        refreshQueueUi()
        updatePlaybackButton(MeService.me?.shouldShowPauseIcon() == true)
    }

    override fun onStop() {
        PlayQueueStore.setActive(false)
        super.onStop()
    }

    override fun onDestroy() {
        PlayQueueStore.removeListener(queueListener)
        if (me === this) me = null
        super.onDestroy()
    }

    fun updatePlaybackButton(showPause: Boolean) {
        runOnUiThread {
            if (::btnPlay.isInitialized) {
                if (btnPlay.isSelected != showPause) btnPlay.isSelected = showPause
                val description = if (showPause) "暂停" else "播放"
                if (btnPlay.contentDescription?.toString() != description) {
                    btnPlay.contentDescription = description
                }
            }
        }
    }

    private fun isHeaderButtonFocused(): Boolean =
        currentFocus === btnBack || currentFocus === btnPlay || currentFocus === btnLike

    override fun onBackPressed() {
        finish()
    }

    override fun dispatchKeyEvent(event: KeyEvent?): Boolean {
        if (event != null) {
            when (event.keyCode) {
                // 按键机上 * 键音量减，# 键音量加
                KeyEvent.KEYCODE_STAR, KeyEvent.KEYCODE_POUND -> {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        val audioManager =
                            getSystemService(Context.AUDIO_SERVICE) as AudioManager
                        audioManager.adjustStreamVolume(
                            AudioManager.STREAM_MUSIC,
                            if (event.keyCode == KeyEvent.KEYCODE_POUND) {
                                AudioManager.ADJUST_RAISE
                            } else {
                                AudioManager.ADJUST_LOWER
                            },
                            AudioManager.FLAG_SHOW_UI
                        )
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (isHeaderButtonFocused()) {
                        if (event.action == KeyEvent.ACTION_DOWN) {
                            when (event.keyCode) {
                                KeyEvent.KEYCODE_DPAD_RIGHT -> when (currentFocus) {
                                    btnBack -> btnPlay.requestFocus()
                                    btnPlay -> btnLike.requestFocus()
                                }
                                KeyEvent.KEYCODE_DPAD_LEFT -> when (currentFocus) {
                                    btnLike -> btnPlay.requestFocus()
                                    btnPlay -> btnBack.requestFocus()
                                }
                            }
                        }
                        return true
                    }
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        pageQueue(if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) 1 else -1)
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                        when {
                            currentFocus === btnBack -> btnBack.performClick()
                            currentFocus === btnPlay -> btnPlay.performClick()
                            currentFocus === btnLike -> btnLike.performClick()
                            else -> jumpFocusedItem()
                        }
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    val rowFocus = queueList.findFocus()
                    if (isHeaderButtonFocused()) return true
                    if (rowFocus != null && rowFocus !== queueList && focusedPosition() <= 0) {
                        if (event.action == KeyEvent.ACTION_DOWN) btnBack.requestFocus()
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (isHeaderButtonFocused()) {
                        if (event.action == KeyEvent.ACTION_DOWN && items.isNotEmpty()) {
                            focusPosition(focusedPos.coerceIn(0, items.lastIndex))
                        }
                        return true
                    }
                    val rowFocus = queueList.findFocus()
                    if (rowFocus == null || rowFocus === queueList) {
                        if (event.action == KeyEvent.ACTION_DOWN && items.isNotEmpty()) {
                            val target = if (focusedPos in items.indices) focusedPos
                            else items.indexOfFirst { it.index == PlayQueueStore.first }.coerceAtLeast(0)
                            focusPosition(target)
                        }
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun refreshQueueUi() {
        if (!::queueAdapter.isInitialized) return
        items = PlayQueueStore.items()
        queueAdapter.submit(items, PlayQueueStore.first)
        val loading = PlayQueueStore.loading
        val status = if (loading) "加载中…" else ""
        if (tvStatus.text.toString() != status) tvStatus.text = status
        val visible = if (status.isEmpty()) View.GONE else View.VISIBLE
        if (tvStatus.visibility != visible) tvStatus.visibility = visible
        emptyView.setEmptyVisible(!loading && items.isEmpty())
        // 首次拿到列表时把焦点落到当前播放那一行，方便直接上下浏览
        if (!initialFocusDone && items.isNotEmpty()) {
            initialFocusDone = true
            val currentPos = items.indexOfFirst { it.index == PlayQueueStore.first }.coerceAtLeast(0)
            focusPosition(currentPos)
        } else if (items.isNotEmpty()) {
            val focused = queueList.findFocus()
            val headerFocus = isHeaderButtonFocused()
            if (focused === queueList || (focused == null && !headerFocus)) {
                // 刷新后焦点丢了就补回原来那一首，找不到再按位置兜底（焦点在顶部按钮上时不要抢回来）
                val byIndex = items.indexOfFirst { it.index == focusedQueueIndex }
                val restore = if (byIndex >= 0) byIndex else focusedPos.coerceIn(0, items.lastIndex)
                focusPosition(restore)
            }
        }
    }

    /** 当前有焦点的行；焦点不在行上时沿用上次的行，再不行就回到当前播放行 */
    private fun focusedPosition(): Int {
        val focused = queueList.findFocus()
        if (focused != null && focused !== queueList) {
            val position = queueList.getChildAdapterPosition(focused)
            if (position != RecyclerView.NO_POSITION) {
                focusedPos = position
                focusedQueueIndex = items[position].index
                return position
            }
        }
        if (focusedPos in items.indices) return focusedPos
        return items.indexOfFirst { it.index == PlayQueueStore.first }.coerceAtLeast(0)
    }

    private fun focusPosition(position: Int) {
        if (items.isEmpty()) return
        val target = position.coerceIn(0, items.lastIndex)
        focusedPos = target
        focusedQueueIndex = items[target].index
        if (requestRowFocus(target)) return
        queueList.scrollToPosition(target)
        queueList.post {
            if (isFinishing) return@post
            if (!requestRowFocus(target)) queueList.requestFocus()
        }
    }

    private fun requestRowFocus(position: Int): Boolean {
        val holder = queueList.findViewHolderForAdapterPosition(position) ?: return false
        return holder.itemView.requestFocus()
    }

    /** 左右键：按一屏的行数翻页，焦点跟着落到新一屏里相对位置相同的行 */
    private fun pageQueue(direction: Int) {
        if (items.isEmpty() || queueList.height <= 0) return
        val viewport = (queueList.height - queueList.paddingTop - queueList.paddingBottom).coerceAtLeast(1)
        val rowHeight = rowHeightPx().coerceAtLeast(1)
        val rowsPerPage = maxOf(1, viewport / rowHeight)
        val current = focusedPosition().coerceIn(0, items.lastIndex)
        val target = (current + direction * rowsPerPage).coerceIn(0, items.lastIndex)
        queueList.scrollBy(0, direction * viewport)
        focusedPos = target
        focusedQueueIndex = items[target].index
        if (!requestRowFocus(target)) {
            queueList.post {
                if (isFinishing) return@post
                if (!requestRowFocus(target)) {
                    queueList.scrollToPosition(target)
                    queueList.post {
                        if (!isFinishing) requestRowFocus(target)
                    }
                }
            }
        }
        if (direction > 0 && target >= items.lastIndex) PlayQueueStore.loadMore()
    }

    private fun rowHeightPx(): Int {
        for (i in 0 until queueList.childCount) {
            val child = queueList.getChildAt(i)
            val lp = child.layoutParams as? ViewGroup.MarginLayoutParams
            val height = child.height + (lp?.topMargin ?: 0) + (lp?.bottomMargin ?: 0)
            if (height > 0) return height
        }
        return 0
    }

    private fun jumpFocusedItem() {
        if (items.isEmpty()) return
        val position = focusedPosition()
        val item = items.getOrNull(position) ?: return
        focusedPos = position
        focusedQueueIndex = item.index
        PlayQueueStore.jump(item.index)
        queueList.scrollToPosition(0)
    }
}
