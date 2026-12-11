package dev.dapdac

import android.content.Context
import android.net.ConnectivityManager
import java.net.*
import kotlin.concurrent.thread

/** Finds receivers: UDP broadcast + unicast to every gateway (on USB tether the Receiver is the gateway). */
object Discovery {
    fun scan(ctx: Context, onFound: (String, String) -> Unit) = thread {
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
                            val p = DatagramPacket(ByteArray(64), 64); s.receive(p)
                            val t = String(p.data, 0, p.length)
                            if (t.startsWith("DAPDAC!")) onFound(t.substring(7), p.address.hostAddress!!)
                        } catch (_: SocketTimeoutException) {}
                    }
                }
            }
        } catch (_: Exception) {}
    }
}
