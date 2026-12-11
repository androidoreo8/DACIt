package dev.dapdac

import android.annotation.SuppressLint
import android.content.*
import android.net.wifi.p2p.*
import android.os.Looper
import kotlin.concurrent.thread

object WifiDirectHelper {
    private var manager: WifiP2pManager? = null
    private var channel: WifiP2pManager.Channel? = null
    private var discoveryReceiver: BroadcastReceiver? = null
    private var appContext: Context? = null

    fun init(ctx: Context) {
        val app = ctx.applicationContext
        appContext = app
        if (manager == null) {
            manager = app.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
            channel = manager?.initialize(app, Looper.getMainLooper(), null)
        }
    }

    @SuppressLint("MissingPermission")
    fun listen(ctx: Context) {
        if (!hasNearbyOrLocationPermission(ctx)) {
            refreshPermissionState(ctx)
            Bus.directOn = false
            Bus.rxStatus = "Grant Wi-Fi / Location permission for Wi-Fi Direct"
            return
        }
        init(ctx)
        val app = ctx.applicationContext
        val m = manager ?: run {
            Bus.directOn = false
            Bus.rxStatus = "Wi-Fi Direct not supported"
            return
        }
        val c = channel ?: run {
            Bus.directOn = false
            Bus.rxStatus = "Wi-Fi Direct channel unavailable"
            return
        }

        stopListenInternal()
        Bus.directOn = true

        Bus.rxStatus = "Wi-Fi Direct: preparing listener…"
        thread {
            Thread.sleep(400)
            try {
                m.discoverPeers(c, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() { Bus.rxStatus = "Wi-Fi Direct: discovering…" }
                    override fun onFailure(reason: Int) {
                        Bus.directOn = false
                        Bus.rxStatus = "Wi-Fi Direct discovery failed ($reason)"
                    }
                })
            } catch (_: SecurityException) {
                Bus.directOn = false
                Bus.rxStatus = "Wi-Fi Direct permission denied"
            }
        }

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION) return
                try {
                    m.requestConnectionInfo(c) { info ->
                        if (info.groupFormed && info.isGroupOwner) {
                            Bus.rxStatus = "Wi-Fi Direct: group formed, waiting for sender…"
                        } else if (info.groupFormed) {
                            Bus.rxStatus = "Wi-Fi Direct: connected"
                        }
                    }
                } catch (_: SecurityException) {}
            }
        }
        discoveryReceiver = receiver
        app.registerReceiver(receiver, IntentFilter(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION))
    }

    @SuppressLint("MissingPermission")
    fun stopListen() {
        Bus.directOn = false
        stopListenInternal()
        if (Bus.rxStatus.startsWith("Wi-Fi Direct")) {
            Bus.rxStatus = if (Bus.rxOn) "Waiting for a sender…" else "Stopped"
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
            Bus.txStatus = "Grant Wi-Fi / Location permission for Wi-Fi Direct"
            return
        }
        init(ctx)
        val m = manager ?: run { Bus.txStatus = "Wi-Fi Direct not supported"; return }
        val c = channel ?: run { Bus.txStatus = "Wi-Fi Direct channel unavailable"; return }
        Bus.txStatus = "Wi-Fi Direct: discovering Receiver…"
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
                                    Bus.txStatus = "Wi-Fi Direct: no peers found"
                                    return@requestPeers
                                }
                                Bus.txStatus = "Wi-Fi Direct: asking ${dap.deviceName} to connect. Accept the prompt on the Receiver."
                                val config = WifiP2pConfig().apply {
                                    deviceAddress = dap.deviceAddress
                                    groupOwnerIntent = 15
                                }
                                m.connect(c, config, object : WifiP2pManager.ActionListener {
                                    override fun onSuccess() {
                                        Bus.txStatus = "Wi-Fi Direct: connecting…"
                                        waitForGroup(m, c, onConnected)
                                    }
                                    override fun onFailure(reason: Int) {
                                        Bus.txStatus = "Wi-Fi Direct connect failed ($reason)"
                                    }
                                })
                            }
                        } catch (_: SecurityException) {
                            Bus.txStatus = "Wi-Fi Direct permission denied"
                        }
                    }
                }
                override fun onFailure(reason: Int) { Bus.txStatus = "Wi-Fi Direct discovery failed ($reason)" }
            })
        } catch (_: SecurityException) {
            Bus.txStatus = "Wi-Fi Direct permission denied"
        }
    }

    private fun waitForGroup(m: WifiP2pManager, c: WifiP2pManager.Channel, onConnected: (String) -> Unit) {
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        thread {
            repeat(60) {
                if (done.get()) return@thread
                Thread.sleep(750)
                m.requestConnectionInfo(c) { info ->
                    if (!info.groupFormed || done.get()) return@requestConnectionInfo
                    if (info.isGroupOwner) {
                        Bus.txStatus = "Wi-Fi Direct: roles reversed (this phone became group owner). Tap Stop, then try again."
                    } else {
                        val ip = info.groupOwnerAddress?.hostAddress
                        if (ip != null && done.compareAndSet(false, true)) {
                            Bus.txStatus = "Wi-Fi Direct: connected to $ip"
                            Bus.directHost = ip
                            onConnected(ip)
                        }
                    }
                }
            }
            if (!done.get()) Bus.txStatus = "Wi-Fi Direct: timed out. Did the Receiver show an invitation prompt?"
        }
    }
}
