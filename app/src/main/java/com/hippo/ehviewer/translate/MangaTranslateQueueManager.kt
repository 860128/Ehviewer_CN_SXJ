package com.hippo.ehviewer.translate

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.hippo.ehviewer.Settings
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
 * 1) 持久化待上传/待翻译本子 GID 队列（pending_gids）与已托管给电脑的队列（pc_active_gids）；
 * 2) 维护内存级已译页数缓存（下载列表滚动绑定零磁盘 IO）；
 * 3) 阅读器翻译优先让路信号（readerActiveCount > 0 时路线 A 后台服务暂停让行）；
 * 4) 唤醒或打开下载页时自动同步电脑端队列状态并拉回已完成的译图。
 */
object MangaTranslateQueueManager {

    enum class TaskState {
        IDLE,
        QUEUED,
        UPLOADING_TO_PC,
        PC_PROCESSING,
        PULLING_FROM_PC,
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
    private const val KEY_PC_ACTIVE_GIDS = "pc_active_gids"
    private const val KEY_LAST_PAUSE_REASON = "last_pause_reason"
    private const val PC_SYNC_DEBOUNCE_MS = 10_000L

    private val queueLock = Any()
    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }
    private val listeners = CopyOnWriteArraySet<Listener>()
    private val translatedCountCache = ConcurrentHashMap<String, Int>()
    private val loadingKeys = Collections.synchronizedSet(HashSet<String>())
    private val gidToGalleryKey = ConcurrentHashMap<Long, String>()
    private val liveStates = ConcurrentHashMap<Long, LiveProgress>()
    private val readerActiveCount = AtomicInteger(0)
    private val serviceRunning = AtomicBoolean(false)
    private val pcSyncInFlight = AtomicBoolean(false)

