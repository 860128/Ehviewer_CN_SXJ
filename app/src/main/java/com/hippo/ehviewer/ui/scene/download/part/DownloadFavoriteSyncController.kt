package com.hippo.ehviewer.ui.scene.download.part

import android.app.Activity
import android.content.Context
import android.content.DialogInterface
import android.util.Log
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.hippo.app.ProgressDialog
import com.hippo.ehviewer.EhApplication
import com.hippo.ehviewer.R
import com.hippo.ehviewer.client.EhEngine
import com.hippo.ehviewer.client.EhUrl
import com.hippo.ehviewer.dao.DownloadInfo
import com.hippo.ehviewer.download.DownloadFavoriteCountStore
import com.hippo.ehviewer.download.DownloadManager
import com.hippo.util.ExceptionUtils
import com.hippo.util.IoThreadPoolExecutor
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 批量补全本地已下载画廊的心形收藏数快照：
 * - 单线程严格限速（约 2s/本）逐页拉取详情页 favoriteCount
 * - 每成功一本立即持久化，支持取消与断点续补
 * - 遇到 429/509 等限流提示立即停止，连续错误达到阈值自动暂停
 */
class DownloadFavoriteSyncController(private val mHost: Host) {

    interface Host {
        val eHContext: Context?

        val downloadManager: DownloadManager?

        fun runOnUiThread(runnable: Runnable)

        fun getString(resId: Int): String

        fun getString(resId: Int, vararg formatArgs: Any): String

        fun onFavoriteCountsUpdated()
    }

    private var mConfirmDialog: AlertDialog? = null
    private var mProgressDialog: ProgressDialog? = null
    private var mCancelled = AtomicBoolean(false)
    private val mRunning = AtomicBoolean(false)

    fun show() {
        val context = mHost.eHContext ?: return
        val manager = mHost.downloadManager ?: return
        if (mRunning.get()) {
            mProgressDialog?.show()
            return
        }

        val allDownloads = ArrayList(manager.allDownloadInfoList)
        val eligible = ArrayList<DownloadInfo>()
        val seenGids = HashSet<Long>()
        for (info in allDownloads) {
            if (info.gid > 0 &&
                !info.token.isNullOrBlank() &&
                !DownloadRandomPicker.isImportedArchive(info) &&
                !DownloadAlbumImporter.isLocalAlbum(info) &&
                seenGids.add(info.gid)
            ) {
                eligible.add(info)
            }
        }

        if (eligible.isEmpty()) {
            Toast.makeText(context, R.string.download_sync_fav_none_eligible, Toast.LENGTH_SHORT).show()
            return
        }

        IoThreadPoolExecutor.instance.execute {
            val missing = ArrayList<DownloadInfo>()
            for (info in eligible) {
                if (DownloadFavoriteCountStore.get(context, info.gid) < 0) {
                    missing.add(info)
                }
            }

            mHost.runOnUiThread {
                val uiContext = mHost.eHContext ?: return@runOnUiThread
                if (!isContextValid(uiContext)) {
                    return@runOnUiThread
                }

                mConfirmDialog?.dismiss()
                if (missing.isEmpty()) {
                    val estMin = maxOf(1, (eligible.size * 2 + 59) / 60)
                    mConfirmDialog = AlertDialog.Builder(uiContext)
                        .setTitle(R.string.download_sync_fav_title)
                        .setMessage(
                            mHost.getString(
                                R.string.download_sync_fav_all_present_msg,
                                eligible.size,
                                estMin
                            )
                        )
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(R.string.download_sync_fav_refresh_all) { _, _ ->
                            startSync(eligible)
                        }
                        .show()
                } else {
                    val estMin = maxOf(1, (missing.size * 2 + 59) / 60)
                    mConfirmDialog = AlertDialog.Builder(uiContext)
                        .setTitle(R.string.download_sync_fav_title)
                        .setMessage(
                            mHost.getString(
                                R.string.download_sync_fav_confirm_message,
                                missing.size,
                                eligible.size,
                                estMin
                            )
                        )
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(R.string.download_sync_fav_start) { _, _ ->
                            startSync(missing)
                        }
                        .show()
                }
            }
        }
    }

