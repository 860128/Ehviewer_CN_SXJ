package com.hippo.ehviewer.sync

import com.hippo.ehviewer.dao.DownloadInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadQueryMatcherTest {

    private val translator = DownloadQueryMatcher.TagTranslator { ns, name ->
        val key = "${ns.orEmpty()}:$name"
        when (key) {
            "female:stockings" -> "丝袜"
            "female:pantyhose" -> "连裤袜"
            "female:big breasts" -> "巨乳"
            "female:very big breasts" -> "超大乳房"
            "female:netorare" -> "寝取"
            "female:sole female" -> "唯一女性"
            "language:chinese" -> "中文"
            "language:translated" -> "翻译"
            "artist:alp" -> "ALP画师"
            "misc:uncensored" -> "无修正"
            else -> null
        }
    }

    private fun makeGallery(
        gid: Long,
        title: String,
        titleJpn: String? = null,
        uploader: String? = null
    ): DownloadInfo {
        return DownloadInfo(gid).apply {
            this.title = title
            this.titleJpn = titleJpn
            this.uploader = uploader
        }
    }

    private fun matches(
        info: DownloadInfo,
        tags: List<String>,
        query: String
    ): Boolean {
        val parsed = DownloadQueryMatcher.parseQuery(query)
        return DownloadQueryMatcher.matches(info, tags, parsed, translator)
    }

    @Test
    fun emptyAndBlankQuery_matchesEverything() {
        val g = makeGallery(1L, "Test Title")
        assertTrue(matches(g, emptyList(), ""))
        assertTrue(matches(g, emptyList(), "   "))
    }

    @Test
    fun singleSpaceAndTerms_andShortPrefixesWorkLikeOnlineSearch() {
        val g1 = makeGallery(1L, "[ALP] Sample Work", uploader = "UploadUser")
        val t1 = listOf("artist:alp", "female:stockings", "language:chinese", "language:translated")

        val g2 = makeGallery(2L, "Other Work", uploader = "OtherUser")
        val t2 = listOf("artist:other", "female:stockings", "language:japanese")

        assertTrue(matches(g1, t1, "f:stockings l:chinese"))
        assertFalse(matches(g2, t2, "f:stockings l:chinese"))
        assertTrue(matches(g1, t1, "female:stockings artist:alp"))
        assertTrue(matches(g1, t1, "a:alp l:translated"))
        assertTrue(matches(g1, t1, "uploader:uploaduser"))
        assertFalse(matches(g2, t2, "uploader:uploaduser"))
    }

    @Test
    fun quotedMultiWordTagsAndDollarExactMatch() {
        val gExact = makeGallery(1L, "Gallery A")
        val tExact = listOf("female:big breasts", "female:stockings")

        val gSuper = makeGallery(2L, "Gallery B")
        val tSuper = listOf("female:very big breasts", "female:stockings")

        assertTrue(matches(gExact, tExact, """f:"big breasts$""""))
        assertFalse(matches(gSuper, tSuper, """f:"big breasts$""""))

        // Without $, partial/contains match is allowed
        assertTrue(matches(gExact, tExact, """f:"big breasts""""))
        assertTrue(matches(gSuper, tSuper, """f:"big breasts""""))
    }

    @Test
    fun exclusionAndOrTermsWorkTogether() {
        val gGood = makeGallery(1L, "Good Gallery")
        val tGood = listOf("female:stockings", "language:chinese")

        val gPantyhose = makeGallery(2L, "Pantyhose Gallery")
        val tPantyhose = listOf("female:pantyhose", "language:chinese")

        val gNtr = makeGallery(3L, "NTR Gallery")
        val tNtr = listOf("female:stockings", "female:netorare", "language:chinese")

        val gWrongLang = makeGallery(4L, "JP Gallery")
        val tWrongLang = listOf("female:stockings", "language:japanese")

        val query = "~f:stockings ~f:pantyhose l:chinese -f:netorare"
        assertTrue(matches(gGood, tGood, query))
        assertTrue(matches(gPantyhose, tPantyhose, query))
        assertFalse(matches(gNtr, tNtr, query))
        assertFalse(matches(gWrongLang, tWrongLang, query))
    }

    @Test
    fun directChineseTagSearchAndExclusion() {
        val g1 = makeGallery(1L, "[SomeTitle] Example")
        val t1 = listOf("female:stockings", "female:big breasts", "language:chinese", "misc:uncensored")

        val g2 = makeGallery(2L, "[SomeTitle] Excluded")
        val t2 = listOf("female:stockings", "female:netorare", "language:chinese")

        assertTrue(matches(g1, t1, "丝袜"))
        assertTrue(matches(g1, t1, "f:丝袜 l:中文"))
        assertTrue(matches(g1, t1, """f:"丝袜$" 无修正"""))
        assertFalse(matches(g1, t1, """f:"乳房$""""))
        assertTrue(matches(g1, t1, "丝袜 -寝取"))
        assertFalse(matches(g2, t2, "丝袜 -寝取"))
    }

    @Test
    fun titleAndTagMixedSearch_andUnknownColonLiteralTitle() {
        val g1 = makeGallery(1L, "Re:Zero Rem Doujin", titleJpn = "リゼロ レム本")
        val t1 = listOf("female:stockings", "language:chinese")

        assertTrue(matches(g1, t1, "re:zero f:stockings"))
        assertTrue(matches(g1, t1, "レム f:stockings"))
        assertFalse(matches(g1, t1, "re:zero f:pantyhose"))
    }

    @Test
    fun legacyDoubleSpaceMultiWordTagsRemainCompatible() {
        val parsed = DownloadQueryMatcher.parseQuery("female:big breasts  language:chinese")
        assertEquals(2, parsed.requiredTerms.size)
        assertEquals("female", parsed.requiredTerms[0].namespace)
        assertEquals("big breasts", parsed.requiredTerms[0].value)
        assertEquals("language", parsed.requiredTerms[1].namespace)
        assertEquals("chinese", parsed.requiredTerms[1].value)

        val g = makeGallery(1L, "Legacy Test")
        assertTrue(matches(g, listOf("female:big breasts", "language:chinese"), "female:big breasts  language:chinese"))
    }
}
