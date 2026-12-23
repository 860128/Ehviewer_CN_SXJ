package com.hippo.ehviewer.translate

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.BitmapFactory
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.hippo.ehviewer.EhApplication
import com.hippo.ehviewer.R
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.client.EhUtils
import com.hippo.ehviewer.dao.DownloadInfo
import com.hippo.ehviewer.download.DownloadManager
import com.hippo.ehviewer.gallery.A7ZipArchive
import com.hippo.ehviewer.gallery.GalleryProvider2
import com.hippo.ehviewer.spider.SpiderDen
import com.hippo.ehviewer.spider.SpiderInfo
import com.hippo.ehviewer.spider.SpiderQueen
import com.hippo.ehviewer.ui.MainActivity
import com.hippo.ehviewer.ui.scene.download.DownloadsScene
import com.hippo.ehviewer.util.MiuiOptimizationHelper
import com.hippo.lib.yorozuya.IOUtils
import com.hippo.lib.yorozuya.collect.LongList
import com.hippo.scene.StageActivity
import com.hippo.unifile.UniFile
import com.hippo.unifile.UniRandomAccessFile
import com.hippo.util.ExceptionUtils
import com.hippo.util.IoThreadPoolExecutor
import com.hippo.util.NaturalComparator
import okhttp3.Call
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 后台批量 AI 漫画翻译前台服务：
 * - **路线 B（电脑端支持异步队列时优先）**：
 *   快速将整本/多本未译原图推送至电脑任务队列 → 手机可随时锁屏、划掉后台或断网，
 *   电脑 RTX 4070 持久化独立完成 → 手机在线时增量拉回，唤醒/重开下载页自动补拉并清理电脑端副本。
 * - **路线 A（旧版电脑服务自动回退）**：
 *   保留原有的逐页实时请求模式 + 阅读器优先让路。
 */
class MangaTranslateService : Service() {

    private var notifyManager: NotificationManager? = null
    private var channelId: String = ""
    private var progressBuilder: NotificationCompat.Builder? = null
    private var lastNotifyMs: Long = 0L

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val workerRunning = AtomicBoolean(false)
    private val stopRequested = AtomicBoolean(false)
    @Volatile
    private var currentProcessingGid: Long = -1L
    private val removedGids = Collections.synchronizedSet(HashSet<Long>())
    @Volatile
    private var activeCall: Call? = null
    private var workerThread: Thread? = null

    private val retriedPartialKeys = Collections.synchronizedSet(HashSet<String>())

    override fun onCreate() {
        super.onCreate()
        channelId = "$packageName.translate"
        notifyManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val importance = MiuiOptimizationHelper.getRecommendedNotificationImportance()
            val channel = NotificationChannel(
                channelId,
                getString(R.string.translate_service_label),
                importance
            ).apply {
                enableVibration(false)
                setSound(null, null)
                setShowBadge(false)
                description = getString(R.string.translate_service_channel_desc)
            }
            notifyManager?.createNotificationChannel(channel)
        }

        ensureForegroundStarted()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureForegroundStarted()
        val action = intent?.action ?: ACTION_RESUME
        when (action) {
            ACTION_STOP_ALL -> {
                stopRequested.set(true)
                val gidsToCancel = LinkedHashSet<Long>()
                gidsToCancel.addAll(MangaTranslateQueueManager.getQueuedGids(applicationContext))
                gidsToCancel.addAll(MangaTranslateQueueManager.getPcActiveGids(applicationContext))
                if (currentProcessingGid > 0L) gidsToCancel.add(currentProcessingGid)
                MangaTranslateQueueManager.clearQueue(applicationContext)
                MangaTranslateQueueManager.clearPcActiveGids(applicationContext)
                cancelRemotePcJobsAsync(gidsToCancel, deleteAfterCancel = true)
                activeCall?.cancel()
                activeCall = null
                if (!workerRunning.get()) {
                    stopForegroundAndSelf()
                }
            }
            ACTION_REMOVE_GIDS -> {
                val gids = readGidsExtra(intent)
                if (gids.isNotEmpty()) {
                    removedGids.addAll(gids)
                    MangaTranslateQueueManager.removeGids(applicationContext, gids)
                    cancelRemotePcJobsAsync(gids, deleteAfterCancel = true)
                    if (currentProcessingGid in gids) {
                        activeCall?.cancel()
                    }
                }
                if (!workerRunning.get() &&
                    MangaTranslateQueueManager.getQueuedGids(applicationContext).isEmpty() &&
                    MangaTranslateQueueManager.getPcActiveGids(applicationContext).isEmpty()
                ) {
                    stopForegroundAndSelf()
                }
            }
            ACTION_ENQUEUE_RANGE -> {
                val gids = readGidsExtra(intent)
                if (gids.isNotEmpty()) {
                    removedGids.removeAll(gids.toSet())
                    stopRequested.set(false)
                    MangaTranslateQueueManager.enqueue(applicationContext, gids)
                }
                ensureWorkerRunning()
            }
            ACTION_SYNC_PC -> {
                stopRequested.set(false)
                MangaTranslateQueueManager.restorePendingStates(applicationContext)
                ensureWorkerRunning()
            }
            ACTION_RESUME -> {
                stopRequested.set(false)
                removedGids.removeAll(MangaTranslateQueueManager.getQueuedGids(applicationContext).toSet())
                MangaTranslateQueueManager.restorePendingStates(applicationContext)
                if (MangaTranslateQueueManager.getQueuedGids(applicationContext).isEmpty() &&
                    MangaTranslateQueueManager.getPcActiveGids(applicationContext).isEmpty()
                ) {
                    stopForegroundAndSelf()
                } else {
                    ensureWorkerRunning()
                }
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        stopRequested.set(true)
        activeCall?.cancel()
        activeCall = null
        workerThread?.interrupt()
        workerThread = null
        releaseStandbyLocks()
        MangaTranslateQueueManager.onServiceStopped(applicationContext)
        notifyManager = null
        progressBuilder = null
        super.onDestroy()
    }

    private fun cancelRemotePcJobsAsync(gids: Collection<Long>, deleteAfterCancel: Boolean) {
        if (gids.isEmpty()) return
        val serverUrl = MangaTranslateClient.normalizeServerUrl(Settings.getTranslateServerUrl())
        if (serverUrl.isEmpty()) return
        val dm = EhApplication.getDownloadManager(applicationContext)
        val jobIds = gids.mapNotNull { gid ->
            val info = dm.getDownloadInfo(gid)
            val key = info?.let { MangaTranslateQueueManager.resolveGalleryKey(it) }
                ?: MangaTranslateQueueManager.getCachedGalleryKey(gid)
                ?: if (gid > 0L) MangaTranslationStore.buildGalleryKey(gid, null, null) else null
            key
        }.distinct()
        if (jobIds.isEmpty()) return
        IoThreadPoolExecutor.instance.execute {
            for (jobId in jobIds) {
                MangaTranslateClient.cancelPcJob(serverUrl, jobId)
                if (deleteAfterCancel) {
                    MangaTranslateClient.deletePcJob(serverUrl, jobId)
                }
            }
        }
    }

    private fun readGidsExtra(intent: Intent?): List<Long> {
        if (intent == null) return emptyList()
        val list = intent.getParcelableExtra<LongList>(KEY_GID_LIST)
        if (list != null) {
            val out = ArrayList<Long>(list.size())
            for (i in 0 until list.size()) {
                out.add(list[i])
            }
            return out
        }
        val arr = intent.getLongArrayExtra(KEY_GID_ARRAY)
        return arr?.toList() ?: emptyList()
    }

    private fun ensureForegroundStarted() {
        val builder = ensureProgressBuilder()
        startForegroundCompat(ID_TRANSLATING, builder.build())
    }

    private fun startForegroundCompat(id: Int, notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(id, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(id, notification)
        }
    }

    private fun stopForegroundAndSelf() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    @Suppress("DEPRECATION")
    private fun ensureProgressBuilder(): NotificationCompat.Builder {
        progressBuilder?.let { return it }

        val stopIntent = Intent(this, MangaTranslateService::class.java).apply {
            action = ACTION_STOP_ALL
        }
        val piStop = PendingIntent.getService(this, 10, stopIntent, PENDING_INTENT_FLAGS)

        val openDownloads = Intent(this, MainActivity::class.java).apply {
            action = StageActivity.ACTION_START_SCENE
            putExtra(StageActivity.KEY_SCENE_NAME, DownloadsScene::class.java.name)
            putExtra(StageActivity.KEY_SCENE_ARGS, Bundle())
        }
        val piOpen = PendingIntent.getActivity(this, 11, openDownloads, PENDING_INTENT_FLAGS)

        val builder = NotificationCompat.Builder(applicationContext, channelId)
            .setSmallIcon(R.drawable.ic_translate_24)
            .setContentTitle(getString(R.string.translate_service_label))
            .setContentText(getString(R.string.translate_service_preparing))
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setColor(ContextCompat.getColor(this, R.color.colorPrimary))
            .setContentIntent(piOpen)
            .addAction(
                R.drawable.ic_pause_x24,
                getString(R.string.stat_download_action_stop_all),
                piStop
            )
            .setProgress(0, 0, true)

        progressBuilder = builder
        return builder
    }

    private fun updateProgressNotification(
        title: String,
        text: String,
        progress: Int,
        max: Int,
        indeterminate: Boolean,
        force: Boolean = false
    ) {
        val nm = notifyManager ?: return
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastNotifyMs < 750L) {
            return
        }
        lastNotifyMs = now
        val builder = ensureProgressBuilder()
            .setContentTitle(title)
            .setContentText(text)
            .setProgress(max, progress.coerceIn(0, maxOf(1, max)), indeterminate)
        nm.notify(ID_TRANSLATING, builder.build())
    }

