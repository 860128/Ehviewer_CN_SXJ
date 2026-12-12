package com.hippo.ehviewer.sync

import com.hippo.ehviewer.dao.GalleryTags
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GalleryTagsHelperTest {

    @Test
    fun fromTagStrings_groupsNormalizesAndDeduplicates() {
        val tags = GalleryTagsHelper.fromTagStrings(
            12345L,
            listOf(
                "female:stockings",
                "f:Stockings",
                "female:sole female",
                "l:chinese",
                "artist:alp",
                "uncensored",
                "  ",
                "cos:enako"
            )
        )

        assertEquals(12345L, tags.gid)
        assertEquals("stockings,sole female", tags.female)
        assertEquals("chinese", tags.language)
        assertEquals("alp", tags.artist)
        assertEquals("uncensored", tags.misc)
        assertEquals("enako", tags.cosplayer)
        assertTrue(GalleryTagsHelper.hasAnyTags(tags))
    }

    @Test
    fun toTagList_andHasAnyTags_roundTrip() {
        assertFalse(GalleryTagsHelper.hasAnyTags(null))
        assertFalse(GalleryTagsHelper.hasAnyTags(GalleryTags(1L)))

        val gt = GalleryTagsHelper.fromTagStrings(
            99L,
            listOf("female:stockings", "language:chinese", "male:sole male")
        )
        val list = GalleryTagsHelper.toTagList(gt)
        assertTrue(list.contains("female:stockings"))
        assertTrue(list.contains("language:chinese"))
        assertTrue(list.contains("male:sole male"))
        assertEquals(3, list.size)

        val map = GalleryTagsHelper.buildTagMap(listOf(gt, GalleryTags(100L)))
        assertEquals(1, map.size)
        assertEquals(list, map[99L])
    }
}
