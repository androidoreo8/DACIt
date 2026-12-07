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
        ctx.registerReceiver(receiver, IntentFilter(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION))
    }

    /**
     * Sender side. On Android 15+, after the P2P group forms, we must also
     * requestNetwork() with a WifiNetworkSpecifier for the group-owner SSID.
     * Without this, the OS refuses to route traffic over a network that
     * reports "no internet".
     */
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
                            Bus.txStatus = "Wi-Fi Direct: connected to $ip"
                            Bus.directHost = ip
                            // Android 15 fix: tell the system to use this network even without internet
                            forceNetworkUse(ctx, info.groupOwnerAddress)
                            onConnected(ip)
                        }
                    }
                }
            }
        }
        ctx.registerReceiver(receiver, IntentFilter(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION))
    }

    /**
     * Android 15 refuses to route traffic over a "no internet" network unless
     * we explicitly request it via WifiNetworkSpecifier. We know the group
     * owner's SSID only indirectly (the P2P SSID is usually "DIRECT-xx-AndroidShare"),
     * so we request a network whose SSID starts with "DIRECT-".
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
