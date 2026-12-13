package com.hippo.ehviewer.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MangaTranslateClientTest {

    @Test
    fun normalizeServerUrl_handlesBlankSchemeAndTrailingSlash() {
        assertEquals("", MangaTranslateClient.normalizeServerUrl(null))
        assertEquals("", MangaTranslateClient.normalizeServerUrl("   "))
        assertEquals("http://192.168.31.195:8085", MangaTranslateClient.normalizeServerUrl("192.168.31.195:8085"))
        assertEquals("http://192.168.31.195:8085", MangaTranslateClient.normalizeServerUrl("http://192.168.31.195:8085/"))
        assertEquals("https://pc.local:8085", MangaTranslateClient.normalizeServerUrl("  https://pc.local:8085///  "))
    }

    @Test
    fun parseHealthJson_extractsReadinessAndMetadata() {
        val okJson = """
            {"status":"ok","llm_ready":true,"model":"Qwen4-35B-Uncensored","ocr_engine":"manga-ocr+rapidocr"}
        """.trimIndent()
        val ok = MangaTranslateClient.parseHealthJson(okJson)
        assertTrue(ok.reachable)
        assertTrue(ok.llmReady)
        assertEquals("Qwen4-35B-Uncensored", ok.modelName)
        assertEquals("manga-ocr+rapidocr", ok.ocrEngine)

        val noLlmJson = """{"status":"ok","llm_ready":false,"ocr_engine":"rapidocr"}"""
        val noLlm = MangaTranslateClient.parseHealthJson(noLlmJson)
        assertTrue(noLlm.reachable)
        assertFalse(noLlm.llmReady)

        val invalid = MangaTranslateClient.parseHealthJson("not json")
        assertFalse(invalid.reachable)
        assertFalse(invalid.llmReady)

        val resp = MangaTranslateClient.TranslateResponse(
            imageBytes = byteArrayOf(1, 2, 3),
            translatedBlocks = 5,
            elapsedMs = 1200L,
            untranslatedBlocks = 2
        )
        assertEquals(5, resp.translatedBlocks)
        assertEquals(2, resp.untranslatedBlocks)
    }
}
