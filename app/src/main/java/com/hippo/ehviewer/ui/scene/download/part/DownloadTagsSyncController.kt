package com.hippo.ehviewer.ui.scene.download.part

import android.app.Activity
import android.content.Context
import android.content.DialogInterface
import android.util.Log
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.hippo.app.ProgressDialog
import com.hippo.ehviewer.EhApplication
import com.hippo.ehviewer.EhDB
import com.hippo.ehviewer.R
import com.hippo.ehviewer.client.EhEngine
import com.hippo.ehviewer.client.EhUrl
import com.hippo.ehviewer.client.data.GalleryInfo
import com.hippo.ehviewer.dao.DownloadInfo
import com.hippo.ehviewer.download.DownloadManager
import com.hippo.ehviewer.sync.GalleryTagsHelper
import com.hippo.util.ExceptionUtils
import com.hippo.util.IoThreadPoolExecutor
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 批量补全本地已下载画廊的标签元数据（仅通过 gdata API 拉取文本标签，不重新下载图片）。
 */
class DownloadTagsSyncController(private val mHost: Host) {

    interface Host {
        val eHContext: Context?

        val downloadManager: DownloadManager?

        fun runOnUiThread(runnable: Runnable)

        fun getString(resId: Int): String

        fun getString(resId: Int, vararg formatArgs: Any): String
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
            Toast.makeText(context, R.string.download_sync_tags_none_eligible, Toast.LENGTH_SHORT).show()
            return
        }

        IoThreadPoolExecutor.instance.execute {
            val existingTags = EhDB.getAllGalleryTags()
            val hasTagsGids = HashSet<Long>(existingTags.size)
            for (gt in existingTags) {
                if (GalleryTagsHelper.hasAnyTags(gt)) {
                    hasTagsGids.add(gt.gid)
                }
            }

            val missing = ArrayList<DownloadInfo>()
            for (info in eligible) {
                if (info.gid !in hasTagsGids) {
                    val memTags = info.simpleTags
                    if (memTags != null && memTags.isNotEmpty() &&
                        GalleryTagsHelper.upsertFromTagStrings(info.gid, memTags.toList())
                    ) {
                        hasTagsGids.add(info.gid)
                    } else {
                        missing.add(info)
                    }
                }
            }

            mHost.runOnUiThread {
                val uiContext = mHost.eHContext ?: return@runOnUiThread
                if (!isContextValid(uiContext)) {
                    return@runOnUiThread
                }
                if (missing.isEmpty()) {
                    Toast.makeText(
                        uiContext,
                        mHost.getString(R.string.download_sync_tags_all_present, eligible.size),
                        Toast.LENGTH_SHORT
                    ).show()
                    return@runOnUiThread
                }

                mConfirmDialog?.dismiss()
                mConfirmDialog = AlertDialog.Builder(uiContext)
                    .setTitle(R.string.download_sync_tags)
                    .setMessage(
                        mHost.getString(
                            R.string.download_sync_tags_confirm_message,
                            missing.size,
                            eligible.size
                        )
                    )
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.download_sync_tags_start) { _, _ ->
                        startSync(missing)
                    }
                    .show()
            }
        }
    }

    private fun startSync(missing: List<DownloadInfo>) {
        val context = mHost.eHContext ?: return
        if (!isContextValid(context) || !mRunning.compareAndSet(false, true)) {
            return
        }
        val appContext = context.applicationContext
        val cancelFlag = AtomicBoolean(false)
        mCancelled = cancelFlag

        val progressDialog = ProgressDialog(context).apply {
            setTitle(R.string.download_sync_tags)
            setMessage(mHost.getString(R.string.download_sync_tags_progress, 0, missing.size))
            setProgressStyle(ProgressDialog.STYLE_HORIZONTAL)
            setIndeterminate(false)
            setMax(missing.size)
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
            var failed = 0
            try {
                val httpClient = EhApplication.getOkHttpClient(appContext)
                val referer = EhUrl.getReferer()
                val total = missing.size
                var index = 0

                while (index < total && !cancelFlag.get()) {
                    val end = minOf(index + MAX_BATCH_SIZE, total)
                    val batch = ArrayList<GalleryInfo>(end - index)
                    for (i in index until end) {
                        val src = missing[i]
                        batch.add(GalleryInfo().apply {
                            gid = src.gid
                            token = src.token
                        })
                    }

                    try {
                        EhEngine.fillGalleryListByApi(null, httpClient, batch, referer)
                        for (gi in batch) {
                            val tags = gi.simpleTags
                            if (tags != null && tags.isNotEmpty() &&
                                GalleryTagsHelper.upsertFromTagStrings(gi.gid, tags.toList())
                            ) {
                                synced++
                                mHost.downloadManager?.getDownloadInfo(gi.gid)?.let { dl ->
                                    dl.simpleTags = tags
                                    dl.tgList = null
                                }
                            } else {
                                failed++
                            }
                        }
                    } catch (e: Throwable) {
                        ExceptionUtils.throwIfFatal(e)
                        Log.w(TAG, "Batch tag sync failed at offset $index", e)
                        failed += batch.size
                    }

                    processed += batch.size
                    val currentProcessed = processed
                    mHost.runOnUiThread {
                        val uiContext = mHost.eHContext ?: return@runOnUiThread
                        if (isContextValid(uiContext) && mProgressDialog?.isShowing == true) {
                            mProgressDialog?.setProgress(currentProcessed)
                            mProgressDialog?.setMessage(
                                mHost.getString(
                                    R.string.download_sync_tags_progress,
                                    currentProcessed,
                                    total
                                )
                            )
                        }
                    }

                    index = end
                    if (index < total && !cancelFlag.get()) {
                        var slept = 0L
                        while (slept < BATCH_DELAY_MS && !cancelFlag.get()) {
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
                mHost.runOnUiThread {
                    dismissProgressDialog()
                    val uiContext = mHost.eHContext ?: appContext
                    val msg = if (wasCancelled) {
                        mHost.getString(R.string.download_sync_tags_cancelled, synced, processed)
                    } else {
                        mHost.getString(R.string.download_sync_tags_done, synced, failed)
                    }
                    Toast.makeText(uiContext, msg, Toast.LENGTH_LONG).show()
                }
            }
        }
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
        private const val TAG = "DownloadTagsSyncCtrl"
        private const val MAX_BATCH_SIZE = 25
        private const val BATCH_DELAY_MS = 900L
    }
}
