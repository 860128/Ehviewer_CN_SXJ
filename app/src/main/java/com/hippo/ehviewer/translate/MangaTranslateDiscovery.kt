package com.hippo.ehviewer.translate

import android.os.SystemClock
import com.alibaba.fastjson.JSON
import com.hippo.ehviewer.Settings
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException

/**
 * 局域网/手机热点 UDP 自动发现电脑翻译服务。
 * 无需写死 IP：每次连接先秒测缓存地址，未设置或失效时自动广播扫描电脑并刷新缓存。
 */
object MangaTranslateDiscovery {

    const val DEFAULT_DISCOVERY_PORT = 18089
    const val PROBE_MAGIC = "EHVIEWER_TRANSLATE_DISCOVER_V1"
    const val REPLY_MAGIC = "EHVIEWER_TRANSLATE_HERE_V1"

    data class DiscoveryPacket(
        val magic: String,
        val port: Int,
        val senderIp: String,
        val preferredUrl: String,
        val lanUrls: List<String>,
        val hostname: String? = null,
        val queueSupported: Boolean = false
    )

    data class DiscoveredServer(
        val url: String,
        val health: MangaTranslateClient.HealthStatus,
        val hostname: String? = null
    )

    data class ResolveResult(
        val url: String,
        val health: MangaTranslateClient.HealthStatus,
        val rediscovered: Boolean
    )

    internal fun parseDiscoveryResponse(jsonBody: String, senderIp: String): DiscoveryPacket? {
        return try {
            val obj = JSON.parseObject(jsonBody) ?: return null
            val magic = obj.getString("magic").orEmpty()
            if (magic != REPLY_MAGIC) {
                return null
            }
            val port = obj.getIntValue("port")
            if (port !in 1..65535) {
                return null
            }
            val preferredUrl = MangaTranslateClient.normalizeServerUrl(obj.getString("url"))
            val lanUrls = ArrayList<String>()
            obj.getJSONArray("lan_urls")?.let { arr ->
                for (i in 0 until arr.size) {
                    val u = MangaTranslateClient.normalizeServerUrl(arr.getString(i))
                    if (u.isNotEmpty() && u !in lanUrls) {
                        lanUrls.add(u)
                    }
                }
            }
            DiscoveryPacket(
                magic = magic,
                port = port,
                senderIp = senderIp.trim(),
                preferredUrl = preferredUrl,
                lanUrls = lanUrls,
                hostname = obj.getString("hostname"),
                queueSupported = obj.getBooleanValue("queue_supported")
            )
        } catch (_: Exception) {
            null
        }
    }

    internal fun buildCandidateUrls(packet: DiscoveryPacket): List<String> {
        val result = ArrayList<String>()
        val seen = HashSet<String>()
        fun addIfValid(raw: String) {
            val normalized = MangaTranslateClient.normalizeServerUrl(raw)
            if (normalized.isNotEmpty() && seen.add(normalized)) {
                result.add(normalized)
            }
        }
        // UDP 回包源 IP 最可靠（跨路由、手机热点、多网卡场景天然与当前子网一致）
        if (packet.senderIp.isNotEmpty()) {
            addIfValid("http://${packet.senderIp}:${packet.port}")
        }
        if (packet.preferredUrl.isNotEmpty()) {
            addIfValid(packet.preferredUrl)
        }
        for (url in packet.lanUrls) {
            addIfValid(url)
        }
        return result
    }

