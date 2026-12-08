/*
 * Copyright 2016 Hippo Seven
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.hippo.ehviewer.ui.scene.download.part

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.GradientDrawable
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.graphics.drawable.toDrawable
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.hippo.android.resource.AttrResources
import com.hippo.ehviewer.R
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.client.EhCacheKeyFactory
import com.hippo.ehviewer.client.EhUtils
import com.hippo.ehviewer.dao.DownloadInfo
import com.hippo.ehviewer.download.DownloadManager
import com.hippo.ehviewer.spider.SpiderDen
import com.hippo.ehviewer.spider.SpiderInfo
import com.hippo.ehviewer.widget.SimpleRatingView
import com.hippo.widget.LoadImageView
import kotlin.math.roundToInt

/**
 * 本地已下载漫画随机挑本子弹窗（支持一次随机挑 1、3 或 9 本）。
 */
class DownloadRandomPickerDialog(private val mHost: Host) {

    interface Host {
        val eHContext: Context?

        val list: List<DownloadInfo>?

        val downloadManager: DownloadManager?

        val spiderInfoMap: Map<Long?, SpiderInfo?>?

        fun getString(resId: Int): String

        fun getString(resId: Int, vararg formatArgs: Any): String

        fun runOnUiThread(runnable: Runnable)

        fun openDownloadInfo(info: DownloadInfo)

        fun openGalleryDetail(info: DownloadInfo, transitionThumb: View?)
    }

    private var mDialog: AlertDialog? = null
    private val mLocalAlbumThumbCache = HashMap<Long, Bitmap>()

    fun dismiss() {
        mDialog?.dismiss()
        mDialog = null
    }

