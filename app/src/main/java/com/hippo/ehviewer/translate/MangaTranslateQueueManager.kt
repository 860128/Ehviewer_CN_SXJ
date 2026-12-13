package com.hippo.ehviewer.translate

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.hippo.ehviewer.client.data.GalleryInfo
import com.hippo.ehviewer.dao.DownloadInfo
import com.hippo.util.IoThreadPoolExecutor
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 后台 AI 批量翻译队列与进度协调器：
 * 1) 持久化待翻译本子 GID 队列（杀进程后可续译）；
 * 2) 维护内存级已译页数缓存（下载列表滚动绑定零磁盘 IO）；
 * 3) 阅读器翻译优先让路信号（readerActiveCount > 0 时后台服务暂停让行）。
 */
object MangaTranslateQueueManager {

    enum class TaskState {
        IDLE,
        QUEUED,
        TRANSLATING,
        PAUSED_FOR_READER,
        DONE,
        FAILED
    }

    data class ProgressSnapshot(
        val translatedCount: Int,
        val totalPages: Int,
        val state: TaskState,
        val currentPage: Int = -1,
        val errorMessage: String? = null
    )

    data class LiveProgress(
        val state: TaskState,
        val currentPage: Int = -1,
        val totalPages: Int = 0,
        val translatedCount: Int = 0,
        val errorMessage: String? = null
    )

    interface Listener {
        fun onTranslateStateChanged(gid: Long)
    }

    private const val PREF_NAME = "manga_translate_queue"
    private const val KEY_PENDING_GIDS = "pending_gids"