    private fun startSync(targets: List<DownloadInfo>) {
        val context = mHost.eHContext ?: return
        if (targets.isEmpty() || !isContextValid(context) || !mRunning.compareAndSet(false, true)) {
            return
        }
        val appContext = context.applicationContext
        val cancelFlag = AtomicBoolean(false)
        mCancelled = cancelFlag

        val total = targets.size
        val progressDialog = ProgressDialog(context).apply {
            setTitle(R.string.download_sync_fav_title)
            setMessage(mHost.getString(R.string.download_sync_fav_progress, 0, total, 0, 0))
            setProgressStyle(ProgressDialog.STYLE_HORIZONTAL)
            setIndeterminate(false)
            setMax(total)
            setProgress(0)
            setCancelable(false)
            setButton(DialogInterface.BUTTON_NEGATIVE, mHost.getString(android.R.string.cancel)) { _, _ ->
                cancelFlag.set(true)
            }
        }
        mProgressDialog = progressDialog
        progressDialog.show()

        IoThreadPoolExecutor.instance.execute {
            var processed = 0
            var synced = 0
            var unavailable = 0
            var failed = 0
            var consecutiveErrors = 0
            var rateLimited = false
            var stoppedByErrors = false

            try {
                val httpClient = EhApplication.getOkHttpClient(appContext)
                for (info in targets) {
                    if (cancelFlag.get()) {
                        break
                    }

                    try {
                        val url = EhUrl.getGalleryDetailUrl(info.gid, info.token)
                        val detail = EhEngine.getGalleryDetail(null, httpClient, url)
                        DownloadFavoriteCountStore.put(appContext, info.gid, detail.favoriteCount)
                        synced++
                        consecutiveErrors = 0
                    } catch (e: Throwable) {
                        ExceptionUtils.throwIfFatal(e)
                        Log.w(TAG, "Failed to fetch detail for gid=${info.gid}", e)
                        val msg = e.message
                        if (DownloadFavoriteCountStore.isRateLimitMessage(msg)) {
                            rateLimited = true
                            break
                        } else if (isUnavailableGalleryMessage(msg)) {
                            unavailable++
                        } else {
                            failed++
                            consecutiveErrors++
                            if (consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) {
                                stoppedByErrors = true
                                break
                            }
                        }
                    }

                    processed++
                    val curProcessed = processed
                    val curSynced = synced
                    val curSkippedOrFailed = unavailable + failed
                    mHost.runOnUiThread {
                        val uiContext = mHost.eHContext ?: return@runOnUiThread
                        if (isContextValid(uiContext) && mProgressDialog?.isShowing == true) {
                            mProgressDialog?.setProgress(curProcessed)
                            mProgressDialog?.setMessage(
                                mHost.getString(
                                    R.string.download_sync_fav_progress,
                                    curProcessed,
                                    total,
                                    curSynced,
                                    curSkippedOrFailed
                                )
                            )
                        }
                    }

                    if (processed < total && !cancelFlag.get()) {
                        val delayMs = BASE_DELAY_MS + ((processed * 73L) % JITTER_RANGE_MS)
                        var slept = 0L
                        while (slept < delayMs && !cancelFlag.get()) {
                            try {
                                Thread.sleep(100L)
                            } catch (_: InterruptedException) {
                                break
                            }
                            slept += 100L
                        }
                    }
                }
            } finally {
                mRunning.set(false)
                val wasCancelled = cancelFlag.get()
                val finalSynced = synced
                val finalSkippedOrFailed = unavailable + failed
                val finalProcessed = processed
                mHost.runOnUiThread {
                    dismissProgressDialog()
                    val uiContext = mHost.eHContext ?: appContext
                    val msg = when {
                        rateLimited -> mHost.getString(R.string.download_sync_fav_rate_limited, finalSynced)
                        stoppedByErrors -> mHost.getString(R.string.download_sync_fav_stopped_errors, finalSynced)
                        wasCancelled -> mHost.getString(
                            R.string.download_sync_fav_cancelled,
                            finalSynced,
                            finalProcessed
                        )
                        else -> mHost.getString(
                            R.string.download_sync_fav_done,
                            finalSynced,
                            finalSkippedOrFailed
                        )
                    }
                    Toast.makeText(uiContext, msg, Toast.LENGTH_LONG).show()
                    mHost.onFavoriteCountsUpdated()
                }
            }
        }
    }

    private fun isUnavailableGalleryMessage(message: String?): Boolean {
        if (message.isNullOrBlank()) {
            return false
        }
        val lower = message.lowercase()
        return lower.contains("404") ||
            lower.contains("not available") ||
            lower.contains("removed") ||
            lower.contains("expunged")
    }

    private fun dismissProgressDialog() {
        val dialog = mProgressDialog ?: return
        val context = mHost.eHContext
        if (context == null || isContextValid(context)) {
            try {
                if (dialog.isShowing) {
                    dialog.dismiss()
                }
            } catch (e: IllegalArgumentException) {
                ExceptionUtils.throwIfFatal(e)
            }
        }
        mProgressDialog = null
    }

    private fun isContextValid(context: Context): Boolean {
        if (context is Activity) {
            return !context.isFinishing && !context.isDestroyed
        }
        return true
    }

    fun destroy() {
        mCancelled.set(true)
        mConfirmDialog?.dismiss()
        mConfirmDialog = null
        dismissProgressDialog()
    }

    companion object {
        private const val TAG = "DownloadFavSyncCtrl"
        private const val BASE_DELAY_MS = 2000L
        private const val JITTER_RANGE_MS = 350L
        private const val MAX_CONSECUTIVE_ERRORS = 5
    }
}
