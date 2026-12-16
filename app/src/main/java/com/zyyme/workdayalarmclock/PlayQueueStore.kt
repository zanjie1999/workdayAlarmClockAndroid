package com.zyyme.workdayalarmclock

import android.os.Handler
import android.os.Looper
import java.util.TreeMap

/** 待播放列表的一行（index 是 Go 队列版本内的绝对下标） */
data class PlayQueueItem(val index: Int, val name: String)

/**
 * 待播放列表客户端状态：走 Go 的 stdin/stdout 管道拉取（qlist / qjump），
 * Go 不主动推送，所以列表可见时由这里按页请求、切歌时防抖刷新。
 *
 * 协议（Go 侧 command/command.go）：
 *   发送  qlist <rev> <start>     拉一页（固定最多 15 条），rev 不知道传 0
 *   发送  qjump <rev> <index>     点了某一行
 *   回复  QLIST <rev> <first> <total>
 *         QITEM <index> <名字直到行尾>   ×0~15
 *         QEND <rev>
 *         QJUMP OK|FAIL <rev> <first> <total>
 */
object PlayQueueStore {
    interface Listener {
        fun onQueueChanged()
    }

    /** 当前播放 + 剩余已加载不足这么多条时，后面还有就补一页 */
    private const val LOW_ROWS = 10
    private const val REFRESH_DEBOUNCE_MS = 180L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = ArrayList<Listener>()
    private val itemsByIndex = TreeMap<Int, PlayQueueItem>()

    @Volatile
    var rev = 0
        private set

    @Volatile
    var first = 0
        private set

    @Volatile
    var total = 0
        private set

    @Volatile
    var loading = false
        private set

    /** 列表是否正显示（决定要不要请求/刷新） */
    @Volatile
    var active = false
        private set

    private val refreshRunnable = Runnable { requestRefreshNow() }

    fun addListener(l: Listener) {
        if (!listeners.contains(l)) listeners.add(l)
    }

    fun removeListener(l: Listener) {
        listeners.remove(l)
    }

    /** 列表展开/遮罩打开时置 true（立刻拉第一页）；收起时置 false */
    fun setActive(open: Boolean) {
        active = open
        mainHandler.removeCallbacks(refreshRunnable)
        if (open) {
            requestRefreshNow()
        } else {
            loading = false
        }
    }

    /**
     * 收到 Go 的播放状态行（ECHO/PLAY/STOP 等）时调一下：
     * 列表开着就防抖刷新，把高亮和行数与实际播放对齐（Go 不再推送）。
     */
    fun onPlaybackChanged() {
        if (!active) return
        mainHandler.removeCallbacks(refreshRunnable)
        mainHandler.postDelayed(refreshRunnable, REFRESH_DEBOUNCE_MS)
    }

    private fun requestRefreshNow() {
        if (!active || loading) return
        sendList(rev, 0)
    }

    /** 滚到底 / 行数不够时补一页 15 条 */
    fun loadMore() {
        if (!active || loading) return
        val last = synchronized(this) { if (itemsByIndex.isEmpty()) -1 else itemsByIndex.lastKey() }
        if (last >= 0 && last + 1 >= total) return
        val start = if (last >= 0) last + 1 else first
        sendList(rev, start)
    }

    /** 点了某一行：之后状态以 QJUMP 回复为准 */
    fun jump(index: Int) {
        if (!active) return
        MeService.me?.sendQueueCommand("qjump $rev $index")
    }

    private fun sendList(useRev: Int, start: Int) {
        loading = true
        notifyChanged()
        if (MeService.me?.sendQueueCommand("qlist $useRev $start") != true) {
            loading = false
            notifyChanged()
        }
    }

    /** 由 MeService.checkAction 在管道线程调用，解析 QLIST/QITEM/QEND/QJUMP */
    fun onLine(line: String) {
        if (line.startsWith("QLIST ")) {
            val parts = line.split(Regex("\\s+"))
            val newRev = parts.getOrNull(1)?.toIntOrNull() ?: return
            val newFirst = parts.getOrNull(2)?.toIntOrNull() ?: return
            val newTotal = parts.getOrNull(3)?.toIntOrNull() ?: return
            synchronized(this) {
                if (newRev != rev) {
                    itemsByIndex.clear()
                    rev = newRev
                }
                first = newFirst
                total = newTotal
                pruneLocked()
            }
        } else if (line.startsWith("QITEM ")) {
            val rest = line.substring(6)
            val sp = rest.indexOf(' ')
            val idx = (if (sp >= 0) rest.substring(0, sp) else rest).trim().toIntOrNull() ?: return
            val name = if (sp >= 0) rest.substring(sp + 1) else ""
            synchronized(this) {
                if (idx >= first) itemsByIndex[idx] = PlayQueueItem(idx, name)
            }
        } else if (line.startsWith("QEND")) {
            loading = false
            notifyChanged()
            ensureEnoughRows()
        } else if (line.startsWith("QJUMP ")) {
            val parts = line.split(Regex("\\s+"))
            if (parts.size < 5) return
            val newRev = parts[2].toIntOrNull() ?: return
            val newFirst = parts[3].toIntOrNull() ?: return
            val newTotal = parts[4].toIntOrNull() ?: return
            synchronized(this) {
                if (newRev != rev) {
                    itemsByIndex.clear()
                    rev = newRev
                }
                first = newFirst
                total = newTotal
                pruneLocked()
            }
            notifyChanged()
            ensureEnoughRows()
        }
    }

    private fun pruneLocked() {
        val it = itemsByIndex.keys.iterator()
        while (it.hasNext()) {
            if (it.next() < first) it.remove() else break
        }
    }

    /** 当前播放 + 剩余已加载不足 LOW_ROWS 条、后面还有，就再拉一页 15 条 */
    private fun ensureEnoughRows() {
        if (!active || loading) return
        val count: Int
        val hasMore: Boolean
        synchronized(this) {
            count = itemsByIndex.size
            val last = if (itemsByIndex.isEmpty()) -1 else itemsByIndex.lastKey()
            hasMore = last >= 0 && last + 1 < total
        }
        if (hasMore && count < LOW_ROWS) loadMore()
    }

    fun items(): List<PlayQueueItem> = synchronized(this) { ArrayList(itemsByIndex.values) }

    private fun notifyChanged() {
        mainHandler.post {
            val snapshot = ArrayList(listeners)
            for (l in snapshot) l.onQueueChanged()
        }
    }
}
