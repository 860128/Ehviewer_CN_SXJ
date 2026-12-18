package com.hippo.ehviewer.download

import com.hippo.ehviewer.dao.DownloadInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadFavoriteCountStoreTest {

    private fun info(gid: Long, title: String = "g$gid"): DownloadInfo {
        return DownloadInfo(gid).apply {
            this.title = title
        }
    }

    @Test
    fun sortByFavoriteCountDescendingPlacesMissingLastAndPreservesTieOrder() {
        val g1 = info(101L, "newer-low")
        val g2 = info(102L, "missing-first")
        val g3 = info(103L, "tie-earlier")
        val g4 = info(104L, "highest")
        val g5 = info(105L, "tie-later")
        val g6 = info(106L, "missing-second")

        val source = listOf(g1, g2, g3, g4, g5, g6)
        val counts = mapOf(
            101L to 12,
            103L to 500,
            104L to 3200,
            105L to 500
        )

        val sorted = DownloadFavoriteCountStore.sortByFavoriteCount(source, counts)

        assertNotSame(source, sorted)
        assertEquals(listOf(104L, 103L, 105L, 101L, 102L, 106L), sorted.map { it.gid })
        // Input list must remain untouched in original order
        assertEquals(listOf(101L, 102L, 103L, 104L, 105L, 106L), source.map { it.gid })
    }

    @Test
    fun isRateLimitMessageDetectsCommonThrottleErrors() {
        assertTrue(DownloadFavoriteCountStore.isRateLimitMessage("HTTP 429 Too Many Requests"))
        assertTrue(DownloadFavoriteCountStore.isRateLimitMessage("509 Bandwidth Limit Exceeded"))
        assertTrue(DownloadFavoriteCountStore.isRateLimitMessage("Your IP address has been temporarily banned"))
        assertTrue(DownloadFavoriteCountStore.isRateLimitMessage("Excessive requests"))
        assertFalse(DownloadFavoriteCountStore.isRateLimitMessage("HTTP 404 Not Found"))
        assertFalse(DownloadFavoriteCountStore.isRateLimitMessage(null))
        assertFalse(DownloadFavoriteCountStore.isRateLimitMessage(""))
    }
}
