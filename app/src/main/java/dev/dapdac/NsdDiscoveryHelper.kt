package dev.dapdac

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.net.Inet4Address
import java.util.concurrent.Executors

/**
 * Android NsdManager mDNS / DNS-SD registration and continuous browser for `_dacit._tcp.`.
 * Shares capability TXT records (`os`, `maxRate`, `uac`, `bp`, `dop`, `ver`) cleanly alongside UDP discovery.
 */
object NsdDiscoveryHelper {
    const val SERVICE_TYPE = "_dacit._tcp."

    private val mainHandler = Handler(Looper.getMainLooper())
    private val resolveExecutor = Executors.newSingleThreadExecutor()
    @Volatile private var regListener: NsdManager.RegistrationListener? = null
    @Volatile private var discListener: NsdManager.DiscoveryListener? = null
    @Volatile private var nsdManager: NsdManager? = null
    private val registeredCallbacks = ArrayList<Pair<NsdServiceInfo, NsdManager.ServiceInfoCallback>>()

    fun registerReceiver(ctx: Context, capabilities: CapabilitiesPayload) {
        if (!Bus.mdnsEnabled) {
            unregisterReceiver()
            return
        }
        val app = ctx.applicationContext
        val mgr = app.getSystemService(NsdManager::class.java) ?: return
        nsdManager = mgr
        unregisterReceiver()

        val serviceInfo = NsdServiceInfo().apply {
            serviceName = "DACIt-${Build.MODEL}".take(48)
            serviceType = SERVICE_TYPE
            port = PORT
            setAttribute("os", capabilities.os)
            setAttribute("maxRate", capabilities.maxRateHz.toString())
            setAttribute("uac", if (capabilities.supportsUacControl) "1" else "0")
            setAttribute("bp", if (capabilities.supportsBitPerfect) "1" else "0")
            setAttribute("dop", if (capabilities.supportsDop) "1" else "0")
            setAttribute("ver", "6")
        }

        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {}
            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {}
            override fun onServiceUnregistered(info: NsdServiceInfo) {}
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {}
        }
        regListener = listener
        runCatching { mgr.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener) }
    }

    fun unregisterReceiver() {
        val mgr = nsdManager ?: return
        regListener?.let { l -> runCatching { mgr.unregisterService(l) } }
        regListener = null
    }

    fun startDiscovery(
        ctx: Context,
        onPeerFound: (PeerCapabilityInfo) -> Unit
    ) {
        if (!Bus.mdnsEnabled) {
            stopDiscovery()
            return
        }
        val app = ctx.applicationContext
        val mgr = app.getSystemService(NsdManager::class.java) ?: return
        nsdManager = mgr
        stopDiscovery()

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {}

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!serviceInfo.serviceType.contains("_dacit")) return
                if (Build.VERSION.SDK_INT >= 34) {
                    val cb = object : NsdManager.ServiceInfoCallback {
                        override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {}
                        override fun onServiceUpdated(resolved: NsdServiceInfo) {
                            parseResolvedService(resolved)?.let(onPeerFound)
                        }
                        override fun onServiceLost() {}
                        override fun onServiceInfoCallbackUnregistered() {}
                    }
                    synchronized(registeredCallbacks) {
                        registeredCallbacks.add(serviceInfo to cb)
                    }
                    runCatching { mgr.registerServiceInfoCallback(serviceInfo, resolveExecutor, cb) }
                } else {
                    resolveExecutor.execute {
                        val lock = Object()
                        var done = false
                        @Suppress("DEPRECATION")
                        mgr.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                            override fun onResolveFailed(si: NsdServiceInfo, errorCode: Int) {
                                synchronized(lock) { done = true; lock.notifyAll() }
                            }
                            override fun onServiceResolved(si: NsdServiceInfo) {
                                parseResolvedService(si)?.let(onPeerFound)
                                synchronized(lock) { done = true; lock.notifyAll() }
                            }
                        })
                        synchronized(lock) {
                            if (!done) runCatching { lock.wait(2000L) }
                        }
                    }
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                runCatching { mgr.stopServiceDiscovery(this) }
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }
        discListener = listener
        runCatching { mgr.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener) }
    }

    fun stopDiscovery() {
        val mgr = nsdManager ?: return
        discListener?.let { l -> runCatching { mgr.stopServiceDiscovery(l) } }
        discListener = null
        if (Build.VERSION.SDK_INT >= 34) {
            synchronized(registeredCallbacks) {
                for ((_, cb) in registeredCallbacks) {
                    runCatching { mgr.unregisterServiceInfoCallback(cb) }
                }
                registeredCallbacks.clear()
            }
        }
    }

    private fun parseResolvedService(info: NsdServiceInfo): PeerCapabilityInfo? {
        val hostAddr = if (Build.VERSION.SDK_INT >= 34) {
            info.hostAddresses.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress
                ?: info.hostAddresses.firstOrNull { !it.isLoopbackAddress }?.hostAddress
        } else {
            @Suppress("DEPRECATION")
            info.host?.hostAddress
        } ?: return null

        val attrs = info.attributes
        fun attrStr(key: String, def: String = ""): String =
            attrs[key]?.let { String(it, Charsets.UTF_8) } ?: def

        val maxSr = attrStr("maxRate", "192000").toIntOrNull()?.coerceIn(44100, 768000) ?: 192000
        val os = attrStr("os", "Android")
        val uac = attrStr("uac", "0") == "1"
        val bp = attrStr("bp", "0") == "1"
        val dop = attrStr("dop", "0") == "1"
        val rates = AudioHalHelper.ratesUpTo(maxSr)
        return PeerCapabilityInfo(
            name = info.serviceName.ifBlank { hostAddr },
            host = hostAddr,
            os = os,
            maxSampleRateHz = maxSr,
            supportedRates = rates,
            supportsBitPerfect = bp,
            supportsUac = uac,
            supportsDop = dop,
            transportHint = "mDNS",
            viaMdns = true
        )
    }

    fun publishDiscoveredPeerToBus(peer: PeerCapabilityInfo) {
        mainHandler.post {
            Bus.foundPeerInfo[peer.host] = peer
            if (Bus.found.none { it.second == peer.host }) {
                Bus.found.add(peer.name to peer.host)
            }
        }
    }
}
