package com.hippo.ehviewer.translate

import android.app.Activity
import android.content.DialogInterface
import android.os.Handler
import android.os.Looper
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
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 阅读器内 WiFi 漫画翻译交互控制器：支持单页翻译、原文/译文切换、批量翻译与服务器设置。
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

    private var activeMenuDialog: AlertDialog? = null
    private var activeSettingsDialog: AlertDialog? = null
    private var activeProgressDialog: ProgressDialog? = null

    fun onTranslateButtonClick(currentPage: Int) {
        if (currentPage < 0) {
            return
        }
        val serverUrl = MangaTranslateClient.normalizeServerUrl(Settings.getTranslateServerUrl())
        if (store.hasTranslatedPage(provider.galleryKey, currentPage)) {
            val nextShow = !provider.isShowTranslated
            provider.setShowTranslated(nextShow)
            Settings.putTranslateShowByDefault(nextShow)
            onStateChanged.run()
            Toast.makeText(
                activity,
                if (nextShow) R.string.gallery_translate_switched_translated else R.string.gallery_translate_switched_original,
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        if (serverUrl.isEmpty()) {
            showSettingsDialog {
                translateSinglePage(currentPage, forceRetranslate = false)
            }
            return
        }
        translateSinglePage(currentPage, forceRetranslate = false)
    }

    fun showTranslateMenu(currentPage: Int, totalPages: Int) {
        if (!isActivityValid()) {
            return
        }
        activeMenuDialog?.dismiss()
        val hasCurrentCached = currentPage >= 0 && store.hasTranslatedPage(provider.galleryKey, currentPage)
        val cachedCount = store.countTranslatedPages(provider.galleryKey)

        val items = arrayOf<CharSequence>(
            activity.getString(
                if (hasCurrentCached) R.string.gallery_translate_retranslate_page else R.string.gallery_translate_current_page
            ),
            activity.getString(
                if (provider.isShowTranslated) R.string.gallery_translate_show_original else R.string.gallery_translate_show_translated
            ),
            activity.getString(R.string.gallery_translate_batch),
            activity.getString(R.string.gallery_translate_clear_cache, cachedCount),
            activity.getString(R.string.gallery_translate_settings)
        )

        activeMenuDialog = AlertDialog.Builder(activity)
            .setTitle(R.string.gallery_translate_menu_title)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> translateSinglePage(currentPage, forceRetranslate = hasCurrentCached)
                    1 -> {
                        val nextShow = !provider.isShowTranslated
                        provider.setShowTranslated(nextShow)
                        Settings.putTranslateShowByDefault(nextShow)
                        onStateChanged.run()
                        Toast.makeText(
                            activity,
                            if (nextShow) R.string.gallery_translate_switched_translated else R.string.gallery_translate_switched_original,
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    2 -> batchTranslate(currentPage.coerceAtLeast(0), totalPages)
                    3 -> {
                        val removed = store.clearGallery(provider.galleryKey)
                        provider.clearCache()
                        provider.notifyDataChanged()
                        onStateChanged.run()
                        Toast.makeText(
                            activity,
                            activity.getString(R.string.gallery_translate_cache_cleared, removed),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    4 -> showSettingsDialog(null)
                }
            }
            .show()
    }

    fun translateSinglePage(page: Int, forceRetranslate: Boolean) {
        if (page < 0) {
            return
        }
        val serverUrl = MangaTranslateClient.normalizeServerUrl(Settings.getTranslateServerUrl())
        if (serverUrl.isEmpty()) {
            showSettingsDialog {
                translateSinglePage(page, forceRetranslate)
            }
            return
        }
        if (!forceRetranslate && store.hasTranslatedPage(provider.galleryKey, page)) {
            if (!provider.isShowTranslated) {
                provider.setShowTranslated(true)
                Settings.putTranslateShowByDefault(true)
            }
            provider.notifyPageTranslated(page)
            onStateChanged.run()
            return
        }
        if (!singleInFlight.compareAndSet(false, true)) {
            return
        }

        Toast.makeText(
            activity,
            activity.getString(R.string.gallery_translate_translating_page, page + 1),
            Toast.LENGTH_SHORT
        ).show()

        val sourceLang = Settings.getTranslateSourceLang()
        IoThreadPoolExecutor.instance.execute {
            val tempFile = File(activity.cacheDir, "tr_src_${System.nanoTime()}_$page.jpg")
            try {
                if (!provider.saveOriginalPage(page, tempFile) || !tempFile.isFile || tempFile.length() <= 0L) {
                    runOnUi {
                        if (isActivityValid()) {
                            Toast.makeText(activity, R.string.gallery_translate_page_not_ready, Toast.LENGTH_SHORT).show()
                        }
                    }
                    return@execute
                }

                val response = MangaTranslateClient.translateImage(serverUrl, tempFile, sourceLang)
                store.saveTranslatedPage(provider.galleryKey, page, response.imageBytes)

                runOnUi {
                    if (!isActivityValid()) {
                        return@runOnUi
                    }
                    if (!provider.isShowTranslated) {
                        provider.setShowTranslated(true)
                        Settings.putTranslateShowByDefault(true)
                    }
                    provider.notifyPageTranslated(page)
                    onStateChanged.run()

                    val msg = if (response.translatedBlocks > 0) {
                        val sec = String.format(Locale.US, "%.1fs", response.elapsedMs / 1000.0)
                        activity.getString(R.string.gallery_translate_page_done, page + 1, response.translatedBlocks, sec)
                    } else {
                        activity.getString(R.string.gallery_translate_page_no_text, page + 1)
                    }
                    Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
                }
            } catch (e: Throwable) {
                ExceptionUtils.throwIfFatal(e)
                runOnUi {
                    if (isActivityValid()) {
                        Toast.makeText(
                            activity,
                            activity.getString(R.string.gallery_translate_failed, e.message ?: e.javaClass.simpleName),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            } finally {
                tempFile.delete()
                singleInFlight.set(false)
            }
        }
    }

    fun batchTranslate(startPage: Int, totalPages: Int) {
        if (totalPages <= 0) {
            return
        }
        val serverUrl = MangaTranslateClient.normalizeServerUrl(Settings.getTranslateServerUrl())
        if (serverUrl.isEmpty()) {
            showSettingsDialog {
                batchTranslate(startPage, totalPages)
            }
            return
        }
        if (batchRunning.get()) {
            activeProgressDialog?.show()
            return
        }

        val from = startPage.coerceIn(0, totalPages - 1)
        val pendingPages = ArrayList<Int>()
        var skippedCached = 0
        for (p in from until totalPages) {
            if (store.hasTranslatedPage(provider.galleryKey, p)) {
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

        val progressDialog = ProgressDialog(activity).apply {
            setTitle(R.string.gallery_translate_batch_title)
            setMessage(activity.getString(R.string.gallery_translate_batch_progress, 0, pendingPages.size, skippedCached))
            setProgressStyle(ProgressDialog.STYLE_HORIZONTAL)
            setIndeterminate(false)
            setMax(pendingPages.size)
            setProgress(0)
            setCancelable(false)
            setButton(DialogInterface.BUTTON_NEGATIVE, activity.getString(android.R.string.cancel)) { _, _ ->
                cancelFlag.set(true)
            }
        }
        activeProgressDialog = progressDialog
        progressDialog.show()

        val sourceLang = Settings.getTranslateSourceLang()
        IoThreadPoolExecutor.instance.execute {
            var doneCount = 0
            var failCount = 0
            try {
                for ((idx, page) in pendingPages.withIndex()) {
                    if (cancelFlag.get()) {
                        break
                    }
                    val tempFile = File(activity.cacheDir, "tr_batch_${System.nanoTime()}_$page.jpg")
                    try {
                        if (!provider.saveOriginalPage(page, tempFile) || !tempFile.isFile || tempFile.length() <= 0L) {
                            failCount++
                        } else {
                            val resp = MangaTranslateClient.translateImage(serverUrl, tempFile, sourceLang)
                            store.saveTranslatedPage(provider.galleryKey, page, resp.imageBytes)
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
                    } finally {
                        tempFile.delete()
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
                val wasCancelled = cancelFlag.get()
                runOnUi {
                    dismissProgressDialog()
                    if (isActivityValid()) {
                        val summary = if (wasCancelled) {
                            activity.getString(R.string.gallery_translate_batch_cancelled, doneCount)
                        } else {
                            activity.getString(R.string.gallery_translate_batch_done, doneCount, failCount)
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

        btnTest.setOnClickListener {
            val rawUrl = etUrl.text.toString()
            tvStatus.setText(R.string.gallery_translate_testing)
            btnTest.isEnabled = false
            IoThreadPoolExecutor.instance.execute {
                val health = MangaTranslateClient.checkHealth(rawUrl)
                runOnUi {
                    if (!isActivityValid()) {
                        return@runOnUi
                    }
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
                val selectedLang = langValues.getOrElse(spLang.selectedItemPosition) { "auto" }
                Settings.putTranslateSourceLang(selectedLang)
                if (normalized.isNotEmpty()) {
                    onSaved?.invoke()
                }
            }
            .show()
    }

    fun destroy() {
        batchCancelled.set(true)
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
}
