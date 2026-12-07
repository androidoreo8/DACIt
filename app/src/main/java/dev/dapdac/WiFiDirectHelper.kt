package dev.dapdac

import android.annotation.SuppressLint
import android.content.*
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.net.wifi.p2p.*
import android.os.Looper
import kotlin.concurrent.thread

object WifiDirectHelper {
    private var manager: WifiP2pManager? = null
    private var channel: WifiP2pManager.Channel? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    // Track the discovery receiver so we can unregister it
    private var discoveryReceiver: BroadcastReceiver? = null
    private var discoveryContext: Context? = null

    // Track the group-formation receiver (used by connect())
    private var groupReceiver: BroadcastReceiver? = null
    private var groupContext: Context? = null

    fun init(ctx: Context) {
        if (manager == null) {
            manager = ctx.getSystemService(Context.WIFI_P2P_SERVICE) as WifiP2pManager
            channel = manager?.initialize(ctx, Looper.getMainLooper(), null)
        }
    }

    @SuppressLint("MissingPermission")
    fun listen(ctx: Context) {
        init(ctx)
        val m = manager ?: run { Bus.rxStatus = "Wi-Fi Direct not supported"; return }
        val c = channel ?: return

        // Tear down any prior listener to avoid duplicates
        stopListenInternal(ctx)

        m.discoverPeers(c, object : WifiP2pManager.ActionListener {
            override fun onSuccess() { Bus.rxStatus = "Wi-Fi Direct: discovering…" }
            override fun onFailure(reason: Int) { Bus.rxStatus = "Wi-Fi Direct discovery failed: $reason" }
        })

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION) return
                m.requestConnectionInfo(c) { info ->
                    if (info.groupFormed && info.isGroupOwner) {
                        Bus.rxStatus = "Wi-Fi Direct: group formed, waiting for sender…"
                    } else if (info.groupFormed) {
                        Bus.rxStatus = "Wi-Fi Direct: connected"
                    }
                }
            }
        }
        discoveryReceiver = receiver
        discoveryContext = ctx.applicationContext
        ctx.registerReceiver(receiver, IntentFilter(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION))
    }

    /** Cleanly stop listening: cancel any pending connect/discovery and unregister the receiver. */
    @SuppressLint("MissingPermission")
    fun stopListen() {
        stopListenInternal(null)
    }

    @SuppressLint("MissingPermission")
    private fun stopListenInternal(ctx: Context?) {
        val m = manager
        val c = channel
        if (m != null && c != null) {
            try { m.stopPeerDiscovery(c, null) } catch (_: Exception) {}
            try { m.cancelConnect(c, null) } catch (_: Exception) {}
            try { m.removeGroup(c, null) } catch (_: Exception) {}
        }
        val r = discoveryReceiver
        val rc = discoveryContext ?: ctx
        if (r != null && rc != null) {
            try { rc.unregisterReceiver(r) } catch (_: Exception) {}
        }
        discoveryReceiver = null
        discoveryContext = null
    }

    /** Sender side: connect to the first peer (assumed to be the DAP). */
    @SuppressLint("MissingPermission")
    fun connect(ctx: Context, onConnected: (String) -> Unit) {
        init(ctx)
        val m = manager ?: run { Bus.txStatus = "Wi-Fi Direct not supported"; return }
        val c = channel ?: return
        Bus.txStatus = "Wi-Fi Direct: discovering DAP…"
        m.discoverPeers(c, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                thread {
                    Thread.sleep(2000)
                    m.requestPeers(c) { peerList ->
                        val dap = peerList?.deviceList?.firstOrNull()
                        if (dap == null) { Bus.txStatus = "Wi-Fi Direct: no peers found"; return@requestPeers }
                        val config = WifiP2pConfig().apply { deviceAddress = dap.deviceAddress }
                        m.connect(c, config, object : WifiP2pManager.ActionListener {
                            override fun onSuccess() {
                                Bus.txStatus = "Wi-Fi Direct: connecting…"
                                waitForGroup(ctx, m, c, onConnected)
                            }
                            override fun onFailure(reason: Int) { Bus.txStatus = "Wi-Fi Direct connect failed: $reason" }
                        })
                    }
                }
            }
            override fun onFailure(reason: Int) { Bus.txStatus = "Wi-Fi Direct discovery failed: $reason" }
        })
    }

    private fun waitForGroup(ctx: Context, m: WifiP2pManager, c: WifiP2pManager.Channel, onConnected: (String) -> Unit) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION) return
                m.requestConnectionInfo(c) { info ->
                    if (info.groupFormed && !info.isGroupOwner) {
                        val ip = info.groupOwnerAddress?.hostAddress
                        if (ip != null) {
                            ctx.unregisterReceiver(this)
                            groupReceiver = null
                            groupContext = null
                            Bus.txStatus = "Wi-Fi Direct: connected to $ip"
                            Bus.directHost = ip
                            forceNetworkUse(ctx, info.groupOwnerAddress)
                            onConnected(ip)
                        }
                    }
                }
            }
        }
        groupReceiver = receiver
        groupContext = ctx.applicationContext
        ctx.registerReceiver(receiver, IntentFilter(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION))
    }

    /**
     * Android 15 refuses to route traffic over a "no internet" network unless
     * we explicitly request it via WifiNetworkSpecifier. We bind to the P2P network
     * by its SSID pattern (P2P SSIDs start with "DIRECT-").
     */
    private fun forceNetworkUse(ctx: Context, groupOwner: java.net.InetAddress) {
        try {
            val specifier = WifiNetworkSpecifier.Builder()
                .setSsidPattern(android.os.PatternMatcher("DIRECT-", android.os.PatternMatcher.PATTERN_PREFIX))
                .build()
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(specifier)
                .build()
            val cm = ctx.getSystemService(ConnectivityManager::class.java)
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) {
                    Bus.txStatus = "Wi-Fi Direct: network bound"
                }
                override fun onUnavailable() {
                    Bus.txStatus = "Wi-Fi Direct: network bind failed"
                }
            }
            networkCallback = callback
            cm.requestNetwork(request, callback, 10_000)
        } catch (e: Exception) {
            Bus.txStatus = "Wi-Fi Direct: bind skipped (${e.message})"
        }
    }
}