    @Volatile
    private var lastPcSyncMs: Long = 0L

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
        val pcActiveCount = getPcActiveGids(context).size
        val pauseReason = getLastPauseReason(context)
        if (!serviceRunning.get() && pendingCount == 0 && pcActiveCount == 0) {
            return null
        }
        val live = if (active > 0) liveStates[active] else null
        return when {
            serviceRunning.get() && live != null && live.state == TaskState.PAUSED_FOR_READER ->
                "阅读优先暂停：$activeTitle（剩余 $pendingCount 本）"
            serviceRunning.get() && live != null && live.state == TaskState.UPLOADING_TO_PC ->
                "正在上传原图至电脑：$activeTitle（${live.translatedCount}/${maxOf(live.totalPages, live.translatedCount)} 页，待传 $pendingCount 本）"
            serviceRunning.get() && live != null && live.state == TaskState.PULLING_FROM_PC ->
                "正在拉回已完成译图：$activeTitle（${live.translatedCount}/${maxOf(live.totalPages, live.translatedCount)} 页）"
            pcActiveCount > 0 ->
                "电脑队列翻译中（可锁屏/断开）：$pcActiveCount 本处理中" +
                    if (pendingCount > 0) "，另 $pendingCount 本待上传" else ""
            serviceRunning.get() && active > 0 && live != null ->
                "正在翻译：$activeTitle（${live.translatedCount}/${maxOf(live.totalPages, live.translatedCount)} 页，队列 $pendingCount 本）"
            serviceRunning.get() ->
                "后台翻译准备中（队列 $pendingCount 本）"
            pendingCount > 0 -> {
                val base = "队列已暂停：剩余 $pendingCount 本待翻译"
                if (!pauseReason.isNullOrBlank()) "$base\n原因：$pauseReason" else base
            }
            else -> null
        }
    }

    fun setLastPauseReason(context: Context, reason: String?) {
        val prefs = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        if (reason.isNullOrBlank()) {
            prefs.edit().remove(KEY_LAST_PAUSE_REASON).apply()
        } else {
            prefs.edit().putString(KEY_LAST_PAUSE_REASON, reason.trim()).apply()
        }
    }

    fun getLastPauseReason(context: Context): String? {
        val prefs = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_LAST_PAUSE_REASON, null)?.takeIf { it.isNotBlank() }
    }

    @JvmStatic
    fun getAllTrackedGids(context: Context?): List<Long> {
        if (context == null) return emptyList()
        val pending = getQueuedGids(context)
        val pcActive = getPcActiveGids(context)
        val liveActive = liveStates.entries
            .filter { (_, lp) ->
                lp.state == TaskState.QUEUED ||
                    lp.state == TaskState.UPLOADING_TO_PC ||
                    lp.state == TaskState.PC_PROCESSING ||
                    lp.state == TaskState.PULLING_FROM_PC ||
                    lp.state == TaskState.TRANSLATING ||
                    lp.state == TaskState.PAUSED_FOR_READER ||
                    lp.state == TaskState.FAILED
            }
            .map { it.key }
        return mergeTrackedGidLists(pending, pcActive, liveActive)
    }

    internal fun mergeTrackedGidLists(
        pending: Collection<Long>,
        pcActive: Collection<Long>,
        liveActive: Collection<Long>
    ): List<Long> {
        val result = ArrayList<Long>()
        val seen = HashSet<Long>()
        for (source in listOf(pending, pcActive, liveActive)) {
            for (gid in source) {
                if (gid > 0L && seen.add(gid)) {
                    result.add(gid)
                }
            }
        }
        return result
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
            val effectiveCount = if (live.state == TaskState.PC_PROCESSING || live.state == TaskState.UPLOADING_TO_PC) {
                maxOf(cachedCount, live.translatedCount)
            } else {
                maxOf(cachedCount, live.translatedCount)
            }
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
            val existing = readGidListLocked(context, KEY_PENDING_GIDS).toMutableList()
            val newlyAdded = mergeQueueLists(existing, gids)
            if (newlyAdded.isNotEmpty()) {
                writeGidListLocked(context, KEY_PENDING_GIDS, existing)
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
        val pcGids = getPcActiveGids(context)
        for (gid in pcGids) {
            liveStates.putIfAbsent(gid, LiveProgress(state = TaskState.PC_PROCESSING))
        }
    }

    fun peekNextGid(context: Context): Long? = synchronized(queueLock) {
        readGidListLocked(context, KEY_PENDING_GIDS).firstOrNull()
    }

    fun popCompletedGid(context: Context, gid: Long) {
        synchronized(queueLock) {
            val next = readGidListLocked(context, KEY_PENDING_GIDS).filter { it != gid }
            writeGidListLocked(context, KEY_PENDING_GIDS, next)
        }
        notifyListeners(gid)
    }

    fun addPcActiveGid(context: Context, gid: Long) {
        if (gid <= 0L) return
        synchronized(queueLock) {
            val existing = readGidListLocked(context, KEY_PC_ACTIVE_GIDS).toMutableList()
            if (mergeQueueLists(existing, listOf(gid)).isNotEmpty()) {
                writeGidListLocked(context, KEY_PC_ACTIVE_GIDS, existing)
            }
        }
        notifyListeners(gid)
    }

    fun removePcActiveGid(context: Context, gid: Long) {
        synchronized(queueLock) {
            val next = readGidListLocked(context, KEY_PC_ACTIVE_GIDS).filter { it != gid }
            writeGidListLocked(context, KEY_PC_ACTIVE_GIDS, next)
        }
        notifyListeners(gid)
    }

    fun clearPcActiveGids(context: Context) {
        synchronized(queueLock) {
            writeGidListLocked(context, KEY_PC_ACTIVE_GIDS, emptyList())
        }
        for ((gid, lp) in liveStates.entries) {
            if (lp.state == TaskState.PC_PROCESSING || lp.state == TaskState.UPLOADING_TO_PC || lp.state == TaskState.PULLING_FROM_PC) {
                liveStates.remove(gid)
            }
        }
        notifyListeners(-1L)
    }

    fun getPcActiveGids(context: Context): List<Long> = synchronized(queueLock) {
        readGidListLocked(context, KEY_PC_ACTIVE_GIDS)
    }

    fun removeGids(context: Context, gids: Collection<Long>) {
        if (gids.isEmpty()) return
        val gidSet = gids.toHashSet()
        synchronized(queueLock) {
            val nextPending = readGidListLocked(context, KEY_PENDING_GIDS).filter { it !in gidSet }
            writeGidListLocked(context, KEY_PENDING_GIDS, nextPending)
            val nextPc = readGidListLocked(context, KEY_PC_ACTIVE_GIDS).filter { it !in gidSet }
            writeGidListLocked(context, KEY_PC_ACTIVE_GIDS, nextPc)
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
            writeGidListLocked(context, KEY_PENDING_GIDS, emptyList())
        }
        for ((gid, lp) in liveStates.entries) {
            if (lp.state == TaskState.QUEUED || lp.state == TaskState.UPLOADING_TO_PC) {
                liveStates.remove(gid)
            }
        }
        notifyListeners(-1L)
    }

    fun getQueuedGids(context: Context): List<Long> = synchronized(queueLock) {
        readGidListLocked(context, KEY_PENDING_GIDS)
    }

    fun getCachedGalleryKey(gid: Long): String? = gidToGalleryKey[gid]

    fun onServiceStarted() {
        serviceRunning.set(true)
        notifyListeners(-1L)
    }

    fun onServiceStopped(context: Context) {
        serviceRunning.set(false)
        activeGid = -1L
        activeTitle = ""
        val queuedSet = getQueuedGids(context).toHashSet()
        val pcActiveSet = getPcActiveGids(context).toHashSet()
        for ((gid, lp) in liveStates.entries) {
            when (lp.state) {
                TaskState.TRANSLATING, TaskState.PAUSED_FOR_READER, TaskState.UPLOADING_TO_PC -> {
                    liveStates[gid] = when {
                        gid in pcActiveSet -> lp.copy(state = TaskState.PC_PROCESSING, currentPage = -1)
                        gid in queuedSet -> lp.copy(state = TaskState.QUEUED, currentPage = -1)
                        else -> lp.copy(state = TaskState.IDLE, currentPage = -1)
                    }
                }
                TaskState.PULLING_FROM_PC -> {
                    if (gid in pcActiveSet) {
                        liveStates[gid] = lp.copy(state = TaskState.PC_PROCESSING, currentPage = -1)
                    }
                }
                else -> {}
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
        activeGid = gid
        gidToGalleryKey[gid] = galleryKey
        if (state != TaskState.UPLOADING_TO_PC && state != TaskState.PC_PROCESSING) {
            translatedCountCache[galleryKey] = translatedCount
        }
        liveStates[gid] = LiveProgress(
            state = state,
            currentPage = currentPage,
            totalPages = totalPages,
            translatedCount = translatedCount
        )
        notifyListeners(gid)
    }

    fun setActiveMeta(gid: Long, title: String) {
        activeGid = gid
        activeTitle = title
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

    /**
     * 轻量检查电脑端队列状态（10s 防抖），更新卡片进度并在有可拉回译图时自动触发 MangaTranslateService.syncPcResults。
     */
    @JvmOverloads
    @JvmStatic
    fun syncPcJobsFromServerAsync(
        context: Context?,
        force: Boolean = false,
        onComplete: ((String?) -> Unit)? = null
    ) {
        if (context == null) {
            onComplete?.invoke(null)
            return
        }
        val savedServerUrl = MangaTranslateClient.normalizeServerUrl(Settings.getTranslateServerUrl())
        val hasLocalWork = getPcActiveGids(context).isNotEmpty() || getQueuedGids(context).isNotEmpty()
        if (savedServerUrl.isEmpty() && !force && !hasLocalWork) {
            onComplete?.invoke(null)
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (!force && (now - lastPcSyncMs) < PC_SYNC_DEBOUNCE_MS) {
            onComplete?.invoke(null)
            return
        }
        if (!pcSyncInFlight.compareAndSet(false, true)) {
            onComplete?.invoke(null)
            return
        }
        lastPcSyncMs = now
        val appCtx = context.applicationContext
        IoThreadPoolExecutor.instance.execute {
            var summary: String? = null
            try {
                val shouldDiscover = force || hasLocalWork || savedServerUrl.isEmpty()
                val resolved = if (shouldDiscover) {
                    MangaTranslateDiscovery.resolveOrDiscoverServer(
                        currentRawUrl = savedServerUrl,
                        autoSave = true,
                        timeoutMs = if (force) 2400 else 1600
                    )
                } else {
                    MangaTranslateDiscovery.ResolveResult(
                        url = savedServerUrl,
                        health = MangaTranslateClient.checkHealthFast(savedServerUrl),
                        rediscovered = false
                    )
                }
                val serverUrl = resolved.url
                val health = resolved.health
                val rediscoveredPrefix = if (resolved.rediscovered) {
                    "已自动切换到新地址 ${serverUrl.removePrefix("http://").removePrefix("https://")} · "
                } else {
                    ""
                }
                if (!health.reachable || !health.queueSupported) {
                    summary = if (force) {
                        if (!health.reachable) {
                            health.errorMessage ?: "暂时无法连接电脑翻译服务"
                        } else {
                            "电脑端版本较旧，不支持队列同步"
                        }
                    } else null
                    return@execute
                }
                setLastPauseReason(appCtx, null)
                val jobs = MangaTranslateClient.listPcJobs(serverUrl)
                val store = MangaTranslationStore(appCtx)
                val pcGidsOnServer = HashSet<Long>()
                var needSyncPull = false
                var readyPagesCount = 0

                for (job in jobs) {
                    val gid = resolveGidForPcJob(job)
                    if (gid <= 0L) continue
                    val key = job.galleryKey.ifBlank { MangaTranslationStore.buildGalleryKey(gid, null, null) }
                    gidToGalleryKey[gid] = key
                    val unpulled = job.donePages.count { p ->
                        !store.hasCompleteTranslatedPage(key, p)
                    }
                    readyPagesCount += unpulled
                    val total = maxOf(job.totalPages, job.uploadedPages.size, job.donePages.size)
                    when (job.status) {
                        "queued", "running", "uploading" -> {
                            pcGidsOnServer.add(gid)
                            addPcActiveGid(appCtx, gid)
                            val st = if (unpulled > 0) TaskState.PULLING_FROM_PC else TaskState.PC_PROCESSING
                            liveStates[gid] = LiveProgress(
                                state = st,
                                currentPage = -1,
                                totalPages = total,
                                translatedCount = job.donePages.size
                            )
                            if (unpulled > 0) needSyncPull = true
                        }
                        "completed" -> {
                            if (unpulled > 0) {
                                pcGidsOnServer.add(gid)
                                addPcActiveGid(appCtx, gid)
                                liveStates[gid] = LiveProgress(
                                    state = TaskState.PULLING_FROM_PC,
                                    currentPage = -1,
                                    totalPages = total,
                                    translatedCount = job.donePages.size
                                )
                                needSyncPull = true
                            } else {
                                // Already pulled locally; let sync service clean up server copy.
                                needSyncPull = true
                            }
                        }
                        "failed" -> {
                            if (unpulled > 0) needSyncPull = true
                            liveStates[gid] = LiveProgress(
                                state = TaskState.FAILED,
                                currentPage = -1,
                                totalPages = total,
                                translatedCount = job.donePages.size,
                                errorMessage = job.lastError
                            )
                        }
                    }
                }

                // Clean up stale local pc_active_gids that no longer exist on PC
                for (localGid in getPcActiveGids(appCtx)) {
                    if (localGid !in pcGidsOnServer) {
                        removePcActiveGid(appCtx, localGid)
                        val cur = liveStates[localGid]
                        if (cur != null && (cur.state == TaskState.PC_PROCESSING || cur.state == TaskState.PULLING_FROM_PC)) {
                            liveStates.remove(localGid)
                        }
                    }
                }

                notifyListeners(-1L)

                if (needSyncPull && !isRunning()) {
                    MangaTranslateService.syncPcResults(appCtx)
                }

                summary = rediscoveredPrefix + when {
                    jobs.isEmpty() -> "电脑端当前无待同步任务"
                    needSyncPull && readyPagesCount > 0 -> "发现 $readyPagesCount 页已完成译图，正在自动拉回…"
                    pcGidsOnServer.isNotEmpty() -> "电脑队列正在处理 ${pcGidsOnServer.size} 本漫画"
                    else -> "电脑端 ${jobs.size} 本任务已全部同步完毕"
                }
            } catch (e: Exception) {
                summary = if (force) "同步失败：${e.message ?: e.javaClass.simpleName}" else null
            } finally {
                pcSyncInFlight.set(false)
                if (onComplete != null) {
                    val msg = summary
                    mainHandler.post { onComplete(msg) }
                }
            }
        }
    }

    internal fun resolveGidForPcJob(job: MangaTranslateClient.PcJobInfo): Long {
        if (job.gid > 0L) return job.gid
        val fromKey = parseGidFromGalleryKey(job.galleryKey)
        if (fromKey > 0L) return fromKey
        return findGidByKey(job.galleryKey)
    }

    internal fun parseGidFromGalleryKey(galleryKey: String?): Long {
        if (galleryKey.isNullOrBlank()) return -1L
        if (!galleryKey.startsWith("eh_")) return -1L
        return galleryKey.removePrefix("eh_").toLongOrNull() ?: -1L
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

    private fun readGidListLocked(context: Context, key: String): List<Long> {
        val prefs = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        return decodeGidList(prefs.getString(key, null))
    }

    private fun writeGidListLocked(context: Context, key: String, gids: List<Long>) {
        val prefs = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(key, encodeGidList(gids)).apply()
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