    fun show() {
        val context = mHost.eHContext ?: return
        val currentPool = DownloadRandomPicker.collectEligibleDownloads(mHost.list)
        val allPool = DownloadRandomPicker.collectEligibleDownloads(mHost.downloadManager?.allDownloadInfoList)

        if (currentPool.isEmpty() && allPool.isEmpty()) {
            Toast.makeText(context, R.string.download_random_pick_empty, Toast.LENGTH_SHORT).show()
            return
        }

        dismiss()

        var selectedCount = DownloadRandomPicker.normalizeCount(Settings.getDownloadRandomPickCount())
        var selectedScope = if (currentPool.isNotEmpty()) {
            RandomPickScope.CURRENT_LIST
        } else {
            RandomPickScope.ALL_DOWNLOADED
        }
        var lastPickedGids: Set<Long> = emptySet()

        val rootView = LayoutInflater.from(context).inflate(R.layout.dialog_download_random_pick, null)
        val btnPick1 = rootView.findViewById<Button>(R.id.btn_pick_1)
        val btnPick3 = rootView.findViewById<Button>(R.id.btn_pick_3)
        val btnPick9 = rootView.findViewById<Button>(R.id.btn_pick_9)
        val scopeContainer = rootView.findViewById<View>(R.id.scope_container)
        val btnScopeCurrent = rootView.findViewById<Button>(R.id.btn_scope_current)
        val btnScopeAll = rootView.findViewById<Button>(R.id.btn_scope_all)
        val tvSummary = rootView.findViewById<TextView>(R.id.tv_random_summary)
        val rvPicks = rootView.findViewById<RecyclerView>(R.id.rv_random_picks)

        btnScopeCurrent.text = mHost.getString(R.string.download_random_pick_scope_current, currentPool.size)
        btnScopeAll.text = mHost.getString(R.string.download_random_pick_scope_all, allPool.size)
        btnScopeCurrent.isEnabled = currentPool.isNotEmpty()
        btnScopeAll.isEnabled = allPool.isNotEmpty()

        // If current list equals all downloaded (e.g., default/all view with identical items), keep both visible only when useful
        if (currentPool.isEmpty() || (currentPool.size == allPool.size && sameGidSet(currentPool, allPool))) {
            scopeContainer.visibility = View.GONE
        }

        val maxRecyclerHeight = (context.resources.displayMetrics.heightPixels * 0.56f).roundToInt()

        lateinit var dialog: AlertDialog
        val adapter = RandomPickAdapter(
            context = context,
            onItemClick = { info ->
                mHost.openDownloadInfo(info)
            },
            onItemLongClick = { info, thumbView ->
                dialog.dismiss()
                mHost.openGalleryDetail(info, thumbView)
            }
        )
        rvPicks.adapter = adapter
        rvPicks.itemAnimator = null

        fun activePool(): List<DownloadInfo> {
            return if (selectedScope == RandomPickScope.CURRENT_LIST && currentPool.isNotEmpty()) {
                currentPool
            } else {
                allPool
            }
        }

        fun updateControlStyles() {
            styleOptionButton(context, btnPick1, selectedCount == DownloadRandomPicker.COUNT_ONE, true)
            styleOptionButton(context, btnPick3, selectedCount == DownloadRandomPicker.COUNT_THREE, true)
            styleOptionButton(context, btnPick9, selectedCount == DownloadRandomPicker.COUNT_NINE, true)
            styleOptionButton(
                context,
                btnScopeCurrent,
                selectedScope == RandomPickScope.CURRENT_LIST,
                currentPool.isNotEmpty()
            )
            styleOptionButton(
                context,
                btnScopeAll,
                selectedScope == RandomPickScope.ALL_DOWNLOADED,
                allPool.isNotEmpty()
            )
        }

        fun applyLayoutManagerIfNeeded() {
            val wantGrid = selectedCount == DownloadRandomPicker.COUNT_NINE
            val currentlyGrid = rvPicks.layoutManager is GridLayoutManager
            if (rvPicks.layoutManager == null || wantGrid != currentlyGrid) {
                rvPicks.recycledViewPool.clear()
                rvPicks.layoutManager = if (wantGrid) {
                    GridLayoutManager(context, 3)
                } else {
                    LinearLayoutManager(context)
                }
            }
            adapter.gridMode = wantGrid
        }

        fun constrainRecyclerHeight() {
            val lp = rvPicks.layoutParams
            lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
            rvPicks.layoutParams = lp
            rvPicks.post {
                if (rvPicks.height > maxRecyclerHeight) {
                    val constrained = rvPicks.layoutParams
                    constrained.height = maxRecyclerHeight
                    rvPicks.layoutParams = constrained
                }
            }
        }

        fun reroll(avoidLast: Boolean) {
            val pool = activePool()
            val exclude = if (avoidLast) lastPickedGids else emptySet()
            val picked = DownloadRandomPicker.pickRandomBatch(pool, selectedCount, exclude)
            lastPickedGids = picked.mapTo(HashSet()) { it.gid }

            applyLayoutManagerIfNeeded()
            adapter.submitList(picked)
            updateControlStyles()

            tvSummary.text = if (picked.size < selectedCount) {
                mHost.getString(R.string.download_random_pick_summary_limited, picked.size, selectedCount)
            } else {
                mHost.getString(R.string.download_random_pick_summary, picked.size, pool.size)
            }
            constrainRecyclerHeight()
        }

        btnPick1.setOnClickListener {
            if (selectedCount != DownloadRandomPicker.COUNT_ONE) {
                selectedCount = DownloadRandomPicker.COUNT_ONE
                Settings.putDownloadRandomPickCount(selectedCount)
                reroll(avoidLast = false)
            }
        }
        btnPick3.setOnClickListener {
            if (selectedCount != DownloadRandomPicker.COUNT_THREE) {
                selectedCount = DownloadRandomPicker.COUNT_THREE
                Settings.putDownloadRandomPickCount(selectedCount)
                reroll(avoidLast = false)
            }
        }
        btnPick9.setOnClickListener {
            if (selectedCount != DownloadRandomPicker.COUNT_NINE) {
                selectedCount = DownloadRandomPicker.COUNT_NINE
                Settings.putDownloadRandomPickCount(selectedCount)
                reroll(avoidLast = false)
            }
        }
        btnScopeCurrent.setOnClickListener {
            if (currentPool.isNotEmpty() && selectedScope != RandomPickScope.CURRENT_LIST) {
                selectedScope = RandomPickScope.CURRENT_LIST
                lastPickedGids = emptySet()
                reroll(avoidLast = false)
            }
        }
        btnScopeAll.setOnClickListener {
            if (allPool.isNotEmpty() && selectedScope != RandomPickScope.ALL_DOWNLOADED) {
                selectedScope = RandomPickScope.ALL_DOWNLOADED
                lastPickedGids = emptySet()
                reroll(avoidLast = false)
            }
        }

        dialog = AlertDialog.Builder(context)
            .setTitle(R.string.download_random_pick)
            .setView(rootView)
            .setPositiveButton(R.string.download_random_pick_reroll, null)
            .setNegativeButton(R.string.download_random_pick_close, null)
            .setOnDismissListener {
                mDialog = null
                mLocalAlbumThumbCache.clear()
            }
            .create()

        mDialog = dialog
        dialog.show()
        // Intercept positive button click after show() so "Shuffle again" does not close the dialog.
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            reroll(avoidLast = true)
        }

