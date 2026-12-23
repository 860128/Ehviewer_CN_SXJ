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

    @Test
    fun parseGidFromGalleryKey_andResolveGidForPcJob() {
        assertEquals(123456L, MangaTranslateQueueManager.parseGidFromGalleryKey("eh_123456"))
        assertEquals(-1L, MangaTranslateQueueManager.parseGidFromGalleryKey("uri_abcdef123456"))
        assertEquals(-1L, MangaTranslateQueueManager.parseGidFromGalleryKey("eh_bad"))

        val jobWithGid = MangaTranslateClient.PcJobInfo(
            jobId = "eh_555", galleryKey = "eh_555", gid = 555L, title = "A",
            status = "queued", totalPages = 3, uploadedPages = emptySet(),
            donePages = emptySet(), partialPages = emptySet(), failedPages = emptyMap()
        )
        assertEquals(555L, MangaTranslateQueueManager.resolveGidForPcJob(jobWithGid))

        val jobWithoutGid = jobWithGid.copy(gid = -1L, galleryKey = "eh_888999")
        assertEquals(888999L, MangaTranslateQueueManager.resolveGidForPcJob(jobWithoutGid))
    }

    @Test
    fun mergeTrackedGidLists_preservesOrderAndDeduplicates() {
        val merged = MangaTranslateQueueManager.mergeTrackedGidLists(
            pending = listOf(101L, 202L, -1L),
            pcActive = listOf(202L, 303L),
            liveActive = listOf(303L, 404L, 101L)
        )
        assertEquals(listOf(101L, 202L, 303L, 404L), merged)
    }
}