    internal fun collectBroadcastTargets(): List<InetAddress> {
        val targets = ArrayList<InetAddress>()
        val seen = HashSet<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            if (interfaces != null) {
                while (interfaces.hasMoreElements()) {
                    val iface = interfaces.nextElement()
                    val usable = try {
                        iface.isUp && !iface.isLoopback
                    } catch (_: Exception) {
                        false
                    }
                    if (!usable) continue
                    for (addr in iface.interfaceAddresses) {
                        val local = addr.address
                        if (local !is Inet4Address || local.isLoopbackAddress) continue
                        val bcast = addr.broadcast ?: continue
                        val host = bcast.hostAddress ?: continue
                        if (seen.add(host)) {
                            targets.add(bcast)
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
        try {
            val globalBcast = InetAddress.getByName("255.255.255.255")
            val host = globalBcast.hostAddress
            if (host != null && seen.add(host)) {
                targets.add(globalBcast)
            }
        } catch (_: Exception) {
        }
        return targets
    }

    fun discoverServer(
        timeoutMs: Int = 2200,
        discoveryPort: Int = DEFAULT_DISCOVERY_PORT
    ): DiscoveredServer? {
        val targets = collectBroadcastTargets()
        if (targets.isEmpty()) {
            return null
        }
        val probeBytes = PROBE_MAGIC.toByteArray(Charsets.UTF_8)
        var socket: DatagramSocket? = null
        return try {
            socket = DatagramSocket().apply {
                broadcast = true
                soTimeout = 450
            }
            val startMs = SystemClock.elapsedRealtime()
            val deadlineMs = startMs + timeoutMs.coerceAtLeast(600)
            val secondProbeAtMs = startMs + (timeoutMs.coerceAtLeast(600) / 2)
            var sentSecondRound = false
            val triedUrls = HashSet<String>()

            fun sendProbes() {
                for (target in targets) {
                    try {
                        val pkt = DatagramPacket(probeBytes, probeBytes.size, target, discoveryPort)
                        socket.send(pkt)
                    } catch (_: Exception) {
                    }
                }
            }

            sendProbes()
            val buf = ByteArray(4096)
            while (SystemClock.elapsedRealtime() < deadlineMs) {
                if (!sentSecondRound && SystemClock.elapsedRealtime() >= secondProbeAtMs) {
                    sentSecondRound = true
                    sendProbes()
                }
                val recv = DatagramPacket(buf, buf.size)
                try {
                    socket.receive(recv)
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (_: Exception) {
                    continue
                }
                val senderIp = recv.address?.hostAddress.orEmpty()
                val body = String(recv.data, recv.offset, recv.length, Charsets.UTF_8)
                val parsed = parseDiscoveryResponse(body, senderIp) ?: continue
                for (candidate in buildCandidateUrls(parsed)) {
                    if (!triedUrls.add(candidate)) continue
                    val health = MangaTranslateClient.checkHealthFast(candidate)
                    if (health.reachable) {
                        return DiscoveredServer(
                            url = candidate,
                            health = health,
                            hostname = parsed.hostname
                        )
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        } finally {
            try {
                socket?.close()
            } catch (_: Exception) {
            }
        }
    }

    fun resolveOrDiscoverServer(
        currentRawUrl: String,
        autoSave: Boolean = true,
        timeoutMs: Int = 2200
    ): ResolveResult {
        val normalized = MangaTranslateClient.normalizeServerUrl(currentRawUrl)
        if (normalized.isNotEmpty()) {
            val currentHealth = MangaTranslateClient.checkHealthFast(normalized)
            if (currentHealth.reachable) {
                return ResolveResult(
                    url = normalized,
                    health = currentHealth,
                    rediscovered = false
                )
            }
        }
        val found = discoverServer(timeoutMs = timeoutMs)
        if (found != null) {
            if (autoSave) {
                try {
                    Settings.putTranslateServerUrl(found.url)
                } catch (_: Exception) {
                }
            }
            return ResolveResult(
                url = found.url,
                health = found.health,
                rediscovered = found.url != normalized
            )
        }
        val fallbackErr = if (normalized.isEmpty()) {
            "未在局域网或热点中扫描到电脑翻译服务"
        } else {
            "无法连接 $normalized，且未扫描到新地址"
        }
        return ResolveResult(
            url = normalized,
            health = MangaTranslateClient.HealthStatus(
                reachable = false,
                llmReady = false,
                modelName = null,
                ocrEngine = null,
                errorMessage = fallbackErr
            ),
            rediscovered = false
        )
    }
}
