package com.hippo.ehviewer.translate

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class MangaTranslationStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun buildGalleryKey_formatsEhDirAndUriConsistently() {
        assertEquals("eh_123456", MangaTranslationStore.buildGalleryKey(123456L, null, null))

        val dirKey1 = MangaTranslationStore.buildGalleryKey(-1L, "/storage/emulated/0/MangaA", null)
        val dirKey2 = MangaTranslationStore.buildGalleryKey(-1L, "/storage/emulated/0/MangaA", null)
        assertTrue(dirKey1.startsWith("dir_"))
        assertEquals(dirKey1, dirKey2)

        val uriKey = MangaTranslationStore.buildGalleryKey(-1L, null, "content://docs/tree/abc")
        assertTrue(uriKey.startsWith("uri_"))

        assertEquals("unknown", MangaTranslationStore.buildGalleryKey(-1L, null, null))
    }

    @Test
    fun saveReadCountDeleteAndClear_workAtomically() {
        val root = tempFolder.newFolder("translated")
        val store = MangaTranslationStore(root)
        val key = "eh_998877"

        assertFalse(store.hasTranslatedPage(key, 0))
        assertEquals(0, store.countTranslatedPages(key))

        val bytes0 = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0x02)
        val bytes2 = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x03, 0x04, 0x05)
        val saved0 = store.saveTranslatedPage(key, 0, bytes0)
        store.saveTranslatedPage(key, 2, bytes2)

        assertTrue(saved0.isFile)
        assertTrue(File(root, ".nomedia").exists())
        assertTrue(File(saved0.parentFile, ".nomedia").exists())
        assertTrue(store.hasTranslatedPage(key, 0))
        assertFalse(store.hasTranslatedPage(key, 1))
        assertTrue(store.hasTranslatedPage(key, 2))
        assertEquals(2, store.countTranslatedPages(key))
        assertArrayEquals(bytes0, saved0.readBytes())

        assertTrue(store.deleteTranslatedPage(key, 0))
        assertFalse(store.hasTranslatedPage(key, 0))
        assertEquals(1, store.countTranslatedPages(key))

        assertEquals(1, store.clearGallery(key))
        assertEquals(0, store.countTranslatedPages(key))
    }

    @Test
    fun partialMarker_tracksIncompletePagesAndCleansUp() {
        val root = tempFolder.newFolder("translated_partial")
        val store = MangaTranslationStore(root)
        val key = "eh_556677"
        val partialBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x10)
        val fullBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x20, 0x30)

        store.saveTranslatedPage(key, 1, partialBytes, isPartial = true)
        assertTrue(store.hasTranslatedPage(key, 1))
        assertTrue(store.isPartialPage(key, 1))
        assertFalse(store.hasCompleteTranslatedPage(key, 1))

        // Overwrite cleanly clears the partial marker
        store.saveTranslatedPage(key, 1, fullBytes, isPartial = false)
        assertTrue(store.hasTranslatedPage(key, 1))
        assertFalse(store.isPartialPage(key, 1))
        assertTrue(store.hasCompleteTranslatedPage(key, 1))
        assertArrayEquals(fullBytes, store.getTranslatedFile(key, 1).readBytes())

        // clearGallery deletes partial markers too
        store.saveTranslatedPage(key, 2, partialBytes, isPartial = true)
        assertEquals(2, store.clearGallery(key))
        assertFalse(store.isPartialPage(key, 2))
        assertFalse(store.getPartialMarkerFile(key, 2).exists())
    }

    @Test
    fun deleteGallery_removesAllFilesAndDirectoryWhilePreservingOthers() {
        val root = tempFolder.newFolder("translated_delete")
        val store = MangaTranslationStore(root)
        val targetKey = "eh_111222"
        val otherKey = "eh_333444"
        val jpgBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x42)

        store.saveTranslatedPage(targetKey, 0, jpgBytes, isPartial = true)
        store.saveTranslatedPage(targetKey, 1, jpgBytes, isPartial = false)
        val targetDir = File(root, targetKey)
        File(targetDir, "p_00003.tmp").writeBytes(byteArrayOf(0x01))
        assertTrue(File(targetDir, ".nomedia").exists())

        store.saveTranslatedPage(otherKey, 0, jpgBytes, isPartial = false)

        assertEquals(2, store.deleteGallery(targetKey))
        assertFalse(targetDir.exists())
        assertEquals(0, store.countTranslatedPages(targetKey))
        assertTrue(store.hasTranslatedPage(otherKey, 0))
        assertEquals(1, store.countTranslatedPages(otherKey))
    }
}
