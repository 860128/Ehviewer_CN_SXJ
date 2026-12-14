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
 * - 前台通知栏常驻 + PARTIAL_WAKE_LOCK + WifiLock（尽量保证锁屏待机不断链）
 * - 支持阅读器优先让路（正在阅读翻页时自动暂停让 GPU 先服务阅读器）
 * - 兼容 SAF 目录（全走 UniFile + SpiderDen.findImageFile）及导入压缩包
 * - 未下载完的本子仅翻译已下载好的本地页；部分未译页每会话最多自动补翻 1 次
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
                MangaTranslateQueueManager.clearQueue(applicationContext)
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
                    if (currentProcessingGid in gids) {
                        activeCall?.cancel()
                    }
                }
                if (!workerRunning.get() && MangaTranslateQueueManager.getQueuedGids(applicationContext).isEmpty()) {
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
            ACTION_RESUME -> {
                stopRequested.set(false)
                removedGids.removeAll(MangaTranslateQueueManager.getQueuedGids(applicationContext).toSet())
                MangaTranslateQueueManager.restorePendingStates(applicationContext)
                if (MangaTranslateQueueManager.getQueuedGids(applicationContext).isEmpty()) {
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

        try {
            while (!stopRequested.get()) {
                val gid = MangaTranslateQueueManager.peekNextGid(applicationContext) ?: break
                val info = dm.getDownloadInfo(gid)
                if (info == null) {
                    MangaTranslateQueueManager.popCompletedGid(applicationContext, gid)
                    continue
                }

                val serverUrl = MangaTranslateClient.normalizeServerUrl(Settings.getTranslateServerUrl())
                if (serverUrl.isEmpty()) {
                    abortedByConnectionError = getString(R.string.translate_service_no_server)
                    break
                }

                val galleryKey = MangaTranslateQueueManager.resolveGalleryKey(info)
                val title = EhUtils.getSuitableTitle(info) ?: "GID $gid"
                val sourceLang = Settings.getTranslateSourceLang()

                val isArchive = !info.archiveUri.isNullOrBlank() &&
                    info.archiveUri.startsWith("content://", ignoreCase = true)

                currentProcessingGid = gid
                try {
                    val result = if (isArchive) {
                        processArchiveBook(
                            info = info,
                            galleryKey = galleryKey,
                            title = title,
                            serverUrl = serverUrl,
                            sourceLang = sourceLang,
                            store = store
                        )
                    } else {
                        processDirectoryBook(
                            info = info,
                            galleryKey = galleryKey,
                            title = title,
                            serverUrl = serverUrl,
                            sourceLang = sourceLang,
                            store = store
                        )
                    }
                    newlyTranslatedPages += result.newPages
                    if (result.connectionError != null) {
                        abortedByConnectionError = result.connectionError
                        break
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
                    // User requested stop; clear queue when triggered by notification/button Stop All
                }
                abortedByConnectionError != null -> {
                    showFinishedNotification(
                        getString(R.string.translate_service_paused_title),
                        getString(R.string.translate_service_paused_text, abortedByConnectionError)
                    )
                }
                completedBooks > 0 || newlyTranslatedPages > 0 -> {
                    showFinishedNotification(
                        getString(R.string.translate_service_done_title),
                        getString(R.string.translate_service_done_text, completedBooks, newlyTranslatedPages)
                    )
                }
            }
            stopForegroundAndSelf()
        }
    }

    private data class BookResult(
        val newPages: Int,
        val completed: Boolean,
        val connectionError: String? = null
    )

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
                info.gid,
                galleryKey,
                cached,
                maxOf(info.total, info.pages),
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
                info.gid,
                galleryKey,
                cached,
                0,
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

            if (store.hasCompleteTranslatedPage(galleryKey, page)) {
                continue
            }
            val partialKey = "$galleryKey:$page"
            val isPartial = store.isPartialPage(galleryKey, page)
            if (isPartial && !retriedPartialKeys.add(partialKey)) {
                // Retry partially-translated pages at most once per service session to avoid loops.
                continue
            }

            val srcUniFile = SpiderDen.findImageFile(dir, page)
            if (srcUniFile == null) {
                // Page not downloaded yet (e.g. gallery still downloading): skip without error.
                continue
            }

            val remainingBooks = MangaTranslateQueueManager.getQueuedGids(applicationContext).size
            updateProgressNotification(
                title = title,
                text = getString(R.string.translate_service_progress_text, page + 1, totalPages, remainingBooks),
                progress = translatedCount,
                max = totalPages,
                indeterminate = false
            )
            MangaTranslateQueueManager.onGalleryProgress(
                info.gid,
                galleryKey,
                translatedCount,
                totalPages,
                page,
                MangaTranslateQueueManager.TaskState.TRANSLATING
            )

            val outcome = translateUniFilePage(info.gid, srcUniFile, galleryKey, page, serverUrl, sourceLang, store)
            if (outcome.connectionError != null) {
                consecutiveConnErrors++
                if (consecutiveConnErrors >= 3) {
                    MangaTranslateQueueManager.onGalleryFinished(
                        info.gid,
                        galleryKey,
                        translatedCount,
                        totalPages,
                        MangaTranslateQueueManager.TaskState.FAILED,
                        outcome.connectionError
                    )
                    return BookResult(newPages, completed = false, connectionError = outcome.connectionError)
                }
            } else {
                consecutiveConnErrors = 0
                if (outcome.saved) {
                    newPages++
                    translatedCount = store.countTranslatedPages(galleryKey)
                    MangaTranslateQueueManager.onGalleryProgress(
                        info.gid,
                        galleryKey,
                        translatedCount,
                        totalPages,
                        page,
                        MangaTranslateQueueManager.TaskState.TRANSLATING
                    )
                }
            }
        }

        val finalCount = store.countTranslatedPages(galleryKey)
        val finalState = if (finalCount >= totalPages) {
            MangaTranslateQueueManager.TaskState.DONE
        } else {
            MangaTranslateQueueManager.TaskState.IDLE
        }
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
                info.gid,
                galleryKey,
                store.countTranslatedPages(galleryKey),
                info.total,
                MangaTranslateQueueManager.TaskState.FAILED,
                getString(R.string.archive_not_accessible)
            )
            return BookResult(0, completed = false)
        }

        var uraf: UniRandomAccessFile? = null
        var archive: A7ZipArchive? = null
        try {
            uraf = uniFile.createRandomAccessFile("r")
            if (uraf == null) {
                return BookResult(0, completed = false)
            }
            archive = A7ZipArchive.create(uraf) ?: return BookResult(0, completed = false)
            val entries = archive.archiveEntries
            Collections.sort(entries) { a, b -> NaturalComparator().compare(a.path, b.path) }
            val totalPages = entries.size
            if (totalPages <= 0) {
                return BookResult(0, completed = true)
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
                if (store.hasCompleteTranslatedPage(galleryKey, page)) {
                    continue
                }
                val partialKey = "$galleryKey:$page"
                val isPartial = store.isPartialPage(galleryKey, page)
                if (isPartial && !retriedPartialKeys.add(partialKey)) {
                    continue
                }

                val remainingBooks = MangaTranslateQueueManager.getQueuedGids(applicationContext).size
                updateProgressNotification(
                    title = title,
                    text = getString(R.string.translate_service_progress_text, page + 1, totalPages, remainingBooks),
                    progress = translatedCount,
                    max = totalPages,
                    indeterminate = false
                )
                MangaTranslateQueueManager.onGalleryProgress(
                    info.gid,
                    galleryKey,
                    translatedCount,
                    totalPages,
                    page,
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
                            serverUrl,
                            tempFile,
                            sourceLang,
                            galleryKey = galleryKey
                        ) { call ->
                            activeCall = call
                            if (stopRequested.get() || removedGids.contains(info.gid)) {
                                call.cancel()
                            }
                        }
                        if (!stopRequested.get() && !removedGids.contains(info.gid)) {
                            store.saveTranslatedPage(
                                galleryKey,
                                page,
                                resp.imageBytes,
                                isPartial = resp.untranslatedBlocks > 0
                            )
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
                            info.gid,
                            galleryKey,
                            translatedCount,
                            totalPages,
                            MangaTranslateQueueManager.TaskState.FAILED,
                            connErr
                        )
                        return BookResult(newPages, completed = false, connectionError = connErr)
                    }
                } else {
                    consecutiveConnErrors = 0
                    if (saved) {
                        newPages++
                        translatedCount = store.countTranslatedPages(galleryKey)
                        MangaTranslateQueueManager.onGalleryProgress(
                            info.gid,
                            galleryKey,
                            translatedCount,
                            totalPages,
                            page,
                            MangaTranslateQueueManager.TaskState.TRANSLATING
                        )
                    }
                }
            }

            val finalCount = store.countTranslatedPages(galleryKey)
            MangaTranslateQueueManager.onGalleryFinished(
                info.gid,
                galleryKey,
                finalCount,
                totalPages,
                if (finalCount >= totalPages) MangaTranslateQueueManager.TaskState.DONE else MangaTranslateQueueManager.TaskState.IDLE
            )
            return BookResult(newPages, completed = true)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to translate archive ${info.gid}", e)
            return BookResult(0, completed = false)
        } finally {
            try {
                archive?.close()
            } catch (_: Exception) {
            }
            try {
                uraf?.close()
            } catch (_: Exception) {
            }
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
                    gid,
                    galleryKey,
                    translatedCount,
                    totalPages,
                    page,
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
        if (stopRequested.get() || removedGids.contains(gid)) {
            return PageOutcome(false)
        }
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
                serverUrl,
                tempFile,
                sourceLang,
                galleryKey = galleryKey
            ) { call ->
                activeCall = call
                if (stopRequested.get() || removedGids.contains(gid)) {
                    call.cancel()
                }
            }
            if (stopRequested.get() || removedGids.contains(gid)) {
                return PageOutcome(false)
            }
            store.saveTranslatedPage(
                galleryKey,
                page,
                resp.imageBytes,
                isPartial = resp.untranslatedBlocks > 0
            )
            return PageOutcome(true)
        } catch (e: Throwable) {
            ExceptionUtils.throwIfFatal(e)
            if (stopRequested.get() || removedGids.contains(gid)) {
                return PageOutcome(false)
            }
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
        fun stopAll(context: Context) {
            MangaTranslateQueueManager.clearQueue(context)
            val intent = Intent(context, MangaTranslateService::class.java).apply {
                action = ACTION_STOP_ALL
            }
            if (MangaTranslateQueueManager.isRunning()) {
                ContextCompat.startForegroundService(context, intent)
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
