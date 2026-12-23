package com.hippo.ehviewer.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MangaTranslateDiscoveryTest {

    @Test
    fun parseDiscoveryResponse_validatesMagicAndFields() {
        val okJson = """
            {
              "magic": "EHVIEWER_TRANSLATE_HERE_V1",
              "port": 8085,
              "url": "http://192.168.31.194:8085",
              "lan_urls": ["http://192.168.31.194:8085", "http://192.168.43.88:8085"],
              "hostname": "MY-PC",
              "queue_supported": true
            }
        """.trimIndent()
        val parsed = MangaTranslateDiscovery.parseDiscoveryResponse(okJson, "192.168.43.88")
        assertNotNull(parsed)
        assertEquals(8085, parsed!!.port)
        assertEquals("192.168.43.88", parsed.senderIp)
        assertEquals("MY-PC", parsed.hostname)
        assertTrue(parsed.queueSupported)
        assertEquals(2, parsed.lanUrls.size)

        val wrongMagic = """{"magic":"WRONG","port":8085,"url":"http://192.168.31.194:8085"}"""
        assertNull(MangaTranslateDiscovery.parseDiscoveryResponse(wrongMagic, "192.168.31.194"))

        val invalidPort = """{"magic":"EHVIEWER_TRANSLATE_HERE_V1","port":0}"""
        assertNull(MangaTranslateDiscovery.parseDiscoveryResponse(invalidPort, "192.168.31.194"))

        assertNull(MangaTranslateDiscovery.parseDiscoveryResponse("not-json", "192.168.31.194"))
    }

    @Test
    fun buildCandidateUrls_prioritizesSenderIpAndDeduplicates() {
        val packet = MangaTranslateDiscovery.DiscoveryPacket(
            magic = MangaTranslateDiscovery.REPLY_MAGIC,
            port = 18085,
            senderIp = "192.168.43.88",
            preferredUrl = "http://192.168.31.194:18085/",
            lanUrls = listOf(
                "http://192.168.43.88:18085",
                "http://192.168.31.194:18085",
                "http://10.0.0.5:18085"
            )
        )
        val candidates = MangaTranslateDiscovery.buildCandidateUrls(packet)
        assertEquals(
            listOf(
                "http://192.168.43.88:18085",
                "http://192.168.31.194:18085",
                "http://10.0.0.5:18085"
            ),
            candidates
        )
    }
}