    private fun showFinishedNotification(title: String, text: String) {
        val nm = notifyManager ?: return
        val openDownloads = Intent(this, MainActivity::class.java).apply {
            action = StageActivity.ACTION_START_SCENE
            putExtra(StageActivity.KEY_SCENE_NAME, DownloadsScene::class.java.name)
            putExtra(StageActivity.KEY_SCENE_ARGS, Bundle())
        }
        val piOpen = PendingIntent.getActivity(this, 12, openDownloads, PENDING_INTENT_FLAGS)

        val notification = NotificationCompat.Builder(applicationContext, channelId)
            .setSmallIcon(R.drawable.ic_translate_24)
            .setLargeIcon(BitmapFactory.decodeResource(resources, R.mipmap.ic_launcher))
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(piOpen)
            .setOngoing(false)
            .setAutoCancel(true)
            .setWhen(System.currentTimeMillis())
            .build()
        nm.notify(ID_TRANSLATE_DONE, notification)
    }

    private fun acquireStandbyLocks() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "EhViewer:MangaTranslateWakeLock")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire(4 * 60 * 60 * 1000L)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to acquire WakeLock: ${e.message}")
        }

        try {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm?.createWifiLock(mode, "EhViewer:MangaTranslateWifiLock")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld == false) {
                wifiLock?.acquire()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to acquire WifiLock: ${e.message}")
        }
    }

    private fun releaseStandbyLocks() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to release WakeLock: ${e.message}")
        }
        wakeLock = null

        try {
            if (wifiLock?.isHeld == true) {
                wifiLock?.release()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to release WifiLock: ${e.message}")
        }
        wifiLock = null
    }

    private fun ensureWorkerRunning() {
        if (!workerRunning.compareAndSet(false, true)) {
            return
        }
        MangaTranslateQueueManager.onServiceStarted()
        val thread = Thread({
            runWorkerLoop()
        }, "MangaTranslateWorker").apply {
            isDaemon = false
        }
        workerThread = thread
        thread.start()
    }

    private fun runWorkerLoop() {
        acquireStandbyLocks()
        val store = MangaTranslationStore(applicationContext)
        val dm = EhApplication.getDownloadManager(applicationContext)

        var completedBooks = 0
        var newlyTranslatedPages = 0
        var abortedByConnectionError: String? = null
        var serverUrl = MangaTranslateClient.normalizeServerUrl(Settings.getTranslateServerUrl())

        try {
            val resolved = MangaTranslateDiscovery.resolveOrDiscoverServer(
                currentRawUrl = serverUrl,
                autoSave = true,
                timeoutMs = 2400
            )
            serverUrl = resolved.url
            val health = resolved.health

            if (!health.reachable) {
                abortedByConnectionError = health.errorMessage
                    ?: getString(R.string.translate_service_no_server)
            } else {
                MangaTranslateQueueManager.setLastPauseReason(applicationContext, null)
                var outcome = if (health.queueSupported) {
                    runPcQueueWorkflow(serverUrl, store, dm)
                } else {
                    runLegacyRouteALoop(store, dm)
                }
                completedBooks += outcome.completedBooks
                newlyTranslatedPages += outcome.newPages
                abortedByConnectionError = outcome.connectionError

                // 若中途换路由或切到热点导致断连，尝试自动重扫一次并无感续译
                if (abortedByConnectionError != null && !stopRequested.get()) {
                    val found = MangaTranslateDiscovery.discoverServer(timeoutMs = 2400)
                    if (found != null && found.url != serverUrl) {
                        Settings.putTranslateServerUrl(found.url)
                        serverUrl = found.url
                        MangaTranslateQueueManager.setLastPauseReason(applicationContext, null)
                        outcome = if (found.health.queueSupported) {
                            runPcQueueWorkflow(serverUrl, store, dm)
                        } else {
                            runLegacyRouteALoop(store, dm)
                        }
                        completedBooks += outcome.completedBooks
                        newlyTranslatedPages += outcome.newPages
                        abortedByConnectionError = outcome.connectionError
                    }
                }
            }
        } catch (e: Throwable) {
            ExceptionUtils.throwIfFatal(e)
            Log.e(TAG, "Worker crashed", e)
            abortedByConnectionError = e.message ?: e.javaClass.simpleName
        } finally {
            activeCall = null
            releaseStandbyLocks()
            workerRunning.set(false)
            MangaTranslateQueueManager.onServiceStopped(applicationContext)

            when {
                stopRequested.get() -> {
                    MangaTranslateQueueManager.setLastPauseReason(applicationContext, null)
                }
                abortedByConnectionError != null -> {
                    val recorded = if (serverUrl.isNotEmpty()) {
                        "$abortedByConnectionError ($serverUrl)"
                    } else {
                        abortedByConnectionError
                    }
                    MangaTranslateQueueManager.setLastPauseReason(applicationContext, recorded)
                    showFinishedNotification(
                        getString(R.string.translate_service_paused_title),
                        getString(R.string.translate_service_paused_text, abortedByConnectionError)
                    )
                }
                completedBooks > 0 || newlyTranslatedPages > 0 -> {
                    MangaTranslateQueueManager.setLastPauseReason(applicationContext, null)
                    showFinishedNotification(
                        getString(R.string.translate_service_done_title),
                        getString(R.string.translate_service_done_text, completedBooks, newlyTranslatedPages)
                    )
                }
            }
            stopForegroundAndSelf()
        }
    }

    private data class WorkflowOutcome(
        val completedBooks: Int,
        val newPages: Int,
        val connectionError: String? = null
    )

    private data class BookResult(
        val newPages: Int,
        val completed: Boolean,
        val connectionError: String? = null
    )

    /**
     * 路线 B：高速把所有待译原图推送至电脑任务队列 → 轮询增量拉回，手机随时可锁屏/断开。
     */
    private fun runPcQueueWorkflow(
        serverUrl: String,
        store: MangaTranslationStore,
        dm: DownloadManager
    ): WorkflowOutcome {
        var completedBooks = 0
        var pulledPagesTotal = 0
        val sourceLang = Settings.getTranslateSourceLang()

        while (!stopRequested.get()) {
            // Phase 1: Upload all pending local books to the PC queue as fast as possible.
            while (!stopRequested.get()) {
                val gid = MangaTranslateQueueManager.peekNextGid(applicationContext) ?: break
                val info = dm.getDownloadInfo(gid)
                if (info == null) {
                    MangaTranslateQueueManager.popCompletedGid(applicationContext, gid)
                    continue
                }
                val galleryKey = MangaTranslateQueueManager.resolveGalleryKey(info)
                val title = EhUtils.getSuitableTitle(info) ?: "GID $gid"
                currentProcessingGid = gid
                try {
                    val uploadResult = uploadBookToPcQueue(info, galleryKey, title, serverUrl, sourceLang, store)
                    if (uploadResult.connectionError != null) {
                        return WorkflowOutcome(completedBooks, pulledPagesTotal, uploadResult.connectionError)
                    }
                    if (!stopRequested.get() && !removedGids.contains(gid)) {
                        MangaTranslateQueueManager.popCompletedGid(applicationContext, gid)
                        if (uploadResult.alreadyAllDone) {
                            completedBooks++
                            MangaTranslateQueueManager.onGalleryFinished(
                                gid,
                                galleryKey,
                                store.countTranslatedPages(galleryKey),
                                uploadResult.totalPages,
                                MangaTranslateQueueManager.TaskState.DONE
                            )
                        } else if (uploadResult.committed) {
                            MangaTranslateQueueManager.addPcActiveGid(applicationContext, gid)
                            MangaTranslateQueueManager.onGalleryProgress(
                                gid,
                                galleryKey,
                                store.countTranslatedPages(galleryKey),
                                uploadResult.totalPages,
                                -1,
                                MangaTranslateQueueManager.TaskState.PC_PROCESSING
                            )
                        }
                    }
                } finally {
                    currentProcessingGid = -1L
                }
            }

            if (stopRequested.get()) {
                return WorkflowOutcome(completedBooks, pulledPagesTotal)
            }

            // Phase 2: Poll PC queue and incrementally pull finished translated pages.
            val jobs = try {
                MangaTranslateClient.listPcJobs(serverUrl)
            } catch (e: Exception) {
                return WorkflowOutcome(completedBooks, pulledPagesTotal, e.message ?: e.javaClass.simpleName)
            }

            var hasActivePcJobs = false
            var maxDoneDisplay = 0
            var maxTotalDisplay = 0
            val activeJobsCount = jobs.count { it.status in listOf("uploading", "queued", "running") }

            for (job in jobs) {
                if (stopRequested.get()) break
                val gid = MangaTranslateQueueManager.resolveGidForPcJob(job)
                if (gid <= 0L || removedGids.contains(gid)) continue
                val info = dm.getDownloadInfo(gid)
                val galleryKey = info?.let { MangaTranslateQueueManager.resolveGalleryKey(it) }
                    ?: job.galleryKey.ifBlank { MangaTranslationStore.buildGalleryKey(gid, null, null) }
                val title = job.title.ifBlank { info?.let { EhUtils.getSuitableTitle(it) } ?: "GID $gid" }
                val totalPages = maxOf(job.totalPages, job.uploadedPages.size, job.donePages.size)
                val localCountBefore = store.countTranslatedPages(galleryKey)

                val doneSorted = job.donePages.sorted()
                var newlyPulledForBook = 0
                for (page in doneSorted) {
                    if (stopRequested.get() || removedGids.contains(gid)) break
                    val serverIsPartial = page in job.partialPages
                    val alreadyComplete = store.hasCompleteTranslatedPage(galleryKey, page)
                    val alreadyPartial = store.hasTranslatedPage(galleryKey, page) && store.isPartialPage(galleryKey, page)
                    if (alreadyComplete || (alreadyPartial && serverIsPartial)) {
                        continue
                    }
                    try {
                        updateProgressNotification(
                            title = title,
                            text = getString(R.string.translate_service_pulling_text, localCountBefore + newlyPulledForBook + 1, maxOf(1, totalPages)),
                            progress = localCountBefore + newlyPulledForBook,
                            max = maxOf(1, totalPages),
                            indeterminate = false
                        )
                        val pulled = MangaTranslateClient.downloadPcJobPage(serverUrl, job.jobId, page) { call ->
                            activeCall = call
                        } ?: continue
                        if (!stopRequested.get() && !removedGids.contains(gid)) {
                            store.saveTranslatedPage(
                                galleryKey,
                                page,
                                pulled.imageBytes,
                                isPartial = pulled.isPartial
                            )
                            newlyPulledForBook++
                            pulledPagesTotal++
                            val updatedLocal = store.countTranslatedPages(galleryKey)
                            MangaTranslateQueueManager.onGalleryProgress(
                                gid,
                                galleryKey,
                                updatedLocal,
                                totalPages,
                                page,
                                MangaTranslateQueueManager.TaskState.PULLING_FROM_PC
                            )
                        }
                    } catch (e: Throwable) {
                        ExceptionUtils.throwIfFatal(e)
                        if (!stopRequested.get() && !removedGids.contains(gid)) {
                            Log.w(TAG, "Pull page failed for ${job.jobId}/$page: ${e.message}")
                        }
                    } finally {
                        activeCall = null
                    }
                }

                val localCountNow = store.countTranslatedPages(galleryKey)
                val allDonePulled = job.donePages.all { p ->
                    store.hasCompleteTranslatedPage(galleryKey, p) ||
                        (p in job.partialPages && store.hasTranslatedPage(galleryKey, p))
                }

                when (job.status) {
                    "queued", "running", "uploading" -> {
                        hasActivePcJobs = true
                        maxDoneDisplay = maxOf(maxDoneDisplay, job.donePages.size, localCountNow)
                        maxTotalDisplay = maxOf(maxTotalDisplay, totalPages)
                        MangaTranslateQueueManager.addPcActiveGid(applicationContext, gid)
                        MangaTranslateQueueManager.onGalleryProgress(
                            gid,
                            galleryKey,
                            maxOf(localCountNow, job.donePages.size),
                            totalPages,
                            -1,
                            MangaTranslateQueueManager.TaskState.PC_PROCESSING
                        )
                    }
                    "completed" -> {
                        if (allDonePulled) {
                            MangaTranslateClient.deletePcJob(serverUrl, job.jobId)
                            MangaTranslateQueueManager.removePcActiveGid(applicationContext, gid)
                            completedBooks++
                            MangaTranslateQueueManager.onGalleryFinished(
                                gid,
                                galleryKey,
                                localCountNow,
                                totalPages,
                                MangaTranslateQueueManager.TaskState.DONE
                            )
                        } else {
                            hasActivePcJobs = true
                        }
                    }
                    "failed" -> {
                        if (allDonePulled) {
                            MangaTranslateClient.deletePcJob(serverUrl, job.jobId)
                            MangaTranslateQueueManager.removePcActiveGid(applicationContext, gid)
                        }
                        MangaTranslateQueueManager.onGalleryFinished(
                            gid,
                            galleryKey,
                            localCountNow,
                            totalPages,
                            MangaTranslateQueueManager.TaskState.FAILED,
                            job.lastError
                        )
                    }
                    "cancelled" -> {
                        MangaTranslateClient.deletePcJob(serverUrl, job.jobId)
                        MangaTranslateQueueManager.removePcActiveGid(applicationContext, gid)
                        MangaTranslateQueueManager.onGalleryFinished(
                            gid,
                            galleryKey,
                            localCountNow,
                            totalPages,
                            MangaTranslateQueueManager.TaskState.IDLE
                        )
                    }
                }
            }

            if (MangaTranslateQueueManager.peekNextGid(applicationContext) != null) {
                continue
            }
            if (!hasActivePcJobs) {
                break
            }

            updateProgressNotification(
                title = getString(R.string.translate_service_pc_offloaded_title),
                text = getString(
                    R.string.translate_service_pc_offloaded_text,
                    maxDoneDisplay,
                    maxOf(1, maxTotalDisplay),
                    maxOf(1, activeJobsCount)
                ),
                progress = maxDoneDisplay,
                max = maxOf(1, maxTotalDisplay),
                indeterminate = maxTotalDisplay <= 0,
                force = true
            )

            // Wait 3 seconds between polls, checking stopRequested/new uploads promptly.
            for (step in 0 until 10) {
                if (stopRequested.get() || MangaTranslateQueueManager.peekNextGid(applicationContext) != null) {
                    break
                }
                try {
                    Thread.sleep(300L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return WorkflowOutcome(completedBooks, pulledPagesTotal)
                }
            }
        }

        return WorkflowOutcome(completedBooks, pulledPagesTotal)
    }

    private data class UploadResult(
        val committed: Boolean,
        val alreadyAllDone: Boolean,
        val totalPages: Int,
        val connectionError: String? = null
    )

    private fun uploadBookToPcQueue(
        info: DownloadInfo,
        galleryKey: String,
        title: String,
        serverUrl: String,
        sourceLang: String,
        store: MangaTranslationStore
    ): UploadResult {
        val isArchive = !info.archiveUri.isNullOrBlank() &&
            info.archiveUri.startsWith("content://", ignoreCase = true)
        return if (isArchive) {
            uploadArchiveToPcQueue(info, galleryKey, title, serverUrl, sourceLang, store)
        } else {
            uploadDirectoryToPcQueue(info, galleryKey, title, serverUrl, sourceLang, store)
        }
    }

    private fun uploadDirectoryToPcQueue(
        info: DownloadInfo,
        galleryKey: String,
        title: String,
        serverUrl: String,
        sourceLang: String,
        store: MangaTranslationStore
    ): UploadResult {
        val dir = SpiderDen.getExistingGalleryDownloadDir(info)
        if (dir == null) {
            MangaTranslateQueueManager.onGalleryFinished(
                info.gid, galleryKey, store.countTranslatedPages(galleryKey),
                maxOf(info.total, info.pages), MangaTranslateQueueManager.TaskState.FAILED,
                getString(R.string.translate_service_missing_dir)
            )
            return UploadResult(committed = false, alreadyAllDone = false, totalPages = 0)
        }
        val headerPages = SpiderInfo.readHeader(dir.findFile(SpiderQueen.SPIDER_INFO_FILENAME))?.pages ?: 0
        var totalPages = maxOf(headerPages, info.total, info.pages)
        if (totalPages <= 0) {
            totalPages = countImageFilesInDir(dir)
        }
        if (totalPages <= 0) {
            MangaTranslateQueueManager.onGalleryFinished(
                info.gid, galleryKey, store.countTranslatedPages(galleryKey), 0,
                MangaTranslateQueueManager.TaskState.FAILED,
                getString(R.string.translate_service_missing_dir)
            )
            return UploadResult(committed = false, alreadyAllDone = false, totalPages = 0)
        }

        val pendingPages = (0 until totalPages).filter { page ->
            !store.hasCompleteTranslatedPage(galleryKey, page) && SpiderDen.findImageFile(dir, page) != null
        }
        if (pendingPages.isEmpty()) {
            return UploadResult(committed = false, alreadyAllDone = true, totalPages = totalPages)
        }

        val job = try {
            MangaTranslateClient.createOrResumePcJob(serverUrl, galleryKey, info.gid, title, totalPages, sourceLang)
        } catch (e: Exception) {
            return UploadResult(false, false, totalPages, e.message ?: e.javaClass.simpleName)
        }

        MangaTranslateQueueManager.setActiveMeta(info.gid, title)
        var uploadedCount = 0
        for (page in pendingPages) {
            if (stopRequested.get() || removedGids.contains(info.gid)) {
                return UploadResult(false, false, totalPages)
            }
            if (page in job.uploadedPages || page in job.donePages) {
                uploadedCount++
                continue
            }
            val srcUniFile = SpiderDen.findImageFile(dir, page) ?: continue
            val tempFile = File(cacheDir, "tr_up_${System.nanoTime()}_$page.bin")
            try {
                var input: InputStream? = null
                var output: OutputStream? = null
                try {
                    input = srcUniFile.openInputStream()
                    output = FileOutputStream(tempFile)
                    IOUtils.copy(input, output)
                } finally {
                    IOUtils.closeQuietly(input)
                    IOUtils.closeQuietly(output)
                }
                if (tempFile.isFile && tempFile.length() > 0L) {
                    MangaTranslateClient.uploadPcJobPage(serverUrl, job.jobId, page, tempFile) { call ->
                        activeCall = call
                        if (stopRequested.get() || removedGids.contains(info.gid)) {
                            call.cancel()
                        }
                    }
                    uploadedCount++
                }
            } catch (e: Exception) {
                if (stopRequested.get() || removedGids.contains(info.gid)) {
                    return UploadResult(false, false, totalPages)
                }
                return UploadResult(false, false, totalPages, e.message ?: e.javaClass.simpleName)
            } finally {
                activeCall = null
                tempFile.delete()
            }

            val remainingBooks = MangaTranslateQueueManager.getQueuedGids(applicationContext).size
            updateProgressNotification(
                title = title,
                text = getString(R.string.translate_service_uploading_text, uploadedCount, pendingPages.size, remainingBooks),
                progress = uploadedCount,
                max = maxOf(1, pendingPages.size),
                indeterminate = false
            )
            MangaTranslateQueueManager.onGalleryProgress(
                info.gid, galleryKey, uploadedCount, pendingPages.size, page,
                MangaTranslateQueueManager.TaskState.UPLOADING_TO_PC
            )
        }

        return try {
            MangaTranslateClient.commitPcJob(serverUrl, job.jobId, totalPages)
            UploadResult(committed = true, alreadyAllDone = false, totalPages = totalPages)
        } catch (e: Exception) {
            UploadResult(false, false, totalPages, e.message ?: e.javaClass.simpleName)
        }
    }

    private fun uploadArchiveToPcQueue(
        info: DownloadInfo,
        galleryKey: String,
        title: String,
        serverUrl: String,
        sourceLang: String,
        store: MangaTranslationStore
    ): UploadResult {
        val archiveUri = Uri.parse(info.archiveUri)
        val uniFile = UniFile.fromUri(applicationContext, archiveUri) ?: run {
            MangaTranslateQueueManager.onGalleryFinished(
                info.gid, galleryKey, store.countTranslatedPages(galleryKey), info.total,
                MangaTranslateQueueManager.TaskState.FAILED,
                getString(R.string.archive_not_accessible)
            )
            return UploadResult(false, false, 0)
        }
        var uraf: UniRandomAccessFile? = null
        var archive: A7ZipArchive? = null
        try {
            uraf = uniFile.createRandomAccessFile("r") ?: return UploadResult(false, false, 0)
            archive = A7ZipArchive.create(uraf) ?: return UploadResult(false, false, 0)
            val entries = archive.archiveEntries
            Collections.sort(entries) { a, b -> NaturalComparator().compare(a.path, b.path) }
            val totalPages = entries.size
            if (totalPages <= 0) {
                return UploadResult(false, true, 0)
            }
            val pendingPages = (0 until totalPages).filter { !store.hasCompleteTranslatedPage(galleryKey, it) }
            if (pendingPages.isEmpty()) {
                return UploadResult(false, true, totalPages)
            }

            val job = try {
                MangaTranslateClient.createOrResumePcJob(serverUrl, galleryKey, info.gid, title, totalPages, sourceLang)
            } catch (e: Exception) {
                return UploadResult(false, false, totalPages, e.message ?: e.javaClass.simpleName)
            }

            MangaTranslateQueueManager.setActiveMeta(info.gid, title)
            var uploadedCount = 0
            for (page in pendingPages) {
                if (stopRequested.get() || removedGids.contains(info.gid)) {
                    return UploadResult(false, false, totalPages)
                }
                if (page in job.uploadedPages || page in job.donePages) {
                    uploadedCount++
                    continue
                }
                val tempFile = File(cacheDir, "tr_up_${System.nanoTime()}_$page.bin")
                try {
                    var os: OutputStream? = null
                    try {
                        os = FileOutputStream(tempFile)
                        entries[page].extract(os)
                    } finally {
                        IOUtils.closeQuietly(os)
                    }
                    if (tempFile.isFile && tempFile.length() > 0L) {
                        MangaTranslateClient.uploadPcJobPage(serverUrl, job.jobId, page, tempFile) { call ->
                            activeCall = call
                            if (stopRequested.get() || removedGids.contains(info.gid)) {
                                call.cancel()
                            }
                        }
                        uploadedCount++
                    }
                } catch (e: Exception) {
                    if (stopRequested.get() || removedGids.contains(info.gid)) {
                        return UploadResult(false, false, totalPages)
                    }
                    return UploadResult(false, false, totalPages, e.message ?: e.javaClass.simpleName)
                } finally {
                    activeCall = null
                    tempFile.delete()
                }
                val remainingBooks = MangaTranslateQueueManager.getQueuedGids(applicationContext).size
                updateProgressNotification(
                    title = title,
                    text = getString(R.string.translate_service_uploading_text, uploadedCount, pendingPages.size, remainingBooks),
                    progress = uploadedCount,
                    max = maxOf(1, pendingPages.size),
                    indeterminate = false
                )
                MangaTranslateQueueManager.onGalleryProgress(
                    info.gid, galleryKey, uploadedCount, pendingPages.size, page,
                    MangaTranslateQueueManager.TaskState.UPLOADING_TO_PC
                )
            }
            return try {
                MangaTranslateClient.commitPcJob(serverUrl, job.jobId, totalPages)
                UploadResult(committed = true, alreadyAllDone = false, totalPages = totalPages)
            } catch (e: Exception) {
                UploadResult(false, false, totalPages, e.message ?: e.javaClass.simpleName)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to upload archive ${info.gid}", e)
            return UploadResult(false, false, 0)
        } finally {
            try { archive?.close() } catch (_: Exception) {}
            try { uraf?.close() } catch (_: Exception) {}
        }
    }

    /**
     * 路线 A 回退：电脑端为旧版服务时逐页同步翻译。
     */
    private fun runLegacyRouteALoop(
        store: MangaTranslationStore,
        dm: DownloadManager
    ): WorkflowOutcome {
        var completedBooks = 0
        var newlyTranslatedPages = 0
        while (!stopRequested.get()) {
            val gid = MangaTranslateQueueManager.peekNextGid(applicationContext) ?: break
            val info = dm.getDownloadInfo(gid)
            if (info == null) {
                MangaTranslateQueueManager.popCompletedGid(applicationContext, gid)
                continue
            }

            val serverUrl = MangaTranslateClient.normalizeServerUrl(Settings.getTranslateServerUrl())
            if (serverUrl.isEmpty()) {
                return WorkflowOutcome(completedBooks, newlyTranslatedPages, getString(R.string.translate_service_no_server))
            }

            val galleryKey = MangaTranslateQueueManager.resolveGalleryKey(info)
            val title = EhUtils.getSuitableTitle(info) ?: "GID $gid"
            val sourceLang = Settings.getTranslateSourceLang()

            val isArchive = !info.archiveUri.isNullOrBlank() &&
                info.archiveUri.startsWith("content://", ignoreCase = true)

            currentProcessingGid = gid
            try {
                val result = if (isArchive) {
                    processArchiveBook(info, galleryKey, title, serverUrl, sourceLang, store)
                } else {
                    processDirectoryBook(info, galleryKey, title, serverUrl, sourceLang, store)
                }
                newlyTranslatedPages += result.newPages
                if (result.connectionError != null) {
                    return WorkflowOutcome(completedBooks, newlyTranslatedPages, result.connectionError)
                }
                if (!stopRequested.get() && !removedGids.contains(gid)) {
                    if (result.completed) {
                        completedBooks++
                    }
                    MangaTranslateQueueManager.popCompletedGid(applicationContext, gid)
                }
            } finally {
                currentProcessingGid = -1L
            }
        }
        return WorkflowOutcome(completedBooks, newlyTranslatedPages)
    }

    private fun processDirectoryBook(
        info: DownloadInfo,
        galleryKey: String,
        title: String,
        serverUrl: String,
        sourceLang: String,
        store: MangaTranslationStore
    ): BookResult {
        val dir = SpiderDen.getExistingGalleryDownloadDir(info)
        if (dir == null) {
            val cached = store.countTranslatedPages(galleryKey)
            MangaTranslateQueueManager.onGalleryFinished(
                info.gid, galleryKey, cached, maxOf(info.total, info.pages),
                MangaTranslateQueueManager.TaskState.FAILED,
                getString(R.string.translate_service_missing_dir)
            )
            return BookResult(0, completed = false)
        }

        val headerPages = SpiderInfo.readHeader(dir.findFile(SpiderQueen.SPIDER_INFO_FILENAME))?.pages ?: 0
        var totalPages = maxOf(headerPages, info.total, info.pages)
        if (totalPages <= 0) {
            totalPages = countImageFilesInDir(dir)
        }
        if (totalPages <= 0) {
            val cached = store.countTranslatedPages(galleryKey)
            MangaTranslateQueueManager.onGalleryFinished(
                info.gid, galleryKey, cached, 0,
                MangaTranslateQueueManager.TaskState.FAILED,
                getString(R.string.translate_service_missing_dir)
            )
            return BookResult(0, completed = false)
        }

        var translatedCount = store.countTranslatedPages(galleryKey)
        MangaTranslateQueueManager.onGalleryStarted(info.gid, galleryKey, title, translatedCount, totalPages)

        var newPages = 0
        var consecutiveConnErrors = 0

        for (page in 0 until totalPages) {
            if (stopRequested.get() || removedGids.contains(info.gid)) {
                return BookResult(newPages, completed = false)
            }
            if (!waitWhileReaderBusy(info.gid, galleryKey, title, translatedCount, totalPages, page)) {
                return BookResult(newPages, completed = false)
            }
            if (store.hasCompleteTranslatedPage(galleryKey, page)) continue
            val partialKey = "$galleryKey:$page"
            val isPartial = store.isPartialPage(galleryKey, page)
            if (isPartial && !retriedPartialKeys.add(partialKey)) continue

            val srcUniFile = SpiderDen.findImageFile(dir, page) ?: continue
            val remainingBooks = MangaTranslateQueueManager.getQueuedGids(applicationContext).size
            updateProgressNotification(
                title = title,
                text = getString(R.string.translate_service_progress_text, page + 1, totalPages, remainingBooks),
                progress = translatedCount,
                max = totalPages,
                indeterminate = false
            )
            MangaTranslateQueueManager.onGalleryProgress(
                info.gid, galleryKey, translatedCount, totalPages, page,
                MangaTranslateQueueManager.TaskState.TRANSLATING
            )

            val outcome = translateUniFilePage(info.gid, srcUniFile, galleryKey, page, serverUrl, sourceLang, store)
            if (outcome.connectionError != null) {
                consecutiveConnErrors++
                if (consecutiveConnErrors >= 3) {
                    MangaTranslateQueueManager.onGalleryFinished(
                        info.gid, galleryKey, translatedCount, totalPages,
                        MangaTranslateQueueManager.TaskState.FAILED, outcome.connectionError
                    )
                    return BookResult(newPages, completed = false, connectionError = outcome.connectionError)
                }
            } else {
                consecutiveConnErrors = 0
                if (outcome.saved) {
                    newPages++
                    translatedCount = store.countTranslatedPages(galleryKey)
                    MangaTranslateQueueManager.onGalleryProgress(
                        info.gid, galleryKey, translatedCount, totalPages, page,
                        MangaTranslateQueueManager.TaskState.TRANSLATING
                    )
                }
            }
        }

        val finalCount = store.countTranslatedPages(galleryKey)
        val finalState = if (finalCount >= totalPages) MangaTranslateQueueManager.TaskState.DONE else MangaTranslateQueueManager.TaskState.IDLE
        MangaTranslateQueueManager.onGalleryFinished(info.gid, galleryKey, finalCount, totalPages, finalState)
        return BookResult(newPages, completed = true)
    }

    private fun processArchiveBook(
        info: DownloadInfo,
        galleryKey: String,
        title: String,
        serverUrl: String,
        sourceLang: String,
        store: MangaTranslationStore
    ): BookResult {
        val archiveUri = Uri.parse(info.archiveUri)
        val uniFile = UniFile.fromUri(applicationContext, archiveUri) ?: run {
            MangaTranslateQueueManager.onGalleryFinished(
                info.gid, galleryKey, store.countTranslatedPages(galleryKey), info.total,
                MangaTranslateQueueManager.TaskState.FAILED,
                getString(R.string.archive_not_accessible)
            )
            return BookResult(0, completed = false)
        }

        var uraf: UniRandomAccessFile? = null
        var archive: A7ZipArchive? = null
        try {
            uraf = uniFile.createRandomAccessFile("r") ?: return BookResult(0, completed = false)
            archive = A7ZipArchive.create(uraf) ?: return BookResult(0, completed = false)
            val entries = archive.archiveEntries
            Collections.sort(entries) { a, b -> NaturalComparator().compare(a.path, b.path) }
            val totalPages = entries.size
            if (totalPages <= 0) return BookResult(0, completed = true)

            var translatedCount = store.countTranslatedPages(galleryKey)
            MangaTranslateQueueManager.onGalleryStarted(info.gid, galleryKey, title, translatedCount, totalPages)

            var newPages = 0
            var consecutiveConnErrors = 0

            for (page in 0 until totalPages) {
                if (stopRequested.get() || removedGids.contains(info.gid)) {
                    return BookResult(newPages, completed = false)
                }
                if (!waitWhileReaderBusy(info.gid, galleryKey, title, translatedCount, totalPages, page)) {
                    return BookResult(newPages, completed = false)
                }
                if (store.hasCompleteTranslatedPage(galleryKey, page)) continue
                val partialKey = "$galleryKey:$page"
                val isPartial = store.isPartialPage(galleryKey, page)
                if (isPartial && !retriedPartialKeys.add(partialKey)) continue

                val remainingBooks = MangaTranslateQueueManager.getQueuedGids(applicationContext).size
                updateProgressNotification(
                    title = title,
                    text = getString(R.string.translate_service_progress_text, page + 1, totalPages, remainingBooks),
                    progress = translatedCount,
                    max = totalPages,
                    indeterminate = false
                )
                MangaTranslateQueueManager.onGalleryProgress(
                    info.gid, galleryKey, translatedCount, totalPages, page,
                    MangaTranslateQueueManager.TaskState.TRANSLATING
                )

                val tempFile = File(cacheDir, "tr_svc_${System.nanoTime()}_$page.jpg")
                var saved = false
                var connErr: String? = null
                try {
                    var os: OutputStream? = null
                    try {
                        os = FileOutputStream(tempFile)
                        entries[page].extract(os)
                    } finally {
                        IOUtils.closeQuietly(os)
                    }
                    if (!stopRequested.get() && !removedGids.contains(info.gid) && tempFile.isFile && tempFile.length() > 0L) {
                        val resp = MangaTranslateClient.translateImage(
                            serverUrl, tempFile, sourceLang, galleryKey = galleryKey
                        ) { call ->
                            activeCall = call
                            if (stopRequested.get() || removedGids.contains(info.gid)) call.cancel()
                        }
                        if (!stopRequested.get() && !removedGids.contains(info.gid)) {
                            store.saveTranslatedPage(galleryKey, page, resp.imageBytes, isPartial = resp.untranslatedBlocks > 0)
                            saved = true
                        }
                    }
                } catch (e: Throwable) {
                    ExceptionUtils.throwIfFatal(e)
                    if (!stopRequested.get() && !removedGids.contains(info.gid)) {
                        connErr = e.message ?: e.javaClass.simpleName
                    }
                } finally {
                    activeCall = null
                    tempFile.delete()
                }

                if (connErr != null) {
                    consecutiveConnErrors++
                    if (consecutiveConnErrors >= 3) {
                        MangaTranslateQueueManager.onGalleryFinished(
                            info.gid, galleryKey, translatedCount, totalPages,
                            MangaTranslateQueueManager.TaskState.FAILED, connErr
                        )
                        return BookResult(newPages, completed = false, connectionError = connErr)
                    }
                } else {
                    consecutiveConnErrors = 0
                    if (saved) {
                        newPages++
                        translatedCount = store.countTranslatedPages(galleryKey)
                        MangaTranslateQueueManager.onGalleryProgress(
                            info.gid, galleryKey, translatedCount, totalPages, page,
                            MangaTranslateQueueManager.TaskState.TRANSLATING
                        )
                    }
                }
            }

            val finalCount = store.countTranslatedPages(galleryKey)
            MangaTranslateQueueManager.onGalleryFinished(
                info.gid, galleryKey, finalCount, totalPages,
                if (finalCount >= totalPages) MangaTranslateQueueManager.TaskState.DONE else MangaTranslateQueueManager.TaskState.IDLE
            )
            return BookResult(newPages, completed = true)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to translate archive ${info.gid}", e)
            return BookResult(0, completed = false)
        } finally {
            try { archive?.close() } catch (_: Exception) {}
            try { uraf?.close() } catch (_: Exception) {}
        }
    }

    private fun waitWhileReaderBusy(
        gid: Long,
        galleryKey: String,
        title: String,
        translatedCount: Int,
        totalPages: Int,
        page: Int
    ): Boolean {
        var notifiedYield = false
        while (MangaTranslateQueueManager.isReaderBusy() && !stopRequested.get()) {
            if (!notifiedYield) {
                notifiedYield = true
                MangaTranslateQueueManager.onGalleryProgress(
                    gid, galleryKey, translatedCount, totalPages, page,
                    MangaTranslateQueueManager.TaskState.PAUSED_FOR_READER
                )
                updateProgressNotification(
                    title = title,
                    text = getString(R.string.translate_service_yielding_to_reader),
                    progress = translatedCount,
                    max = totalPages,
                    indeterminate = false,
                    force = true
                )
            }
            try {
                Thread.sleep(350L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return !stopRequested.get()
    }

    private data class PageOutcome(val saved: Boolean, val connectionError: String? = null)

    private fun translateUniFilePage(
        gid: Long,
        srcFile: UniFile,
        galleryKey: String,
        page: Int,
        serverUrl: String,
        sourceLang: String,
        store: MangaTranslationStore
    ): PageOutcome {
        if (stopRequested.get() || removedGids.contains(gid)) return PageOutcome(false)
        val tempFile = File(cacheDir, "tr_svc_${System.nanoTime()}_$page.jpg")
        try {
            var input: InputStream? = null
            var output: OutputStream? = null
            try {
                input = srcFile.openInputStream()
                output = FileOutputStream(tempFile)
                IOUtils.copy(input, output)
            } finally {
                IOUtils.closeQuietly(input)
                IOUtils.closeQuietly(output)
            }
            if (!tempFile.isFile || tempFile.length() <= 0L || stopRequested.get() || removedGids.contains(gid)) {
                return PageOutcome(false)
            }
            val resp = MangaTranslateClient.translateImage(
                serverUrl, tempFile, sourceLang, galleryKey = galleryKey
            ) { call ->
                activeCall = call
                if (stopRequested.get() || removedGids.contains(gid)) call.cancel()
            }
            if (stopRequested.get() || removedGids.contains(gid)) return PageOutcome(false)
            store.saveTranslatedPage(galleryKey, page, resp.imageBytes, isPartial = resp.untranslatedBlocks > 0)
            return PageOutcome(true)
        } catch (e: Throwable) {
            ExceptionUtils.throwIfFatal(e)
            if (stopRequested.get() || removedGids.contains(gid)) return PageOutcome(false)
            return PageOutcome(false, connectionError = e.message ?: e.javaClass.simpleName)
        } finally {
            activeCall = null
            tempFile.delete()
        }
    }

    private fun countImageFilesInDir(dir: UniFile): Int {
        val files = dir.listFiles() ?: return 0
        var count = 0
        for (file in files) {
            val name = file.name ?: continue
            if (GalleryProvider2.SUPPORT_IMAGE_EXTENSIONS.any { name.endsWith(it, ignoreCase = true) }) {
                count++
            }
        }
        return count
    }

    companion object {
        private const val TAG = "MangaTranslateService"
        private const val ID_TRANSLATING = 101
        private const val ID_TRANSLATE_DONE = 102
        private const val PENDING_INTENT_FLAGS =
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

        const val ACTION_ENQUEUE_RANGE = "com.hippo.ehviewer.translate.ENQUEUE_RANGE"
        const val ACTION_RESUME = "com.hippo.ehviewer.translate.RESUME"
        const val ACTION_SYNC_PC = "com.hippo.ehviewer.translate.SYNC_PC"
        const val ACTION_STOP_ALL = "com.hippo.ehviewer.translate.STOP_ALL"
        const val ACTION_REMOVE_GIDS = "com.hippo.ehviewer.translate.REMOVE_GIDS"

        const val KEY_GID_LIST = "gid_list"
        const val KEY_GID_ARRAY = "gid_array"

        @JvmStatic
        fun enqueueRange(context: Context, gids: LongList) {
            val intent = Intent(context, MangaTranslateService::class.java).apply {
                action = ACTION_ENQUEUE_RANGE
                putExtra(KEY_GID_LIST, gids)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        @JvmStatic
        fun enqueueIds(context: Context, gids: List<Long>) {
            if (gids.isEmpty()) return
            val intent = Intent(context, MangaTranslateService::class.java).apply {
                action = ACTION_ENQUEUE_RANGE
                putExtra(KEY_GID_ARRAY, gids.toLongArray())
            }
            ContextCompat.startForegroundService(context, intent)
        }

        @JvmStatic
        fun resumeQueue(context: Context) {
            val intent = Intent(context, MangaTranslateService::class.java).apply {
                action = ACTION_RESUME
            }
            ContextCompat.startForegroundService(context, intent)
        }

        @JvmStatic
        fun syncPcResults(context: Context) {
            val intent = Intent(context, MangaTranslateService::class.java).apply {
                action = ACTION_SYNC_PC
            }
            ContextCompat.startForegroundService(context, intent)
        }

        @JvmStatic
        fun stopAll(context: Context) {
            val intent = Intent(context, MangaTranslateService::class.java).apply {
                action = ACTION_STOP_ALL
            }
            if (MangaTranslateQueueManager.isRunning()) {
                ContextCompat.startForegroundService(context, intent)
            } else {
                // Still clear local state and notify PC if offline/killed
                val gidsToCancel = LinkedHashSet<Long>()
                gidsToCancel.addAll(MangaTranslateQueueManager.getQueuedGids(context))
                gidsToCancel.addAll(MangaTranslateQueueManager.getPcActiveGids(context))
                MangaTranslateQueueManager.clearQueue(context)
                MangaTranslateQueueManager.clearPcActiveGids(context)
                val serverUrl = MangaTranslateClient.normalizeServerUrl(Settings.getTranslateServerUrl())
                if (serverUrl.isNotEmpty() && gidsToCancel.isNotEmpty()) {
                    val dm = EhApplication.getDownloadManager(context.applicationContext)
                    val jobIds = gidsToCancel.mapNotNull { gid ->
                        dm.getDownloadInfo(gid)?.let { MangaTranslateQueueManager.resolveGalleryKey(it) }
                            ?: if (gid > 0L) MangaTranslationStore.buildGalleryKey(gid, null, null) else null
                    }.distinct()
                    IoThreadPoolExecutor.instance.execute {
                        for (jobId in jobIds) {
                            MangaTranslateClient.cancelPcJob(serverUrl, jobId)
                            MangaTranslateClient.deletePcJob(serverUrl, jobId)
                        }
                    }
                }
            }
        }

        @JvmStatic
        fun removeGids(context: Context, gids: LongList?) {
            if (gids == null || gids.isEmpty) return
            val list = ArrayList<Long>(gids.size())
            for (i in 0 until gids.size()) {
                list.add(gids[i])
            }
            MangaTranslateQueueManager.removeGids(context, list)
            if (MangaTranslateQueueManager.isRunning()) {
                val intent = Intent(context, MangaTranslateService::class.java).apply {
                    action = ACTION_REMOVE_GIDS
                    putExtra(KEY_GID_ARRAY, list.toLongArray())
                }
                ContextCompat.startForegroundService(context, intent)
            }
        }
    }
}
