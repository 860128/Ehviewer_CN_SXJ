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

import com.hippo.ehviewer.dao.DownloadInfo
import kotlin.random.Random

/**
 * 本地已下载漫画随机抽取范围。
 */
enum class RandomPickScope {
    CURRENT_LIST,
    ALL_DOWNLOADED
}

/**
 * 本地已下载漫画随机挑本子的纯逻辑工具类。
 */
object DownloadRandomPicker {
    const val COUNT_ONE = 1
    const val COUNT_THREE = 3
    const val COUNT_NINE = 9

    @JvmField
    val SUPPORTED_COUNTS: IntArray = intArrayOf(COUNT_ONE, COUNT_THREE, COUNT_NINE)

    fun normalizeCount(count: Int): Int {
        return when (count) {
            COUNT_ONE, COUNT_THREE, COUNT_NINE -> count
            else -> COUNT_THREE
        }
    }

    fun isImportedArchive(info: DownloadInfo?): Boolean {
        return info != null && info.archiveUri != null && info.archiveUri.startsWith("content://")
    }

    @JvmStatic
    fun shouldRecordHistory(info: DownloadInfo?): Boolean {
        if (info == null || info.gid <= 0L || info.token.isNullOrBlank()) {
            return false
        }
        return !isImportedArchive(info) && !DownloadAlbumImporter.isLocalAlbum(info)
    }

    fun isLocallyDownloaded(info: DownloadInfo?): Boolean {
        if (info == null) {
            return false
        }
        return info.state == DownloadInfo.STATE_FINISH ||
            isImportedArchive(info) ||
            DownloadAlbumImporter.isLocalAlbum(info)
    }

    fun collectEligibleDownloads(source: List<DownloadInfo>?): List<DownloadInfo> {
        if (source.isNullOrEmpty()) {
            return emptyList()
        }
        val result = ArrayList<DownloadInfo>()
        val seenGids = HashSet<Long>()
        for (info in source) {
            if (isLocallyDownloaded(info) && seenGids.add(info.gid)) {
                result.add(info)
            }
        }
        return result
    }

    fun pickRandomBatch(
        pool: List<DownloadInfo>,
        count: Int,
        excludeGids: Set<Long> = emptySet(),
        random: Random = Random.Default
    ): List<DownloadInfo> {
        if (pool.isEmpty() || count <= 0) {
            return emptyList()
        }
        if (pool.size <= count) {
            return pool.shuffled(random)
        }
        if (excludeGids.isEmpty()) {
            return pool.shuffled(random).take(count)
        }

        val fresh = ArrayList<DownloadInfo>()
        val previous = ArrayList<DownloadInfo>()
        for (info in pool) {
            if (info.gid in excludeGids) {
                previous.add(info)
            } else {
                fresh.add(info)
            }
        }

        if (fresh.size >= count) {
            return fresh.shuffled(random).take(count)
        }

        val combined = ArrayList<DownloadInfo>(count)
        combined.addAll(fresh)
        combined.addAll(previous.shuffled(random).take(count - fresh.size))
        return combined.shuffled(random)
    }
}
