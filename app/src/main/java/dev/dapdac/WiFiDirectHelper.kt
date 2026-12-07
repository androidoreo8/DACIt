package dev.dapdac

import android.annotation.SuppressLint
import android.content.*
import android.net.wifi.p2p.*
import android.os.Looper
import kotlin.concurrent.thread

/** Wi-Fi Direct plumbing. DAP calls listen(); sender calls connect(). */
object WifiDirectHelper {
    private var manager: WifiP2pManager? = null
    private var channel: WifiP2pManager.Channel? = null

    fun init(ctx: Context) {
        if (manager == null) {
            manager = ctx.getSystemService(Context.WIFI_P2P_SERVICE) as WifiP2pManager
            channel = manager?.initialize(ctx, Looper.getMainLooper(), null)
        }
    }

    /** DAP side: listen for a sender, then report the group-owner IP via Bus.directHost. */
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
                            Bus.txStatus = "Wi-Fi Direct: connected to $ip"
                            Bus.directHost = ip
                            onConnected(ip)
                        }
                    }
                }
            }
        }
        ctx.registerReceiver(receiver, IntentFilter(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION))
    }
}
