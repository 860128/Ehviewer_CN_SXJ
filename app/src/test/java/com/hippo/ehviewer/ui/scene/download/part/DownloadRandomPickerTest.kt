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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class DownloadRandomPickerTest {

    private fun makeInfo(
        gid: Long,
        state: Int = DownloadInfo.STATE_FINISH,
        archiveUri: String? = null
    ): DownloadInfo {
        return DownloadInfo(gid).apply {
            this.state = state
            this.archiveUri = archiveUri
            this.title = "Gallery $gid"
        }
    }

    @Test
    fun normalizeCount_acceptsSupportedAndFallsBackToThree() {
        assertEquals(1, DownloadRandomPicker.normalizeCount(1))
        assertEquals(3, DownloadRandomPicker.normalizeCount(3))
        assertEquals(9, DownloadRandomPicker.normalizeCount(9))
        assertEquals(3, DownloadRandomPicker.normalizeCount(0))
        assertEquals(3, DownloadRandomPicker.normalizeCount(5))
        assertEquals(3, DownloadRandomPicker.normalizeCount(-1))
    }

    @Test
    fun isLocallyDownloaded_checksFinishedAndLocalImports() {
        assertFalse(DownloadRandomPicker.isLocallyDownloaded(null))
        assertTrue(DownloadRandomPicker.isLocallyDownloaded(makeInfo(1L, DownloadInfo.STATE_FINISH)))
        assertFalse(DownloadRandomPicker.isLocallyDownloaded(makeInfo(2L, DownloadInfo.STATE_NONE)))
        assertFalse(DownloadRandomPicker.isLocallyDownloaded(makeInfo(3L, DownloadInfo.STATE_WAIT)))
        assertFalse(DownloadRandomPicker.isLocallyDownloaded(makeInfo(4L, DownloadInfo.STATE_DOWNLOAD)))
        assertFalse(DownloadRandomPicker.isLocallyDownloaded(makeInfo(5L, DownloadInfo.STATE_FAILED)))

        assertTrue(
            DownloadRandomPicker.isLocallyDownloaded(
                makeInfo(6L, DownloadInfo.STATE_NONE, "content://com.android.externalstorage.documents/tree/foo")
            )
        )
        assertTrue(
            DownloadRandomPicker.isLocallyDownloaded(
                makeInfo(7L, DownloadInfo.STATE_NONE, "local-album:content://tree/bar")
            )
        )
    }

    @Test
    fun collectEligibleDownloads_filtersAndDeduplicatesByGid() {
        val source = listOf(
            makeInfo(1L, DownloadInfo.STATE_NONE),
            makeInfo(2L, DownloadInfo.STATE_FINISH),
            makeInfo(2L, DownloadInfo.STATE_FINISH),
            makeInfo(3L, DownloadInfo.STATE_FAILED),
            makeInfo(4L, DownloadInfo.STATE_NONE, "content://archive/1"),
            makeInfo(5L, DownloadInfo.STATE_NONE, "local-album:dir/1")
        )

        assertEquals(emptyList<DownloadInfo>(), DownloadRandomPicker.collectEligibleDownloads(null))
        assertEquals(emptyList<DownloadInfo>(), DownloadRandomPicker.collectEligibleDownloads(emptyList()))

        val eligible = DownloadRandomPicker.collectEligibleDownloads(source)
        assertEquals(listOf(2L, 4L, 5L), eligible.map { it.gid })
    }

    @Test
    fun pickRandomBatch_handlesCountsSmallerPoolEmptyAndNonMutation() {
        val pool = (1L..15L).map { makeInfo(it) }
        val originalOrder = pool.map { it.gid }

        assertTrue(DownloadRandomPicker.pickRandomBatch(emptyList(), 3).isEmpty())
        assertTrue(DownloadRandomPicker.pickRandomBatch(pool, 0).isEmpty())

        for (target in DownloadRandomPicker.SUPPORTED_COUNTS) {
            val picked = DownloadRandomPicker.pickRandomBatch(pool, target, random = Random(42))
            assertEquals(target, picked.size)
            assertEquals(target, picked.map { it.gid }.toSet().size)
        }

        val smallPool = listOf(makeInfo(101L), makeInfo(102L))
        val pickedFromSmall = DownloadRandomPicker.pickRandomBatch(smallPool, 9, random = Random(7))
        assertEquals(2, pickedFromSmall.size)
        assertEquals(setOf(101L, 102L), pickedFromSmall.map { it.gid }.toSet())

        // Verify source pool was not mutated
        assertEquals(originalOrder, pool.map { it.gid })
    }

    @Test
    fun pickRandomBatch_avoidsExcludedGidsWhenEnoughFreshItemsExist() {
        val pool = (1L..12L).map { makeInfo(it) }
        val excluded = setOf(1L, 2L, 3L)

        val picked = DownloadRandomPicker.pickRandomBatch(pool, 3, excludeGids = excluded, random = Random(123))
        assertEquals(3, picked.size)
        assertTrue(picked.none { it.gid in excluded })
    }

    @Test
    fun pickRandomBatch_fillsRemainingFromExcludedWhenFreshItemsInsufficient() {
        val pool = (1L..5L).map { makeInfo(it) }
        val excluded = setOf(1L, 2L, 3L) // Only 4L and 5L are fresh

        val picked = DownloadRandomPicker.pickRandomBatch(pool, 3, excludeGids = excluded, random = Random(99))
        val pickedGids = picked.map { it.gid }.toSet()
        assertEquals(3, pickedGids.size)
        assertTrue(pickedGids.containsAll(setOf(4L, 5L)))
    }

    @Test
    fun shouldRecordHistoryFiltersLocalImportsAndInvalidMetadata() {
        val normal = makeInfo(200L, DownloadInfo.STATE_FINISH).apply { token = "abc123def0" }
        val importedArchive = makeInfo(201L, DownloadInfo.STATE_FINISH, "content://archive/1").apply { token = "abc123def0" }
        val localAlbum = makeInfo(202L, DownloadInfo.STATE_FINISH, "local-album:dir/1").apply { token = "local" }
        val blankToken = makeInfo(203L, DownloadInfo.STATE_FINISH).apply { token = "  " }
        val nullToken = makeInfo(204L, DownloadInfo.STATE_FINISH).apply { token = null }
        val badGid = makeInfo(0L, DownloadInfo.STATE_FINISH).apply { token = "abc123def0" }

        assertTrue(DownloadRandomPicker.shouldRecordHistory(normal))
        assertFalse(DownloadRandomPicker.shouldRecordHistory(importedArchive))
        assertFalse(DownloadRandomPicker.shouldRecordHistory(localAlbum))
        assertFalse(DownloadRandomPicker.shouldRecordHistory(blankToken))
        assertFalse(DownloadRandomPicker.shouldRecordHistory(nullToken))
        assertFalse(DownloadRandomPicker.shouldRecordHistory(badGid))
        assertFalse(DownloadRandomPicker.shouldRecordHistory(null))
    }
}
