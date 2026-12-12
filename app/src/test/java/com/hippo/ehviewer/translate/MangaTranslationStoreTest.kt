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
}