        reroll(avoidLast = false)
    }

    private fun sameGidSet(a: List<DownloadInfo>, b: List<DownloadInfo>): Boolean {
        if (a.size != b.size) {
            return false
        }
        val gidsA = a.mapTo(HashSet(a.size)) { it.gid }
        for (info in b) {
            if (info.gid !in gidsA) {
                return false
            }
        }
        return true
    }

    private fun styleOptionButton(context: Context, button: Button, selected: Boolean, enabled: Boolean) {
        val density = context.resources.displayMetrics.density
        val bg = GradientDrawable().apply {
            cornerRadius = 6f * density
            if (selected) {
                setColor(AttrResources.getAttrColor(context, R.attr.widgetColorThemePrimary))
            } else {
                setColor(Color.TRANSPARENT)
                setStroke((1f * density).roundToInt().coerceAtLeast(1), AttrResources.getAttrColor(context, R.attr.dividerColor))
            }
        }
        button.background = bg
        if (selected) {
            button.setTextColor(Color.WHITE)
            button.setTypeface(null, Typeface.BOLD)
        } else if (!enabled) {
            button.setTextColor(AttrResources.getAttrColor(context, android.R.attr.textColorSecondary))
            button.setTypeface(null, Typeface.NORMAL)
        } else {
            button.setTextColor(AttrResources.getAttrColor(context, android.R.attr.textColorPrimary))
            button.setTypeface(null, Typeface.NORMAL)
        }
    }

    private inner class RandomPickAdapter(
        private val context: Context,
        private val onItemClick: (DownloadInfo) -> Unit,
        private val onItemLongClick: (DownloadInfo, View) -> Unit
    ) : RecyclerView.Adapter<RandomPickHolder>() {

        private val inflater = LayoutInflater.from(context)
        private val items = ArrayList<DownloadInfo>()
        var gridMode: Boolean = false

        @SuppressLint("NotifyDataSetChanged")
        fun submitList(newItems: List<DownloadInfo>) {
            items.clear()
            items.addAll(newItems)
            notifyDataSetChanged()
        }

        override fun getItemViewType(position: Int): Int {
            return if (gridMode) VIEW_TYPE_GRID else VIEW_TYPE_LIST
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RandomPickHolder {
            val layoutId = if (viewType == VIEW_TYPE_GRID) {
                R.layout.item_download_random_grid
            } else {
                R.layout.item_download_random_list
            }
            val itemView = inflater.inflate(layoutId, parent, false)
            val holder = RandomPickHolder(itemView)
            if (viewType == VIEW_TYPE_GRID && parent.measuredWidth > 0) {
                val marginPx = (6f * context.resources.displayMetrics.density).roundToInt()
                val cellWidth = (parent.measuredWidth / 3) - marginPx
                if (cellWidth > 0) {
                    val lp = holder.thumb.layoutParams
                    lp.height = (cellWidth * 1.42f).roundToInt()
                    holder.thumb.layoutParams = lp
                }
            }
            return holder
        }

        override fun onBindViewHolder(holder: RandomPickHolder, position: Int) {
            val info = items[position]
            val importedArchive = DownloadRandomPicker.isImportedArchive(info)
            val localAlbum = DownloadAlbumImporter.isLocalAlbum(info)
            val localImport = importedArchive || localAlbum

            var displayTitle = EhUtils.getSuitableTitle(info) ?: ""
            if (importedArchive) {
                displayTitle = "📦 $displayTitle"
            } else if (localAlbum) {
                displayTitle = "📁 $displayTitle"
            }
            holder.title.text = displayTitle

            holder.uploader?.let { uploaderView ->
                uploaderView.text = info.uploader
                uploaderView.visibility = if (info.uploader.isNullOrEmpty()) View.GONE else View.VISIBLE
            }
            holder.rating?.rating = if (localImport) 5.0f else info.rating

            val categoryText: String?
            val categoryColor: Int
            if (localImport) {
                categoryText = mHost.getString(R.string.imported_archive_category)
                categoryColor = -0xb350b0
            } else {
                categoryText = EhUtils.getCategory(info.category)
                categoryColor = EhUtils.getCategoryColor(info.category)
            }
            holder.category.text = categoryText
            holder.category.setBackgroundColor(categoryColor)

            val spiderInfo = mHost.spiderInfoMap?.get(info.gid)
            if (spiderInfo != null && spiderInfo.pages > 0) {
                val startPage = spiderInfo.startPage + 1
                holder.readProgress.text = "$startPage/${spiderInfo.pages}"
                holder.readProgress.visibility = View.VISIBLE
            } else {
                holder.readProgress.visibility = View.GONE
            }

            bindThumb(holder.thumb, info, importedArchive, localAlbum)

            holder.itemView.setOnClickListener {
                onItemClick(info)
            }
            holder.itemView.setOnLongClickListener {
                onItemLongClick(info, holder.thumb)
                true
            }
        }

        override fun getItemCount(): Int = items.size

        private fun bindThumb(
            thumb: LoadImageView,
            info: DownloadInfo,
            importedArchive: Boolean,
            localAlbum: Boolean
        ) {
            if (importedArchive) {
                thumb.setTag(R.id.thumb, null)
                thumb.load(R.drawable.v_archive_hh_primary_x48)
                return
            }
            if (localAlbum) {
                loadLocalAlbumThumb(thumb, info)
                return
            }
            thumb.setTag(R.id.thumb, null)
            thumb.load(
                EhCacheKeyFactory.getThumbKey(info.gid),
                info.thumb,
                ThumbDataContainer(info),
                true,
                false
            )
        }

        private fun loadLocalAlbumThumb(thumb: LoadImageView, info: DownloadInfo) {
            val gid = info.gid
            thumb.setTag(R.id.thumb, gid)
            val cached = mLocalAlbumThumbCache[gid]
            if (cached != null && !cached.isRecycled) {
                thumb.load(BitmapDrawable(context.resources, cached))
                return
            }
            thumb.load(Color.TRANSPARENT.toDrawable())
            Thread {
                val bitmap = decodeLocalAlbumThumb(info)
                mHost.runOnUiThread {
                    if (mDialog?.isShowing != true || thumb.getTag(R.id.thumb) != gid) {
                        return@runOnUiThread
                    }
                    if (bitmap != null && !bitmap.isRecycled) {
                        mLocalAlbumThumbCache[gid] = bitmap
                        thumb.load(BitmapDrawable(context.resources, bitmap))
                    }
                }
            }.start()
        }

        private fun decodeLocalAlbumThumb(info: DownloadInfo): Bitmap? {
            val dir = SpiderDen.getGalleryDownloadDir(info)
            if (dir == null || !dir.isDirectory) {
                return null
            }
            var thumbFile = dir.findFile(".thumb")
            if (thumbFile == null) {
                thumbFile = SpiderDen.findImageFile(dir, 0)
            }
            if (thumbFile == null) {
                return null
            }
            return try {
                thumbFile.openInputStream().use { boundsStream ->
                    val options = BitmapFactory.Options().apply {
                        inJustDecodeBounds = true
                    }
                    BitmapFactory.decodeStream(boundsStream, null, options)
                    val targetSize = 180
                    var sampleSize = 1
                    if (options.outHeight > targetSize || options.outWidth > targetSize) {
                        val halfHeight = options.outHeight / 2
                        val halfWidth = options.outWidth / 2
                        while ((halfHeight / sampleSize) >= targetSize && (halfWidth / sampleSize) >= targetSize) {
                            sampleSize *= 2
                        }
                    }
                    options.inJustDecodeBounds = false
                    options.inSampleSize = sampleSize
                    options.inPreferredConfig = Bitmap.Config.RGB_565
                    thumbFile.openInputStream().use { decodeStream ->
                        BitmapFactory.decodeStream(decodeStream, null, options)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to decode local album thumb for gid=$info.gid", e)
                null
            }
        }
    }

    private class RandomPickHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        val thumb: LoadImageView = itemView.findViewById(R.id.thumb)
        val title: TextView = itemView.findViewById(R.id.title)
        val uploader: TextView? = itemView.findViewById(R.id.uploader)
        val rating: SimpleRatingView? = itemView.findViewById(R.id.rating)
        val category: TextView = itemView.findViewById(R.id.category)
        val readProgress: TextView = itemView.findViewById(R.id.read_progress)
    }

    companion object {
        private const val TAG = "DownloadRandomPickerDlg"
        private const val VIEW_TYPE_LIST = 0
        private const val VIEW_TYPE_GRID = 1
    }
}
