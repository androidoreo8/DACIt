package dev.dapdac

import android.annotation.SuppressLint
import android.content.*
import android.net.wifi.p2p.*
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.net.Inet4Address
import java.net.NetworkInterface
import kotlin.concurrent.thread

object WifiDirectHelper {
    private var manager: WifiP2pManager? = null
    private var channel: WifiP2pManager.Channel? = null
    private var discoveryReceiver: BroadcastReceiver? = null
    private var appContext: Context? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    fun init(ctx: Context) {
        val app = ctx.applicationContext
        appContext = app
        if (manager == null) {
            manager = app.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
            channel = manager?.initialize(app, Looper.getMainLooper(), null)
        }
    }

    private fun resolveInterfaceIpv4(ifName: String?): String {
        if (ifName.isNullOrBlank()) return ""
        return runCatching {
            val nif = NetworkInterface.getByName(ifName) ?: return ""
            nif.inetAddresses.toList()
                .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                ?.hostAddress.orEmpty()
        }.getOrDefault("")
    }

    @SuppressLint("MissingPermission")
    fun listen(ctx: Context) {
        if (!hasNearbyOrLocationPermission(ctx)) {
            refreshPermissionState(ctx)
            mainHandler.post {
                Bus.directOn = false
                Bus.p2pStatus = "Grant Wi-Fi / Location permission"
                Bus.rxStatus = "Grant Wi-Fi / Location permission for Wi-Fi Direct"
            }
            return
        }
        init(ctx)
        val app = ctx.applicationContext
        val m = manager ?: run {
            mainHandler.post {
                Bus.directOn = false
                Bus.p2pStatus = "Not supported"
                Bus.rxStatus = "Wi-Fi Direct not supported"
            }
            return
        }
        val c = channel ?: run {
            mainHandler.post {
                Bus.directOn = false
                Bus.p2pStatus = "Unavailable"
                Bus.rxStatus = "Wi-Fi Direct channel unavailable"
            }
            return
        }

        stopListenInternal()
        mainHandler.post {
            Bus.directOn = true
            Bus.p2pGroupIp = ""
            Bus.p2pInterfaceName = ""
            Bus.p2pStatus = "Preparing listener…"
            Bus.rxStatus = "Wi-Fi Direct: preparing listener…"
        }

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION) return
                try {
                    m.requestConnectionInfo(c) { info ->
                        if (info.groupFormed && info.isGroupOwner) {
                            m.requestGroupInfo(c) { grp ->
                                val ifName = grp?.`interface`.orEmpty()
                                val ip = resolveInterfaceIpv4(ifName).ifBlank { "192.168.49.1" }
                                mainHandler.post {
                                    Bus.p2pInterfaceName = ifName
                                    Bus.p2pGroupIp = ip
                                    Bus.p2pStatus = "Group Owner ($ip)"
                                    Bus.rxStatus = "Wi-Fi Direct: Group Owner ready ($ip)"
                                }
                            }
                        } else if (info.groupFormed) {
                            val goIp = info.groupOwnerAddress?.hostAddress.orEmpty()
                            mainHandler.post {
                                Bus.p2pGroupIp = goIp
                                Bus.p2pStatus = "Connected ($goIp)"
                                Bus.rxStatus = "Wi-Fi Direct: connected"
                            }
                        }
                    }
                } catch (_: SecurityException) {}
            }
        }
        discoveryReceiver = receiver
        val filter = IntentFilter(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        if (Build.VERSION.SDK_INT >= 33) {
            app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            app.registerReceiver(receiver, filter)
        }

        thread {
            Thread.sleep(300)
            try {
                m.discoverPeers(c, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        mainHandler.post {
                            Bus.p2pStatus = "Discovering peers…"
                            Bus.rxStatus = "Wi-Fi Direct: discovering…"
                        }
                    }
                    override fun onFailure(reason: Int) {
                        mainHandler.post {
                            Bus.directOn = false
                            Bus.p2pStatus = "Discovery failed ($reason)"
                            Bus.rxStatus = "Wi-Fi Direct discovery failed ($reason)"
                        }
                    }
                })
            } catch (_: SecurityException) {
                mainHandler.post {
                    Bus.directOn = false
                    Bus.p2pStatus = "Permission denied"
                    Bus.rxStatus = "Wi-Fi Direct permission denied"
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun stopListen() {
        stopListenInternal()
        mainHandler.post {
            Bus.directOn = false
            Bus.p2pGroupIp = ""
            Bus.p2pInterfaceName = ""
            Bus.p2pStatus = "Idle"
            if (Bus.rxStatus.startsWith("Wi-Fi Direct")) {
                Bus.rxStatus = if (Bus.rxOn) "Waiting for a sender…" else "Stopped"
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopListenInternal() {
        val m = manager
        val c = channel
        if (m != null && c != null) {
            try { m.stopPeerDiscovery(c, null) } catch (_: Exception) {}
            try { m.cancelConnect(c, null) } catch (_: Exception) {}
            try { m.removeGroup(c, null) } catch (_: Exception) {}
        }
        val r = discoveryReceiver
        val rc = appContext
        if (r != null && rc != null) {
            try { rc.unregisterReceiver(r) } catch (_: Exception) {}
        }
        discoveryReceiver = null
    }

    @SuppressLint("MissingPermission")
    fun connect(ctx: Context, onConnected: (String) -> Unit) {
        if (!hasNearbyOrLocationPermission(ctx)) {
            refreshPermissionState(ctx)
            mainHandler.post {
                Bus.p2pStatus = "Grant permission"
                Bus.txStatus = "Grant Wi-Fi / Location permission for Wi-Fi Direct"
            }
            return
        }
        init(ctx)
        val m = manager ?: run {
            mainHandler.post { Bus.txStatus = "Wi-Fi Direct not supported" }
            return
        }
        val c = channel ?: run {
            mainHandler.post { Bus.txStatus = "Wi-Fi Direct channel unavailable" }
            return
        }
        mainHandler.post {
            Bus.p2pStatus = "Scanning peers…"
            Bus.txStatus = "Wi-Fi Direct: discovering Receiver…"
        }
        try {
            m.discoverPeers(c, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    thread {
                        Thread.sleep(2000)
                        try {
                            m.requestPeers(c) { peerList ->
                                val dap = peerList?.deviceList?.let { l ->
                                    l.firstOrNull { it.status == WifiP2pDevice.AVAILABLE } ?: l.firstOrNull()
                                }
                                if (dap == null) {
                                    mainHandler.post {
                                        Bus.p2pStatus = "No peers found"
                                        Bus.txStatus = "Wi-Fi Direct: no peers found"
                                    }
                                    return@requestPeers
                                }
                                mainHandler.post {
                                    Bus.p2pStatus = "Connecting to ${dap.deviceName}…"
                                    Bus.txStatus = "Wi-Fi Direct: asking ${dap.deviceName} to connect. Accept the prompt on the Receiver."
                                }
                                val config = WifiP2pConfig().apply {
                                    deviceAddress = dap.deviceAddress
                                    groupOwnerIntent = 0 // Prefer Receiver as Group Owner so Sender connects to Group Owner IP
                                }
                                m.connect(c, config, object : WifiP2pManager.ActionListener {
                                    override fun onSuccess() {
                                        mainHandler.post { Bus.txStatus = "Wi-Fi Direct: connecting…" }
                                        waitForGroup(m, c, onConnected)
                                    }
                                    override fun onFailure(reason: Int) {
                                        mainHandler.post {
                                            Bus.p2pStatus = "Failed ($reason)"
                                            Bus.txStatus = "Wi-Fi Direct connect failed ($reason)"
                                        }
                                    }
                                })
                            }
                        } catch (_: SecurityException) {
                            mainHandler.post { Bus.txStatus = "Wi-Fi Direct permission denied" }
                        }
                    }
                }
                override fun onFailure(reason: Int) {
                    mainHandler.post {
                        Bus.p2pStatus = "Discovery failed ($reason)"
                        Bus.txStatus = "Wi-Fi Direct discovery failed ($reason)"
                    }
                }
            })
        } catch (_: SecurityException) {
            mainHandler.post { Bus.txStatus = "Wi-Fi Direct permission denied" }
        }
    }

    @SuppressLint("MissingPermission")
    private fun waitForGroup(m: WifiP2pManager, c: WifiP2pManager.Channel, onConnected: (String) -> Unit) {
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        thread {
            repeat(60) {
                if (done.get()) return@thread
                Thread.sleep(750)
                m.requestConnectionInfo(c) { info ->
                    if (!info.groupFormed || done.get()) return@requestConnectionInfo
                    if (info.isGroupOwner) {
                        mainHandler.post {
                            Bus.p2pStatus = "Roles reversed"
                            Bus.txStatus = "Wi-Fi Direct: roles reversed (this phone became group owner). Tap Stop, then try again."
                        }
                    } else {
                        val ip = info.groupOwnerAddress?.hostAddress
                        if (ip != null && done.compareAndSet(false, true)) {
                            m.requestGroupInfo(c) { grp ->
                                mainHandler.post {
                                    Bus.p2pInterfaceName = grp?.`interface`.orEmpty()
                                    Bus.p2pGroupIp = ip
                                    Bus.p2pStatus = "Connected ($ip)"
                                    Bus.directHost = ip
                                    Bus.transport = Transport.DIRECT
                                    Bus.target = ip
                                    Bus.txStatus = "Wi-Fi Direct: connected to $ip"
                                    onConnected(ip)
                                }
                            }
                        }
                    }
                }
            }
            if (!done.get()) {
                mainHandler.post {
                    Bus.p2pStatus = "Timed out"
                    Bus.txStatus = "Wi-Fi Direct: timed out. Did the Receiver show an invitation prompt?"
                }
            }
        }
    }
}

