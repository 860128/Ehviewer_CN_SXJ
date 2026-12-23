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
            {"status":"ok","llm_ready":true,"model":"Qwen4-35B-Uncensored","ocr_engine":"manga-ocr+rapidocr","queue_supported":true,"queue_version":1}
        """.trimIndent()
        val ok = MangaTranslateClient.parseHealthJson(okJson)
        assertTrue(ok.reachable)
        assertTrue(ok.llmReady)
        assertEquals("Qwen4-35B-Uncensored", ok.modelName)
        assertEquals("manga-ocr+rapidocr", ok.ocrEngine)
        assertTrue(ok.queueSupported)
        assertEquals(1, ok.queueVersion)

        val noLlmJson = """{"status":"ok","llm_ready":false,"ocr_engine":"rapidocr"}"""
        val noLlm = MangaTranslateClient.parseHealthJson(noLlmJson)
        assertTrue(noLlm.reachable)
        assertFalse(noLlm.llmReady)
        assertFalse(noLlm.queueSupported)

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

    @Test
    fun parsePcJobJson_andListJson_extractsSetsAndErrors() {
        val jobJson = """
            {
              "job_id": "eh_424242",
              "gallery_key": "eh_424242",
              "gid": 424242,
              "title": "Sample Comic",
              "status": "running",
              "total_pages": 10,
              "uploaded_pages": [0, 1, 2, 3],
              "done_pages": [0, 1],
              "partial_pages": [1],
              "failed_pages": {"2": "OCR error"},
              "last_error": "OCR error"
            }
        """.trimIndent()
        val job = MangaTranslateClient.parsePcJobJson(jobJson)
        assertEquals("eh_424242", job.jobId)
        assertEquals(424242L, job.gid)
        assertEquals("running", job.status)
        assertEquals(10, job.totalPages)
        assertEquals(setOf(0, 1, 2, 3), job.uploadedPages)
        assertEquals(setOf(0, 1), job.donePages)
        assertEquals(setOf(1), job.partialPages)
        assertEquals("OCR error", job.failedPages[2])
        assertEquals("OCR error", job.lastError)

        val listJson = """{"jobs": [$jobJson]}"""
        val list = MangaTranslateClient.parsePcJobListJson(listJson)
        assertEquals(1, list.size)
        assertEquals("Sample Comic", list[0].title)
    }
}
