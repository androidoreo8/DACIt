package dev.dapdac

import android.content.Context
import android.net.ConnectivityManager
import java.net.*
import kotlin.concurrent.thread

/** Finds receivers: UDP broadcast + unicast to every gateway + NsdManager mDNS browse. */
object Discovery {
    fun scan(ctx: Context, onFound: (String, String) -> Unit) = thread {
        if (Bus.mdnsEnabled) {
            NsdDiscoveryHelper.startDiscovery(ctx) { peer ->
                NsdDiscoveryHelper.publishDiscoveredPeerToBus(peer)
                onFound(peer.name, peer.host)
            }
        }
        try {
            DatagramSocket().use { s ->
                s.broadcast = true; s.soTimeout = 300
                val msg = "DAPDAC?".toByteArray()
                val targets = mutableSetOf<InetAddress>(InetAddress.getByName("255.255.255.255"))
                val cm = ctx.getSystemService(ConnectivityManager::class.java)
                @Suppress("DEPRECATION")
                cm.allNetworks.forEach { n ->
                    cm.getLinkProperties(n)?.routes?.forEach { r ->
                        val g = r.gateway
                        if (g is Inet4Address && !g.isAnyLocalAddress) targets += g
                    }
                }
                repeat(3) {
                    targets.forEach { try { s.send(DatagramPacket(msg, msg.size, it, DISCO_PORT)) } catch (_: Exception) {} }
                    val end = System.currentTimeMillis() + 600
                    while (System.currentTimeMillis() < end) {
                        try {
                            val p = DatagramPacket(ByteArray(512), 512); s.receive(p)
                            val t = String(p.data, 0, p.length, Charsets.UTF_8)
                            if (t.startsWith("DAPDAC!")) {
                                val host = p.address.hostAddress ?: continue
                                val raw = t.substring(7)
                                val sepIdx = raw.indexOf('|')
                                val name = (if (sepIdx > 0) raw.substring(0, sepIdx) else raw).ifBlank { host }
                                if (sepIdx > 0) {
                                    val cap = ControlEnvelope.decodeCapabilities(raw.substring(sepIdx + 1).toByteArray(Charsets.UTF_8))
                                    if (cap != null) {
                                        Bus.foundPeerInfo[host] = PeerCapabilityInfo(
                                            name = name,
                                            host = host,
                                            os = cap.os,
                                            maxSampleRateHz = cap.maxRateHz,
                                            supportedRates = cap.supportedRates,
                                            supportsBitPerfect = cap.supportsBitPerfect,
                                            supportsUac = cap.supportsUacControl,
                                            supportsDop = cap.supportsDop,
                                            transportHint = "UDP",
                                            viaMdns = false
                                        )
                                    }
                                }
                                onFound(name, host)
                            }
                        } catch (_: SocketTimeoutException) {}
                    }
                }
            }
        } catch (_: Exception) {}
    }
}
