package com.hippo.ehviewer.download

import android.content.Context
import android.content.SharedPreferences
import com.hippo.ehviewer.dao.DownloadInfo
import java.util.concurrent.ConcurrentHashMap

/**
 * 轻量持久化本地已下载画廊的心形收藏数快照，避免改动 greenDAO DOWNLOADS 表结构，
 * 同时提供按下载时间 / 按心形收藏数稳定排序的工具方法。
 */
object DownloadFavoriteCountStore {

    @JvmField
    val SORT_MODE_TIME = 0

    @JvmField
    val SORT_MODE_FAVORITE_COUNT = 1

    const val UNKNOWN_COUNT = -1

    private const val PREFS_NAME = "download_favorite_counts"

    private val lock = Any()
    private val cache = ConcurrentHashMap<Long, Int>()

    @Volatile
    private var loaded = false

    private fun getPrefs(context: Context): SharedPreferences {
        return context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private fun ensureLoaded(context: Context?) {
        if (loaded || context == null) {
            return
        }
        synchronized(lock) {
            if (loaded) {
                return
            }
            val all = getPrefs(context).all
            for ((key, value) in all) {
                val gid = key.toLongOrNull() ?: continue
                val count = (value as? Number)?.toInt() ?: continue
                if (gid > 0L && count >= 0) {
                    cache[gid] = count
                }
            }
            loaded = true
        }
    }

    @JvmStatic
    fun put(context: Context?, gid: Long, favoriteCount: Int) {
        if (gid <= 0L || favoriteCount < 0) {
            return
        }
        if (context != null) {
            ensureLoaded(context)
        }
        cache[gid] = favoriteCount
        if (context != null) {
            getPrefs(context).edit().putInt(gid.toString(), favoriteCount).apply()
        }
    }

    @JvmStatic
    fun get(context: Context?, gid: Long): Int {
        if (gid <= 0L) {
            return UNKNOWN_COUNT
        }
        if (context != null) {
            ensureLoaded(context)
        }
        return cache[gid] ?: UNKNOWN_COUNT
    }

    @JvmStatic
    fun snapshot(context: Context?): Map<Long, Int> {
        if (context != null) {
            ensureLoaded(context)
        }
        return HashMap(cache)
    }

    /**
     * 按心形收藏数从高到低稳定排序：
     * 1) 已记录心形数的排在前面，按数量降序；
     * 2) 缺失心形数的（< 0）排在末尾；
     * 3) 同分或均缺失时保持原列表（下载时间）顺序；绝不修改输入列表。
     */
    @JvmStatic
    fun sortByFavoriteCount(
        source: List<DownloadInfo>,
        favoriteCounts: Map<Long, Int>
    ): MutableList<DownloadInfo> {
        val copy = ArrayList<DownloadInfo>(source)
        copy.sortWith { a, b ->
            val fa = favoriteCounts[a.gid] ?: UNKNOWN_COUNT
            val fb = favoriteCounts[b.gid] ?: UNKNOWN_COUNT
            when {
                fa < 0 && fb < 0 -> 0
                fa < 0 -> 1
                fb < 0 -> -1
                else -> fb.compareTo(fa)
            }
        }
        return copy
    }

    @JvmStatic
    fun isRateLimitMessage(message: String?): Boolean {
        if (message.isNullOrBlank()) {
            return false
        }
        val lower = message.lowercase()
        return lower.contains("429") ||
            lower.contains("509") ||
            lower.contains("temporarily banned") ||
            lower.contains("excessive") ||
            lower.contains("too many") ||
            lower.contains("ip address has been")
    }
}
