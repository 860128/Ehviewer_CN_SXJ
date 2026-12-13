package com.hippo.ehviewer.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MangaTranslateQueueLogicTest {

    @Test
    fun encodeDecodeAndMergeQueueLists_deduplicateAndPreserveOrder() {
        val raw = " 101, 202, 101, -5, invalid, 303 "
        val decoded = MangaTranslateQueueManager.decodeGidList(raw)
        assertEquals(listOf(101L, 202L, 303L), decoded)

        val current = decoded.toMutableList()
        val added = MangaTranslateQueueManager.mergeQueueLists(current, listOf(202L, 404L, 0L, 404L, 505L))
        assertEquals(listOf(404L, 505L), added)
        assertEquals(listOf(101L, 202L, 303L, 404L, 505L), current)
        assertEquals("101,202,303,404,505", MangaTranslateQueueManager.encodeGidList(current))
    }

    @Test
    fun resolveGalleryKey_handlesDownloadsAndImportedArchives() {
        val ehInfo = com.hippo.ehviewer.dao.DownloadInfo().apply {
            gid = 123456L
        }
        assertEquals("eh_123456", MangaTranslateQueueManager.resolveGalleryKey(ehInfo))

        val archiveInfo = com.hippo.ehviewer.dao.DownloadInfo().apply {
            gid = 999L
            archiveUri = "content://com.android.externalstorage.documents/tree/abc"
        }
        val key = MangaTranslateQueueManager.resolveGalleryKey(archiveInfo)
        assertTrue(key.startsWith("uri_"))
    }
}