    private val queueLock = Any()
    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }
    private val listeners = CopyOnWriteArraySet<Listener>()
    private val translatedCountCache = ConcurrentHashMap<String, Int>()
    private val loadingKeys = Collections.synchronizedSet(HashSet<String>())
    private val gidToGalleryKey = ConcurrentHashMap<Long, String>()
    private val liveStates = ConcurrentHashMap<Long, LiveProgress>()
    private val readerActiveCount = AtomicInteger(0)
    private val serviceRunning = AtomicBoolean(false)

    @Volatile
    private var activeGid: Long = -1L

    @Volatile
    private var activeTitle: String = ""

    fun addListener(listener: Listener) {
        listeners.add(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun acquireReaderPriority() {
        readerActiveCount.incrementAndGet()
    }

    fun releaseReaderPriority() {
        while (true) {
            val cur = readerActiveCount.get()
            if (cur <= 0) {
                return
            }
            if (readerActiveCount.compareAndSet(cur, cur - 1)) {
                return
            }
        }
    }

    fun isReaderBusy(): Boolean = readerActiveCount.get() > 0

    fun isRunning(): Boolean = serviceRunning.get()

    fun getCurrentStatusSummary(context: Context): String? {
        val active = activeGid
        val pendingCount = getQueuedGids(context).size
        if (!serviceRunning.get() && pendingCount == 0) {
            return null
        }
        val live = if (active > 0) liveStates[active] else null
        return when {
            serviceRunning.get() && live != null && live.state == TaskState.PAUSED_FOR_READER ->
                "阅读优先暂停：$activeTitle（剩余 $pendingCount 本）"
            serviceRunning.get() && active > 0 && live != null ->
                "正在翻译：$activeTitle（${live.translatedCount}/${maxOf(live.totalPages, live.translatedCount)} 页，队列 $pendingCount 本）"
            serviceRunning.get() ->
                "后台翻译准备中（队列 $pendingCount 本）"
            pendingCount > 0 ->
                "队列已暂停：剩余 $pendingCount 本待翻译"
            else -> null
        }
    }

    fun resolveGalleryKey(info: DownloadInfo): String {
        val uri = info.archiveUri
        return if (!uri.isNullOrBlank() && uri.startsWith("content://", ignoreCase = true)) {
            MangaTranslationStore.buildGalleryKey(-1L, null, uri)
        } else {
            MangaTranslationStore.buildGalleryKey(info.gid, null, null)
        }
    }

    fun resolveTotalPages(info: DownloadInfo, spiderPages: Int): Int {
        return when {
            spiderPages > 0 -> spiderPages
            info.total > 0 -> info.total
            info.pages > 0 -> info.pages
            else -> 0
        }
    }

    fun getTranslatedCountCached(context: Context, galleryKey: String): Int {
        translatedCountCache[galleryKey]?.let { return it }
        if (loadingKeys.add(galleryKey)) {
            val appCtx = context.applicationContext
            IoThreadPoolExecutor.instance.execute {
                try {
                    val count = MangaTranslationStore(appCtx).countTranslatedPages(galleryKey)
                    translatedCountCache[galleryKey] = count
                    notifyListeners(-1L)
                } finally {
                    loadingKeys.remove(galleryKey)
                }
            }
        }
        return 0
    }

    fun notifyStoreChanged(context: Context, galleryKey: String, gid: Long = -1L) {
        val appCtx = context.applicationContext
        if (gid > 0L) {
            gidToGalleryKey[gid] = galleryKey
        }
        IoThreadPoolExecutor.instance.execute {
            val count = MangaTranslationStore(appCtx).countTranslatedPages(galleryKey)
            translatedCountCache[galleryKey] = count
            val resolvedGid = if (gid > 0L) gid else findGidByKey(galleryKey)
            notifyListeners(resolvedGid)
        }
    }

    fun getSnapshot(context: Context, info: DownloadInfo, spiderPages: Int): ProgressSnapshot {
        val key = resolveGalleryKey(info)
        gidToGalleryKey[info.gid] = key
        val cachedCount = getTranslatedCountCached(context, key)
        val totalPages = resolveTotalPages(info, spiderPages)
        val live = liveStates[info.gid]
        if (live != null) {
            val effectiveCount = maxOf(cachedCount, live.translatedCount)
            val effectiveTotal = if (live.totalPages > 0) live.totalPages else totalPages
            return ProgressSnapshot(
                translatedCount = effectiveCount,
                totalPages = effectiveTotal,
                state = live.state,
                currentPage = live.currentPage,
                errorMessage = live.errorMessage
            )
        }
        val state = if (cachedCount > 0 && totalPages > 0 && cachedCount >= totalPages) {
            TaskState.DONE
        } else {
            TaskState.IDLE
        }
        return ProgressSnapshot(
            translatedCount = cachedCount,
            totalPages = totalPages,
            state = state
        )
    }

    fun enqueue(context: Context, gids: Collection<Long>): Int {
        val added = synchronized(queueLock) {
            val existing = readQueueLocked(context).toMutableList()
            val newlyAdded = mergeQueueLists(existing, gids)
            if (newlyAdded.isNotEmpty()) {
                writeQueueLocked(context, existing)
                for (gid in newlyAdded) {
                    val cur = liveStates[gid]
                    if (cur == null || cur.state == TaskState.IDLE || cur.state == TaskState.DONE || cur.state == TaskState.FAILED) {
                        liveStates[gid] = LiveProgress(state = TaskState.QUEUED)
                    }
                }
            }
            newlyAdded.size
        }
        if (added > 0) {
            notifyListeners(-1L)
        }
        return added
    }

    fun restorePendingStates(context: Context) {
        val gids = getQueuedGids(context)
        for (gid in gids) {
            liveStates.putIfAbsent(gid, LiveProgress(state = TaskState.QUEUED))
        }
    }

    fun peekNextGid(context: Context): Long? = synchronized(queueLock) {
        readQueueLocked(context).firstOrNull()
    }

    fun popCompletedGid(context: Context, gid: Long) {
        synchronized(queueLock) {
            val next = readQueueLocked(context).filter { it != gid }
            writeQueueLocked(context, next)
        }
        notifyListeners(gid)
    }

    fun removeGids(context: Context, gids: Collection<Long>) {
        if (gids.isEmpty()) return
        val gidSet = gids.toHashSet()
        synchronized(queueLock) {
            val next = readQueueLocked(context).filter { it !in gidSet }
            writeQueueLocked(context, next)
        }
        for (gid in gidSet) {
            liveStates.remove(gid)
        }
        notifyListeners(-1L)
    }

    @JvmStatic
    fun deleteTranslationsForDownloadsAsync(context: Context?, infos: Collection<DownloadInfo?>?) {
        if (context == null || infos.isNullOrEmpty()) return
        val keys = LinkedHashSet<String>()
        for (info in infos) {
            if (info == null) continue
            keys.add(resolveGalleryKey(info))
            if (info.gid > 0L) {
                keys.add(MangaTranslationStore.buildGalleryKey(info.gid, null, null))
            }
            liveStates.remove(info.gid)
            gidToGalleryKey.remove(info.gid)
        }
        if (keys.isEmpty()) return
        for (key in keys) {
            translatedCountCache.remove(key)
        }
        val appCtx = context.applicationContext
        IoThreadPoolExecutor.instance.execute {
            val store = MangaTranslationStore(appCtx)
            for (key in keys) {
                store.deleteGallery(key)
            }
            notifyListeners(-1L)
        }
    }

    @JvmStatic
    fun deleteTranslationsForGalleryInfoAsync(context: Context?, info: GalleryInfo?) {
        if (context == null || info == null || info.gid <= 0L) return
        val key = MangaTranslationStore.buildGalleryKey(info.gid, null, null)
        translatedCountCache.remove(key)
        liveStates.remove(info.gid)
        gidToGalleryKey.remove(info.gid)
        val appCtx = context.applicationContext
        val gid = info.gid
        IoThreadPoolExecutor.instance.execute {
            MangaTranslationStore(appCtx).deleteGallery(key)
            notifyListeners(gid)
        }
    }

    fun clearQueue(context: Context) {
        synchronized(queueLock) {
            writeQueueLocked(context, emptyList())
        }
        for ((gid, lp) in liveStates.entries) {
            if (lp.state == TaskState.QUEUED) {
                liveStates.remove(gid)
            }
        }
        notifyListeners(-1L)
    }

    fun getQueuedGids(context: Context): List<Long> = synchronized(queueLock) {
        readQueueLocked(context)
    }

    fun onServiceStarted() {
        serviceRunning.set(true)
        notifyListeners(-1L)
    }

    fun onServiceStopped(context: Context) {
        serviceRunning.set(false)
        activeGid = -1L
        activeTitle = ""
        val queuedSet = getQueuedGids(context).toHashSet()
        for ((gid, lp) in liveStates.entries) {
            if (lp.state == TaskState.TRANSLATING || lp.state == TaskState.PAUSED_FOR_READER) {
                liveStates[gid] = if (gid in queuedSet) {
                    lp.copy(state = TaskState.QUEUED, currentPage = -1)
                } else {
                    lp.copy(state = TaskState.IDLE, currentPage = -1)
                }
            }
        }
        notifyListeners(-1L)
    }

    fun onGalleryStarted(gid: Long, galleryKey: String, title: String, translatedCount: Int, totalPages: Int) {
        activeGid = gid
        activeTitle = title
        gidToGalleryKey[gid] = galleryKey
        translatedCountCache[galleryKey] = translatedCount
        liveStates[gid] = LiveProgress(
            state = TaskState.TRANSLATING,
            currentPage = -1,
            totalPages = totalPages,
            translatedCount = translatedCount
        )
        notifyListeners(gid)
    }

    fun onGalleryProgress(
        gid: Long,
        galleryKey: String,
        translatedCount: Int,
        totalPages: Int,
        currentPage: Int,
        state: TaskState
    ) {
        gidToGalleryKey[gid] = galleryKey
        translatedCountCache[galleryKey] = translatedCount
        liveStates[gid] = LiveProgress(
            state = state,
            currentPage = currentPage,
            totalPages = totalPages,
            translatedCount = translatedCount
        )
        notifyListeners(gid)
    }

    fun onGalleryFinished(
        gid: Long,
        galleryKey: String,
        translatedCount: Int,
        totalPages: Int,
        finalState: TaskState,
        errorMessage: String? = null
    ) {
        if (activeGid == gid) {
            activeGid = -1L
            activeTitle = ""
        }
        gidToGalleryKey[gid] = galleryKey
        translatedCountCache[galleryKey] = translatedCount
        if (finalState == TaskState.DONE || finalState == TaskState.FAILED) {
            liveStates[gid] = LiveProgress(
                state = finalState,
                currentPage = -1,
                totalPages = totalPages,
                translatedCount = translatedCount,
                errorMessage = errorMessage
            )
        } else {
            liveStates.remove(gid)
        }
        notifyListeners(gid)
    }

    private fun findGidByKey(galleryKey: String): Long {
        for ((gid, key) in gidToGalleryKey) {
            if (key == galleryKey) return gid
        }
        return -1L
    }

    private fun notifyListeners(gid: Long) {
        if (listeners.isEmpty()) return
        mainHandler.post {
            for (listener in listeners) {
                listener.onTranslateStateChanged(gid)
            }
        }
    }

    private fun readQueueLocked(context: Context): List<Long> {
        val prefs = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        return decodeGidList(prefs.getString(KEY_PENDING_GIDS, null))
    }

    private fun writeQueueLocked(context: Context, gids: List<Long>) {
        val prefs = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_PENDING_GIDS, encodeGidList(gids)).apply()
    }

    internal fun encodeGidList(gids: List<Long>): String {
        return gids.filter { it > 0L }.joinToString(",")
    }

    internal fun decodeGidList(raw: String?): List<Long> {
        if (raw.isNullOrBlank()) return emptyList()
        val result = ArrayList<Long>()
        val seen = HashSet<Long>()
        for (part in raw.split(',')) {
            val gid = part.trim().toLongOrNull() ?: continue
            if (gid > 0L && seen.add(gid)) {
                result.add(gid)
            }
        }
        return result
    }

    internal fun mergeQueueLists(existing: MutableList<Long>, additions: Collection<Long>): List<Long> {
        val seen = existing.toHashSet()
        val added = ArrayList<Long>()
        for (gid in additions) {
            if (gid > 0L && seen.add(gid)) {
                existing.add(gid)
                added.add(gid)
            }
        }
        return added
    }
}
