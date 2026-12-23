package com.hippo.ehviewer.translate

import android.app.Activity
import android.content.DialogInterface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.hippo.app.ProgressDialog
import com.hippo.ehviewer.R
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.gallery.TranslatedGalleryProvider
import com.hippo.util.ExceptionUtils
import com.hippo.util.IoThreadPoolExecutor
import okhttp3.Call
import java.io.File
import java.util.Collections
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 阅读器内 WiFi 漫画翻译交互控制器：支持单页翻译、翻页自动续译 + 下一页预译、原文/译文切换、批量翻译与服务器设置。
 */
class GalleryTranslateController(
    private val activity: Activity,
    private val provider: TranslatedGalleryProvider,
    private val store: MangaTranslationStore,
    private val onStateChanged: Runnable
) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val singleInFlight = AtomicBoolean(false)
    private val batchRunning = AtomicBoolean(false)
    private var batchCancelled = AtomicBoolean(false)
    private val destroyed = AtomicBoolean(false)

    @Volatile
    private var autoTranslateEnabled = false

    @Volatile
    private var totalPagesCount = 0

    private val currentVisiblePage = AtomicInteger(-1)
    private val pendingAutoPage = AtomicInteger(-1)
    private val partialRetriedPages = Collections.synchronizedSet(HashSet<Int>())

    @Volatile
    private var activeSingleCall: Call? = null

    @Volatile
    private var activeBatchCall: Call? = null

    @Volatile
    private var lastConnectedServerUrl: String? = null

    private var activeMenuDialog: AlertDialog? = null
    private var activeSettingsDialog: AlertDialog? = null
    private var activeProgressDialog: ProgressDialog? = null
    private var statusView: TextView? = null
    private var statusTickerRunnable: Runnable? = null
    private var statusHideRunnable: Runnable? = null
    private val statusOwner = AtomicInteger(OWNER_NONE)

    fun attachStatusView(view: TextView?) {
        statusView = view
    }

    fun isAutoTranslateEnabled(): Boolean = autoTranslateEnabled

    fun restoreAutoTranslate(enabled: Boolean, currentPage: Int, totalPages: Int) {
        if (totalPages > 0) {
            totalPagesCount = totalPages
        }
        if (currentPage >= 0) {
            currentVisiblePage.set(currentPage)
        }
        if (enabled && !destroyed.get()) {
            autoTranslateEnabled = true
            onPageChanged(currentPage, totalPages)
        }
    }

    private fun isPageDoneForAutoOrBatch(page: Int): Boolean {
        if (store.hasCompleteTranslatedPage(provider.galleryKey, page)) {
            return true
        }
        return store.hasTranslatedPage(provider.galleryKey, page) && partialRetriedPages.contains(page)
    }

    private fun startStatusTicker(owner: Int, formatter: (Int) -> String) {
        val startElapsed = SystemClock.elapsedRealtime()
        runOnUi {
            if (destroyed.get()) {
                return@runOnUi
            }
            if (owner == OWNER_SINGLE && batchRunning.get()) {
                return@runOnUi
            }
            clearStatusCallbacks()
            statusOwner.set(owner)
            val tv = statusView ?: return@runOnUi
            if (!isActivityValid()) {
                return@runOnUi
            }
            val ticker = object : Runnable {
                override fun run() {
                    if (statusOwner.get() != owner) {
                        return
                    }
                    val target = statusView ?: return
                    if (!isActivityValid()) {
                        return
                    }
                    val sec = ((SystemClock.elapsedRealtime() - startElapsed) / 1000L).toInt().coerceAtLeast(0)
                    target.text = formatter(sec)
                    target.visibility = if (Settings.getTranslateShowStatusPill()) View.VISIBLE else View.GONE
                    mainHandler.postDelayed(this, 1000L)
                }
            }
            statusTickerRunnable = ticker
            ticker.run()
        }
    }

    private fun showTransientStatus(owner: Int, text: String, durationMs: Long = 1600L) {
        runOnUi {
            if (owner == OWNER_SINGLE && (batchRunning.get() || statusOwner.get() == OWNER_BATCH)) {
                return@runOnUi
            }
            clearStatusCallbacks()
            statusOwner.set(owner)
            if (!Settings.getTranslateShowStatusPill()) {
                statusView?.visibility = View.GONE
                return@runOnUi
            }
            val tv = statusView ?: return@runOnUi
            if (!isActivityValid()) {
                return@runOnUi
            }
            tv.text = text
            tv.visibility = View.VISIBLE
            val hideTask = Runnable {
                if (isActivityValid() && statusOwner.get() == owner) {
                    statusView?.visibility = View.GONE
                    statusOwner.set(OWNER_NONE)
                }
            }
            statusHideRunnable = hideTask
            mainHandler.postDelayed(hideTask, durationMs)
        }
    }

    private fun clearStatusTicker(owner: Int) {
        runOnUi {
            if (statusOwner.get() == owner) {
                clearStatusCallbacks()
                statusOwner.set(OWNER_NONE)
                statusView?.visibility = View.GONE
            }
        }
    }

    private fun clearStatusCallbacks() {
        statusTickerRunnable?.let { mainHandler.removeCallbacks(it) }
        statusTickerRunnable = null
        statusHideRunnable?.let { mainHandler.removeCallbacks(it) }
        statusHideRunnable = null
    }

    fun updateTotalPages(totalPages: Int) {
        if (totalPages > 0) {
            totalPagesCount = totalPages
        }
    }

    fun onPageChanged(page: Int, totalPages: Int) {
        if (page >= 0) {
            currentVisiblePage.set(page)
        }
        if (totalPages > 0) {
            totalPagesCount = totalPages
        }
        if (!autoTranslateEnabled || !provider.isShowTranslated || batchRunning.get() || destroyed.get() || page < 0) {
            return
        }
        if (isPageDoneForAutoOrBatch(page)) {
            val next = page + 1
            if (totalPagesCount > 0 && next < totalPagesCount && !isPageDoneForAutoOrBatch(next)) {
                translateSinglePage(next, forceRetranslate = false, isPrefetch = true)
            }
            return
        }
        if (store.isPartialPage(provider.galleryKey, page)) {
            partialRetriedPages.add(page)
        }
        translateSinglePage(page, forceRetranslate = store.isPartialPage(provider.galleryKey, page), isPrefetch = false)
    }

    fun onTranslateButtonClick(currentPage: Int) {
        if (currentPage < 0) {
            return
        }
        currentVisiblePage.set(currentPage)
        if (store.hasTranslatedPage(provider.galleryKey, currentPage)) {
            val nextShow = !provider.isShowTranslated
            autoTranslateEnabled = nextShow
            if (!nextShow) {
                pendingAutoPage.set(-1)
            }
            provider.setShowTranslated(nextShow)
            Settings.putTranslateShowByDefault(nextShow)
            onStateChanged.run()
            Toast.makeText(
                activity,
                if (nextShow) R.string.gallery_translate_switched_translated else R.string.gallery_translate_switched_original,
                Toast.LENGTH_SHORT
            ).show()
            if (nextShow) {
                scheduleNextAutoWork()
            }
            return
        }
        autoTranslateEnabled = true
        translateSinglePage(currentPage, forceRetranslate = false, isPrefetch = false)
    }

    fun showTranslateMenu(currentPage: Int, totalPages: Int) {
        if (!isActivityValid()) {
            return
        }
        val effectiveTotal = if (totalPages > 0) totalPages else provider.size()
        if (currentPage >= 0) {
            currentVisiblePage.set(currentPage)
        }
        if (effectiveTotal > 0) {
            totalPagesCount = effectiveTotal
        }
        activeMenuDialog?.dismiss()
        val hasCurrentCached = currentPage >= 0 && store.hasTranslatedPage(provider.galleryKey, currentPage)
        val cachedCount = store.countTranslatedPages(provider.galleryKey)
        val savedUrl = MangaTranslateClient.normalizeServerUrl(Settings.getTranslateServerUrl())
        val displayHost = if (savedUrl.isNotEmpty()) {
            savedUrl.removePrefix("http://").removePrefix("https://")
        } else {
            activity.getString(R.string.download_ai_translate_not_configured)
        }
        val settingsTitle = activity.getString(R.string.gallery_translate_settings_with_host, displayHost)

        val showStatusPill = Settings.getTranslateShowStatusPill()
        val items = arrayOf<CharSequence>(
            activity.getString(
                if (hasCurrentCached) R.string.gallery_translate_retranslate_page else R.string.gallery_translate_current_page
            ),
            activity.getString(
                if (autoTranslateEnabled) R.string.gallery_translate_auto_on else R.string.gallery_translate_auto_off
            ),
            activity.getString(
                if (showStatusPill) R.string.gallery_translate_status_pill_on else R.string.gallery_translate_status_pill_off
            ),
            activity.getString(
                if (provider.isShowTranslated) R.string.gallery_translate_show_original else R.string.gallery_translate_show_translated
            ),
            activity.getString(R.string.gallery_translate_batch),
            activity.getString(R.string.gallery_translate_clear_cache, cachedCount),
            settingsTitle
        )

        activeMenuDialog = AlertDialog.Builder(activity)
            .setTitle(R.string.gallery_translate_menu_title)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> translateSinglePage(currentPage, forceRetranslate = hasCurrentCached, isPrefetch = false)
                    1 -> {
                        val nextAuto = !autoTranslateEnabled
                        if (nextAuto) {
                            enableAutoTranslate(currentPage, effectiveTotal)
                        } else {
                            autoTranslateEnabled = false
                            pendingAutoPage.set(-1)
                            Toast.makeText(activity, R.string.gallery_translate_auto_disabled_toast, Toast.LENGTH_SHORT).show()
                        }
                    }
                    2 -> {
                        val nextShowPill = !Settings.getTranslateShowStatusPill()
                        Settings.putTranslateShowStatusPill(nextShowPill)
                        statusView?.visibility = if (nextShowPill && statusTickerRunnable != null) {
                            View.VISIBLE
                        } else {
                            View.GONE
                        }
                        Toast.makeText(
                            activity,
                            if (nextShowPill) R.string.gallery_translate_status_pill_shown_toast else R.string.gallery_translate_status_pill_hidden_toast,
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    3 -> {
                        val nextShow = !provider.isShowTranslated
                        if (!nextShow) {
                            autoTranslateEnabled = false
                        }
                        provider.setShowTranslated(nextShow)
                        Settings.putTranslateShowByDefault(nextShow)
                        onStateChanged.run()
                        Toast.makeText(
                            activity,
                            if (nextShow) R.string.gallery_translate_switched_translated else R.string.gallery_translate_switched_original,
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    4 -> batchTranslate(currentPage.coerceAtLeast(0), effectiveTotal)
                    5 -> {
                        val removed = store.clearGallery(provider.galleryKey)
                        provider.clearCache()
                        provider.notifyPagesRefresh()
                        MangaTranslateQueueManager.notifyStoreChanged(activity.applicationContext, provider.galleryKey)
                        onStateChanged.run()
                        Toast.makeText(
                            activity,
                            activity.getString(R.string.gallery_translate_cache_cleared, removed),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    6 -> showSettingsDialog(null)
                }
            }
            .show()
    }

    private fun enableAutoTranslate(currentPage: Int, effectiveTotal: Int) {
        autoTranslateEnabled = true
        if (!provider.isShowTranslated) {
            provider.setShowTranslated(true)
            Settings.putTranslateShowByDefault(true)
            onStateChanged.run()
        }
        Toast.makeText(activity, R.string.gallery_translate_auto_enabled_toast, Toast.LENGTH_SHORT).show()
        onPageChanged(currentPage, effectiveTotal)
    }

    fun translateSinglePage(page: Int, forceRetranslate: Boolean) {
        translateSinglePage(page, forceRetranslate, isPrefetch = false)
    }

    fun translateSinglePage(page: Int, forceRetranslate: Boolean, isPrefetch: Boolean) {
        if (destroyed.get() || page < 0) {
            return
        }
        val initialServerUrl = MangaTranslateClient.normalizeServerUrl(Settings.getTranslateServerUrl())
        if (!forceRetranslate && store.hasTranslatedPage(provider.galleryKey, page)) {
            if (!provider.isShowTranslated && !isPrefetch) {
                provider.setShowTranslated(true)
                Settings.putTranslateShowByDefault(true)
            }
            if (!isPrefetch) {
                provider.notifyPageTranslated(page)
                onStateChanged.run()
                val next = page + 1
                if (autoTranslateEnabled && totalPagesCount > 0 && next < totalPagesCount && !isPageDoneForAutoOrBatch(next)) {
                    val retryPartial = store.isPartialPage(provider.galleryKey, next)
                    if (retryPartial) {
                        partialRetriedPages.add(next)
                    }
                    translateSinglePage(next, forceRetranslate = retryPartial, isPrefetch = true)
                }
            }
            return
        }
        if (batchRunning.get()) {
            return
        }
        if (!singleInFlight.compareAndSet(false, true)) {
            if (!isPrefetch) {
                pendingAutoPage.set(page)
            }
            return
        }

        if (!isPrefetch && initialServerUrl.isNotEmpty() && lastConnectedServerUrl == initialServerUrl) {
            Toast.makeText(
                activity,
                activity.getString(R.string.gallery_translate_translating_page, page + 1),
                Toast.LENGTH_SHORT
            ).show()
        }

        val sourceLang = Settings.getTranslateSourceLang()
        IoThreadPoolExecutor.instance.execute {
            val tempFile = File(activity.cacheDir, "tr_src_${System.nanoTime()}_$page.jpg")
            var succeededWithResult: MangaTranslateClient.TranslateResponse? = null
            var activeServerUrl = initialServerUrl
            try {
                startStatusTicker(OWNER_SINGLE) { sec ->
                    activity.getString(R.string.gallery_translate_status_waiting, page + 1, sec)
                }
                val ready = provider.saveOriginalPageWaitReady(
                    page,
                    tempFile,
                    timeoutMs = 12_000L
                ) { destroyed.get() || batchRunning.get() }
                if (!ready || !tempFile.isFile || tempFile.length() <= 0L) {
                    clearStatusTicker(OWNER_SINGLE)
                    if (!isPrefetch && !batchRunning.get()) {
                        autoTranslateEnabled = false
                        runOnUi {
                            if (isActivityValid()) {
                                Toast.makeText(activity, R.string.gallery_translate_page_not_ready, Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                    return@execute
                }

                if (activeServerUrl.isEmpty() || lastConnectedServerUrl != activeServerUrl) {
                    var health = if (activeServerUrl.isNotEmpty()) {
                        val initialHost = activeServerUrl.removePrefix("http://").removePrefix("https://")
                        startStatusTicker(OWNER_SINGLE) { sec ->
                            activity.getString(R.string.gallery_translate_status_connecting, initialHost, sec)
                        }
                        MangaTranslateClient.checkHealthFast(activeServerUrl)
                    } else {
                        null
                    }
                    if (health == null || !health.reachable) {
                        startStatusTicker(OWNER_SINGLE) { sec ->
                            activity.getString(R.string.gallery_translate_status_scanning, sec)
                        }
                        val found = MangaTranslateDiscovery.discoverServer(timeoutMs = 2400)
                        if (found != null) {
                            activeServerUrl = found.url
                            health = found.health
                            Settings.putTranslateServerUrl(found.url)
                        }
                    }
                    val activeHost = if (activeServerUrl.isNotEmpty()) {
                        activeServerUrl.removePrefix("http://").removePrefix("https://")
                    } else {
                        activity.getString(R.string.download_ai_translate_not_configured)
                    }
                    if (health == null || !health.reachable) {
                        throw java.io.IOException(
                            if (activeServerUrl.isEmpty()) {
                                activity.getString(R.string.gallery_translate_scan_failed)
                            } else {
                                activity.getString(
                                    R.string.gallery_translate_connect_failed,
                                    activeHost,
                                    health?.errorMessage ?: "unreachable"
                                )
                            }
                        )
                    }
                    if (!health.llmReady) {
                        throw java.io.IOException(
                            activity.getString(R.string.gallery_translate_connect_no_llm, activeHost)
                        )
                    }
                    lastConnectedServerUrl = activeServerUrl
                    if (!isPrefetch) {
                        runOnUi {
                            if (isActivityValid()) {
                                Toast.makeText(
                                    activity,
                                    activity.getString(R.string.gallery_translate_connected_toast, activeHost, page + 1),
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    }
                }

                startStatusTicker(OWNER_SINGLE) { sec ->
                    val resId = if (isPrefetch) {
                        R.string.gallery_translate_status_prefetching
                    } else {
                        R.string.gallery_translate_status_translating
                    }
                    activity.getString(resId, page + 1, sec)
                }
                MangaTranslateQueueManager.acquireReaderPriority()
                val response = try {
                    MangaTranslateClient.translateImage(
                        activeServerUrl,
                        tempFile,
                        sourceLang,
                        galleryKey = provider.galleryKey
                    ) { call ->
                        activeSingleCall = call
                        if (destroyed.get()) {
                            call.cancel()
                        }
                    }
                } finally {
                    MangaTranslateQueueManager.releaseReaderPriority()
                }
                val isPartial = response.untranslatedBlocks > 0
                if (isPrefetch && store.isPartialPage(provider.galleryKey, page)) {
                    partialRetriedPages.add(page)
                }
                store.saveTranslatedPage(provider.galleryKey, page, response.imageBytes, isPartial = isPartial)
                MangaTranslateQueueManager.notifyStoreChanged(activity.applicationContext, provider.galleryKey)
                succeededWithResult = response

                runOnUi {
                    if (!isActivityValid()) {
                        return@runOnUi
                    }
                    if (!provider.isShowTranslated && !isPrefetch) {
                        provider.setShowTranslated(true)
                        Settings.putTranslateShowByDefault(true)
                    }
                    provider.notifyPageTranslated(page)
                    onStateChanged.run()

                    val sec = String.format(Locale.US, "%.1fs", response.elapsedMs / 1000.0)
                    showTransientStatus(
                        OWNER_SINGLE,
                        activity.getString(R.string.gallery_translate_status_done, page + 1, sec),
                        1600L
                    )
                    if (!isPrefetch) {
                        val msg = if (response.translatedBlocks > 0) {
                            activity.getString(R.string.gallery_translate_page_done, page + 1, response.translatedBlocks, sec)
                        } else {
                            activity.getString(R.string.gallery_translate_page_no_text, page + 1)
                        }
                        Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Throwable) {
                ExceptionUtils.throwIfFatal(e)
                if (e is java.io.IOException) {
                    lastConnectedServerUrl = null
                }
                clearStatusTicker(OWNER_SINGLE)
                val cancelledByBatchOrDestroy = destroyed.get() || batchRunning.get()
                if (!cancelledByBatchOrDestroy) {
                    autoTranslateEnabled = false
                    val errText = e.message ?: e.javaClass.simpleName
                    runOnUi {
                        if (isActivityValid()) {
                            val resId = if (isPrefetch) R.string.gallery_translate_auto_paused else R.string.gallery_translate_failed
                            Toast.makeText(
                                activity,
                                activity.getString(resId, errText),
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
            } finally {
                activeSingleCall = null
                tempFile.delete()
                if (succeededWithResult == null) {
                    clearStatusTicker(OWNER_SINGLE)
                }
                singleInFlight.set(false)
                scheduleNextAutoWork()
            }
        }
    }

    private fun scheduleNextAutoWork() {
        runOnUi {
            if (destroyed.get() || batchRunning.get() || !autoTranslateEnabled || !provider.isShowTranslated || !isActivityValid()) {
                return@runOnUi
            }
            val effectiveTotal = if (totalPagesCount > 0) totalPagesCount else provider.size()
            val cur = currentVisiblePage.get()
            val wanted = pendingAutoPage.getAndSet(-1)

            if (cur >= 0 && !isPageDoneForAutoOrBatch(cur)) {
                val retryPartial = store.isPartialPage(provider.galleryKey, cur)
                if (retryPartial) {
                    partialRetriedPages.add(cur)
                }
                translateSinglePage(cur, forceRetranslate = retryPartial, isPrefetch = false)
            } else if (wanted >= 0 && !isPageDoneForAutoOrBatch(wanted)) {
                val retryPartial = store.isPartialPage(provider.galleryKey, wanted)
                if (retryPartial) {
                    partialRetriedPages.add(wanted)
                }
                translateSinglePage(wanted, forceRetranslate = retryPartial, isPrefetch = false)
            } else if (cur >= 0 && effectiveTotal > 0 && cur + 1 < effectiveTotal && !isPageDoneForAutoOrBatch(cur + 1)) {
                val retryPartial = store.isPartialPage(provider.galleryKey, cur + 1)
                if (retryPartial) {
                    partialRetriedPages.add(cur + 1)
                }
                translateSinglePage(cur + 1, forceRetranslate = retryPartial, isPrefetch = true)
            }
        }
    }

    fun batchTranslate(startPage: Int, totalPages: Int) {
        val effectiveTotal = if (totalPages > 0) totalPages else provider.size()
        if (effectiveTotal <= 0) {
            return
        }
        val initialServerUrl = MangaTranslateClient.normalizeServerUrl(Settings.getTranslateServerUrl())
        if (batchRunning.get()) {
            activeProgressDialog?.show()
            return
        }

        val from = startPage.coerceIn(0, effectiveTotal - 1)
        val pendingPages = ArrayList<Int>()
        var skippedCached = 0
        for (p in from until effectiveTotal) {
            if (isPageDoneForAutoOrBatch(p)) {
                skippedCached++
            } else {
                pendingPages.add(p)
            }
        }

        if (pendingPages.isEmpty()) {
            Toast.makeText(activity, R.string.gallery_translate_batch_all_cached, Toast.LENGTH_SHORT).show()
            return
        }

        if (!batchRunning.compareAndSet(false, true)) {
            return
        }
        val cancelFlag = AtomicBoolean(false)
        batchCancelled = cancelFlag

        val firstPage = pendingPages[0]
        val progressDialog = ProgressDialog(activity).apply {
            setTitle(R.string.gallery_translate_batch_title)
            setMessage(
                activity.getString(
                    R.string.gallery_translate_batch_translating,
                    firstPage + 1,
                    0,
                    pendingPages.size,
                    skippedCached
                )
            )
            setProgressStyle(ProgressDialog.STYLE_HORIZONTAL)
            setIndeterminate(false)
            setMax(pendingPages.size)
            setProgress(0)
            setCancelable(false)
            setButton(DialogInterface.BUTTON_NEGATIVE, activity.getString(android.R.string.cancel)) { _, _ ->
                cancelFlag.set(true)
                activeBatchCall?.cancel()
            }
        }
        activeProgressDialog = progressDialog
        progressDialog.show()

        val sourceLang = Settings.getTranslateSourceLang()
        IoThreadPoolExecutor.instance.execute {
            var doneCount = 0
            var failCount = 0
            var firstError: String? = null
            try {
                // H4: Wait for any in-flight single-page / prefetch request before uploading in batch so the same page is never sent twice.
                while (singleInFlight.get() && !cancelFlag.get() && !destroyed.get()) {
                    try {
                        Thread.sleep(200L)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }

                startStatusTicker(OWNER_BATCH) { sec ->
                    activity.getString(R.string.gallery_translate_status_scanning, sec)
                }
                val resolved = MangaTranslateDiscovery.resolveOrDiscoverServer(
                    currentRawUrl = initialServerUrl,
                    autoSave = true,
                    timeoutMs = 2400
                )
                if (!resolved.health.reachable || resolved.url.isEmpty()) {
                    firstError = resolved.health.errorMessage ?: activity.getString(R.string.gallery_translate_scan_failed)
                    failCount = pendingPages.size
                    return@execute
                }
                val serverUrl = resolved.url
                lastConnectedServerUrl = serverUrl

                for ((idx, page) in pendingPages.withIndex()) {
                    if (cancelFlag.get() || destroyed.get()) {
                        break
                    }
                    runOnUi {
                        if (isActivityValid() && activeProgressDialog?.isShowing == true) {
                            activeProgressDialog?.setMessage(
                                activity.getString(
                                    R.string.gallery_translate_batch_translating,
                                    page + 1,
                                    idx,
                                    pendingPages.size,
                                    skippedCached
                                )
                            )
                        }
                    }

                    if (isPageDoneForAutoOrBatch(page)) {
                        doneCount++
                    } else {
                        val wasPartial = store.isPartialPage(provider.galleryKey, page)
                        if (wasPartial) {
                            partialRetriedPages.add(page)
                        }
                        val tempFile = File(activity.cacheDir, "tr_batch_${System.nanoTime()}_$page.jpg")
                        try {
                            startStatusTicker(OWNER_BATCH) { sec ->
                                activity.getString(
                                    R.string.gallery_translate_status_batch,
                                    page + 1,
                                    idx + 1,
                                    pendingPages.size,
                                    sec
                                )
                            }
                            val ready = provider.saveOriginalPageWaitReady(
                                page,
                                tempFile,
                                timeoutMs = 25_000L
                            ) { cancelFlag.get() || destroyed.get() }
                            if (!ready || !tempFile.isFile || tempFile.length() <= 0L) {
                                failCount++
                                if (firstError == null) {
                                    firstError = "第 ${page + 1} 页原图未就绪"
                                }
                            } else {
                                MangaTranslateQueueManager.acquireReaderPriority()
                                val resp = try {
                                    MangaTranslateClient.translateImage(
                        serverUrl,
                        tempFile,
                        sourceLang,
                        galleryKey = provider.galleryKey
                    ) { call ->
                                        activeBatchCall = call
                                        if (cancelFlag.get() || destroyed.get()) {
                                            call.cancel()
                                        }
                                    }
                                } finally {
                                    MangaTranslateQueueManager.releaseReaderPriority()
                                }
                                store.saveTranslatedPage(
                                    provider.galleryKey,
                                    page,
                                    resp.imageBytes,
                                    isPartial = resp.untranslatedBlocks > 0
                                )
                                MangaTranslateQueueManager.notifyStoreChanged(activity.applicationContext, provider.galleryKey)
                                doneCount++
                                runOnUi {
                                    if (isActivityValid()) {
                                        if (!provider.isShowTranslated) {
                                            provider.setShowTranslated(true)
                                            Settings.putTranslateShowByDefault(true)
                                        }
                                        provider.notifyPageTranslated(page)
                                        onStateChanged.run()
                                    }
                                }
                            }
                        } catch (e: Throwable) {
                            ExceptionUtils.throwIfFatal(e)
                            failCount++
                            if (firstError == null) {
                                firstError = e.message ?: e.javaClass.simpleName
                            }
                        } finally {
                            activeBatchCall = null
                            tempFile.delete()
                        }
                    }

                    val completed = idx + 1
                    runOnUi {
                        if (isActivityValid() && activeProgressDialog?.isShowing == true) {
                            activeProgressDialog?.setProgress(completed)
                            activeProgressDialog?.setMessage(
                                activity.getString(
                                    R.string.gallery_translate_batch_progress,
                                    completed,
                                    pendingPages.size,
                                    skippedCached
                                )
                            )
                        }
                    }
                }
            } finally {
                batchRunning.set(false)
                clearStatusTicker(OWNER_BATCH)
                val wasCancelled = cancelFlag.get()
                val errSummary = firstError
                runOnUi {
                    dismissProgressDialog()
                    if (isActivityValid()) {
                        val summary = when {
                            wasCancelled -> activity.getString(R.string.gallery_translate_batch_cancelled, doneCount)
                            failCount > 0 && errSummary != null -> activity.getString(
                                R.string.gallery_translate_batch_done_with_error,
                                doneCount,
                                failCount,
                                errSummary
                            )
                            else -> activity.getString(R.string.gallery_translate_batch_done, doneCount, failCount)
                        }
                        Toast.makeText(activity, summary, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    fun showSettingsDialog(onSaved: (() -> Unit)?) {
        if (!isActivityValid()) {
            return
        }
        activeSettingsDialog?.dismiss()
        val view: View = LayoutInflater.from(activity).inflate(R.layout.dialog_translate_settings, null)
        val etUrl = view.findViewById<EditText>(R.id.et_translate_server_url)
        val spLang = view.findViewById<Spinner>(R.id.sp_translate_source_lang)
        val btnScan = view.findViewById<Button>(R.id.btn_translate_scan)
        val btnTest = view.findViewById<Button>(R.id.btn_translate_test)
        val tvStatus = view.findViewById<TextView>(R.id.tv_translate_test_status)

        etUrl.setText(Settings.getTranslateServerUrl())
        etUrl.setSelection(etUrl.text.length)

        val langLabels = arrayOf(
            activity.getString(R.string.gallery_translate_lang_auto),
            activity.getString(R.string.gallery_translate_lang_ja),
            activity.getString(R.string.gallery_translate_lang_en)
        )
        val langValues = arrayOf("auto", "ja", "en")
        val adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_item, langLabels)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spLang.adapter = adapter
        val currentLangIdx = langValues.indexOf(Settings.getTranslateSourceLang()).coerceAtLeast(0)
        spLang.setSelection(currentLangIdx)

        btnScan.setOnClickListener {
            tvStatus.setText(R.string.gallery_translate_scanning)
            btnScan.isEnabled = false
            btnTest.isEnabled = false
            IoThreadPoolExecutor.instance.execute {
                val found = MangaTranslateDiscovery.discoverServer()
                runOnUi {
                    if (!isActivityValid()) {
                        return@runOnUi
                    }
                    btnScan.isEnabled = true
                    btnTest.isEnabled = true
                    if (found == null) {
                        tvStatus.setText(R.string.gallery_translate_scan_failed)
                    } else {
                        etUrl.setText(found.url)
                        etUrl.setSelection(etUrl.text.length)
                        tvStatus.text = if (found.health.llmReady) {
                            activity.getString(
                                R.string.gallery_translate_scan_ok,
                                found.url,
                                found.health.ocrEngine ?: "OCR"
                            )
                        } else {
                            activity.getString(R.string.gallery_translate_scan_no_llm, found.url)
                        }
                    }
                }
            }
        }

        btnTest.setOnClickListener {
            val rawUrl = etUrl.text.toString()
            tvStatus.setText(R.string.gallery_translate_testing)
            btnScan.isEnabled = false
            btnTest.isEnabled = false
            IoThreadPoolExecutor.instance.execute {
                val health = MangaTranslateClient.checkHealth(rawUrl)
                runOnUi {
                    if (!isActivityValid()) {
                        return@runOnUi
                    }
                    btnScan.isEnabled = true
                    btnTest.isEnabled = true
                    tvStatus.text = when {
                        !health.reachable -> activity.getString(
                            R.string.gallery_translate_test_failed,
                            health.errorMessage ?: "unreachable"
                        )
                        !health.llmReady -> activity.getString(R.string.gallery_translate_test_no_llm)
                        else -> activity.getString(
                            R.string.gallery_translate_test_ok,
                            health.ocrEngine ?: "OCR"
                        )
                    }
                }
            }
        }

        activeSettingsDialog = AlertDialog.Builder(activity)
            .setTitle(R.string.gallery_translate_settings)
            .setView(view)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val normalized = MangaTranslateClient.normalizeServerUrl(etUrl.text.toString())
                Settings.putTranslateServerUrl(normalized)
                lastConnectedServerUrl = null
                val selectedLang = langValues.getOrElse(spLang.selectedItemPosition) { "auto" }
                Settings.putTranslateSourceLang(selectedLang)
                onSaved?.invoke()
            }
            .show()
    }

    fun destroy() {
        destroyed.set(true)
        autoTranslateEnabled = false
        pendingAutoPage.set(-1)
        batchCancelled.set(true)
        activeSingleCall?.cancel()
        activeSingleCall = null
        activeBatchCall?.cancel()
        activeBatchCall = null
        clearStatusCallbacks()
        statusOwner.set(OWNER_NONE)
        statusView?.visibility = View.GONE
        statusView = null
        activeMenuDialog?.dismiss()
        activeMenuDialog = null
        activeSettingsDialog?.dismiss()
        activeSettingsDialog = null
        dismissProgressDialog()
    }

    private fun dismissProgressDialog() {
        val dlg = activeProgressDialog ?: return
        if (isActivityValid()) {
            try {
                if (dlg.isShowing) {
                    dlg.dismiss()
                }
            } catch (e: IllegalArgumentException) {
                ExceptionUtils.throwIfFatal(e)
            }
        }
        activeProgressDialog = null
    }

    private fun runOnUi(block: () -> Unit) {
        mainHandler.post(block)
    }

    private fun isActivityValid(): Boolean {
        return !activity.isFinishing && !activity.isDestroyed
    }

    companion object {
        private const val OWNER_NONE = 0
        private const val OWNER_SINGLE = 1
        private const val OWNER_BATCH = 2
    }
}
