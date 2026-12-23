package com.hippo.ehviewer.ui.scene.download.part

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings as AndroidSettings
import android.view.LayoutInflater
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.hippo.ehviewer.R
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.translate.MangaTranslateClient
import com.hippo.ehviewer.translate.MangaTranslateDiscovery
import com.hippo.ehviewer.translate.MangaTranslateQueueManager
import com.hippo.ehviewer.translate.MangaTranslateService
import com.hippo.ehviewer.util.MiuiOptimizationHelper
import com.hippo.lib.yorozuya.collect.LongList
import com.hippo.util.IoThreadPoolExecutor

/**
 * 下载列表 AI 批量翻译入口、服务器设置与待机电池保活引导助手。
 */
object DownloadTranslateHelper {

    fun interface FilterToggleCallback {
        fun onToggle(enabled: Boolean)
    }

    @JvmStatic
    fun startTranslateSelection(context: Context?, gids: LongList?) {
        if (context == null || gids == null || gids.isEmpty) {
            return
        }
        enqueueAndToast(context, gids)
    }

    private fun enqueueAndToast(context: Context, gids: LongList) {
        MangaTranslateService.enqueueRange(context, gids)
        val serverUrl = MangaTranslateClient.normalizeServerUrl(Settings.getTranslateServerUrl())
        val host = serverUrl.removePrefix("http://").removePrefix("https://")
        val msg = if (host.isNotEmpty()) {
            context.getString(R.string.download_ai_translate_enqueued_host, gids.size(), host)
        } else {
            context.getString(R.string.download_ai_translate_enqueued, gids.size())
        }
        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
    }

    @JvmStatic
    fun showTranslateManagerDialog(context: Context?) {
        showTranslateManagerDialog(context, false, null)
    }

    @JvmStatic
    fun showTranslateManagerDialog(
        context: Context?,
        filterActive: Boolean,
        filterCallback: FilterToggleCallback?
    ) {
        if (context == null) return
        val statusSummary = MangaTranslateQueueManager.getCurrentStatusSummary(context)
            ?: context.getString(R.string.download_ai_translate_status_idle)
        val queuedCount = MangaTranslateQueueManager.getQueuedGids(context).size
        val pcActiveCount = MangaTranslateQueueManager.getPcActiveGids(context).size
        val trackedCount = MangaTranslateQueueManager.getAllTrackedGids(context).size
        val running = MangaTranslateQueueManager.isRunning()
        val serverUrl = MangaTranslateClient.normalizeServerUrl(Settings.getTranslateServerUrl())
        val serverHost = if (serverUrl.isNotEmpty()) {
            serverUrl.removePrefix("http://").removePrefix("https://")
        } else {
            context.getString(R.string.download_ai_translate_not_configured)
        }

        val items = mutableListOf<CharSequence>()
        val actions = mutableListOf<() -> Unit>()

        if (filterCallback != null) {
            if (filterActive) {
                items.add(context.getString(R.string.download_ai_translate_filter_exit))
                actions.add { filterCallback.onToggle(false) }
            } else if (trackedCount > 0) {
                items.add(context.getString(R.string.download_ai_translate_filter_show, trackedCount))
                actions.add { filterCallback.onToggle(true) }
            }
        }

        items.add(context.getString(R.string.download_ai_translate_sync_pc))
        actions.add {
            Toast.makeText(context, R.string.download_ai_translate_syncing_toast, Toast.LENGTH_SHORT).show()
            MangaTranslateQueueManager.syncPcJobsFromServerAsync(context, force = true) { msg ->
                if (!msg.isNullOrBlank()) {
                    Toast.makeText(context.applicationContext, msg, Toast.LENGTH_SHORT).show()
                }
            }
        }

        if (running || queuedCount > 0 || pcActiveCount > 0) {
            if (!running && (queuedCount > 0 || pcActiveCount > 0)) {
                items.add(context.getString(R.string.download_ai_translate_resume_queue, queuedCount + pcActiveCount))
                actions.add {
                    MangaTranslateService.resumeQueue(context)
                    Toast.makeText(context, R.string.download_ai_translate_resumed_toast, Toast.LENGTH_SHORT).show()
                }
            }
            items.add(context.getString(R.string.download_ai_translate_stop_all))
            actions.add {
                MangaTranslateService.stopAll(context)
                Toast.makeText(context, R.string.download_ai_translate_stopped_toast, Toast.LENGTH_SHORT).show()
            }
        }

        items.add(context.getString(R.string.gallery_translate_settings_with_host, serverHost))
        actions.add { showServerSettingsDialog(context, null) }

        items.add(context.getString(R.string.download_ai_translate_battery_guide))
        actions.add { showStandbyKeepAliveDialog(context) }

        val density = context.resources.displayMetrics.density
        val padH = (24 * density).toInt()
        val padTop = (12 * density).toInt()
        val padBottom = (12 * density).toInt()

        val container = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.VERTICAL
        }
        val statusView = TextView(context).apply {
            text = statusSummary
            textSize = 14f
            setPadding(padH, padTop, padH, padBottom)
            setLineSpacing(0f, 1.2f)
        }
        val divider = View(context).apply {
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                (1 * density).toInt().coerceAtLeast(1)
            )
            setBackgroundColor(0x22000000)
        }
        val listView = android.widget.ListView(context).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_list_item_1, items)
            dividerHeight = 0
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        container.addView(statusView)
        container.addView(divider)
        container.addView(listView)

        val dialog = AlertDialog.Builder(context)
            .setTitle(R.string.download_ai_translate_menu)
            .setView(container)
            .setNegativeButton(android.R.string.cancel, null)
            .create()

        listView.setOnItemClickListener { _, _, which, _ ->
            dialog.dismiss()
            actions.getOrNull(which)?.invoke()
        }
        dialog.show()
    }

    @JvmStatic
    fun showServerSettingsDialog(context: Context, onSaved: (() -> Unit)?) {
        showServerSettingsDialogInternal(context, invokeOnEmpty = false, onSaved = onSaved)
    }

    @JvmStatic
    fun showServerSettingsDialogFromSettings(context: Context, onSaved: Runnable?) {
        showServerSettingsDialogInternal(context, invokeOnEmpty = true) {
            onSaved?.run()
        }
    }

    @JvmStatic
    fun refreshSettingsPreferenceSummary(
        fragment: androidx.preference.PreferenceFragmentCompat,
        prefKey: String
    ) {
        val pref = fragment.findPreference<androidx.preference.Preference>(prefKey) ?: return
        val ctx = fragment.context ?: return
        val url = MangaTranslateClient.normalizeServerUrl(Settings.getTranslateServerUrl())
        val initialHost = if (url.isNotEmpty()) {
            url.removePrefix("http://").removePrefix("https://")
        } else {
            ctx.getString(R.string.download_ai_translate_not_configured)
        }
        pref.summary = ctx.getString(R.string.settings_ai_translate_summary_checking, initialHost)
        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
        IoThreadPoolExecutor.instance.execute {
            val resolved = MangaTranslateDiscovery.resolveOrDiscoverServer(
                currentRawUrl = url,
                autoSave = true,
                timeoutMs = 1500
            )
            val health = resolved.health
            val finalUrl = resolved.url
            mainHandler.post {
                if (!fragment.isAdded) return@post
                val currentCtx = fragment.context ?: return@post
                val latestUrl = MangaTranslateClient.normalizeServerUrl(Settings.getTranslateServerUrl())
                if (latestUrl != url && latestUrl != finalUrl) return@post
                val targetPref = fragment.findPreference<androidx.preference.Preference>(prefKey) ?: return@post
                val host = finalUrl.removePrefix("http://").removePrefix("https://")
                targetPref.summary = when {
                    health.reachable && health.llmReady -> currentCtx.getString(
                        R.string.settings_ai_translate_summary_connected,
                        host
                    )
                    health.reachable -> currentCtx.getString(
                        R.string.settings_ai_translate_summary_no_llm,
                        host
                    )
                    finalUrl.isEmpty() -> currentCtx.getString(R.string.settings_ai_translate_summary_unset)
                    else -> currentCtx.getString(
                        R.string.settings_ai_translate_summary_offline,
                        host
                    )
                }
            }
        }
    }

    private fun showServerSettingsDialogInternal(
        context: Context,
        invokeOnEmpty: Boolean,
        onSaved: (() -> Unit)?
    ) {
        val view: View = LayoutInflater.from(context).inflate(R.layout.dialog_translate_settings, null)
        val etUrl = view.findViewById<EditText>(R.id.et_translate_server_url)
        val spLang = view.findViewById<Spinner>(R.id.sp_translate_source_lang)
        val btnScan = view.findViewById<Button>(R.id.btn_translate_scan)
        val btnTest = view.findViewById<Button>(R.id.btn_translate_test)
        val tvStatus = view.findViewById<TextView>(R.id.tv_translate_test_status)

        etUrl.setText(Settings.getTranslateServerUrl())
        etUrl.setSelection(etUrl.text.length)

        val langLabels = arrayOf(
            context.getString(R.string.gallery_translate_lang_auto),
            context.getString(R.string.gallery_translate_lang_ja),
            context.getString(R.string.gallery_translate_lang_en)
        )
        val langValues = arrayOf("auto", "ja", "en")
        val adapter = ArrayAdapter(context, android.R.layout.simple_spinner_item, langLabels)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spLang.adapter = adapter
        spLang.setSelection(langValues.indexOf(Settings.getTranslateSourceLang()).coerceAtLeast(0))

        btnScan.setOnClickListener {
            tvStatus.setText(R.string.gallery_translate_scanning)
            btnScan.isEnabled = false
            btnTest.isEnabled = false
            IoThreadPoolExecutor.instance.execute {
                val found = MangaTranslateDiscovery.discoverServer()
                tvStatus.post {
                    btnScan.isEnabled = true
                    btnTest.isEnabled = true
                    if (found == null) {
                        tvStatus.setText(R.string.gallery_translate_scan_failed)
                    } else {
                        etUrl.setText(found.url)
                        etUrl.setSelection(etUrl.text.length)
                        tvStatus.text = if (found.health.llmReady) {
                            context.getString(
                                R.string.gallery_translate_scan_ok,
                                found.url,
                                found.health.ocrEngine ?: "OCR"
                            )
                        } else {
                            context.getString(R.string.gallery_translate_scan_no_llm, found.url)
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
                tvStatus.post {
                    btnScan.isEnabled = true
                    btnTest.isEnabled = true
                    tvStatus.text = when {
                        !health.reachable -> context.getString(
                            R.string.gallery_translate_test_failed,
                            health.errorMessage ?: "unreachable"
                        )
                        !health.llmReady -> context.getString(R.string.gallery_translate_test_no_llm)
                        else -> context.getString(
                            R.string.gallery_translate_test_ok,
                            health.ocrEngine ?: "OCR"
                        )
                    }
                }
            }
        }

        AlertDialog.Builder(context)
            .setTitle(R.string.gallery_translate_settings)
            .setView(view)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val normalized = MangaTranslateClient.normalizeServerUrl(etUrl.text.toString())
                Settings.putTranslateServerUrl(normalized)
                val selectedLang = langValues.getOrElse(spLang.selectedItemPosition) { "auto" }
                Settings.putTranslateSourceLang(selectedLang)
                if (invokeOnEmpty || normalized.isNotEmpty() || onSaved != null) {
                    onSaved?.invoke()
                }
            }
            .show()
    }

    private fun showStandbyKeepAliveDialog(context: Context) {
        val msg = if (MiuiOptimizationHelper.isMiuiDevice()) {
            context.getString(R.string.download_ai_translate_battery_msg_miui)
        } else {
            context.getString(R.string.download_ai_translate_battery_msg_generic)
        }
        AlertDialog.Builder(context)
            .setTitle(R.string.download_ai_translate_battery_guide)
            .setMessage(msg)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.download_ai_translate_open_battery_settings) { _, _ ->
                openBatteryOptimizationSettings(context)
            }
            .show()
    }

    private fun openBatteryOptimizationSettings(context: Context) {
        if (MiuiOptimizationHelper.openMiuiPowerSaveSettings(context)) {
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                val intent = Intent(AndroidSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                return
            } catch (_: Exception) {
            }
        }
        if (MiuiOptimizationHelper.openMiuiBatterySettings(context)) {
            return
        }
        try {
            val detailsIntent = Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", context.packageName, null)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(detailsIntent)
        } catch (_: Exception) {
            Toast.makeText(context, R.string.download_ai_translate_open_settings_failed, Toast.LENGTH_SHORT).show()
        }
    }
}
