package dev.dapdac

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import java.net.Inet4Address

object HotspotHelper {
    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null

    @SuppressLint("MissingPermission")
    fun start(ctx: Context) {
        if (!hasNearbyOrLocationPermission(ctx)) {
            refreshPermissionState(ctx)
            Bus.rxStatus = "Grant Wi-Fi / Location permission to start hotspot"
            return
        }
        val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        // Use the system-generated credentials on all Android versions.
        wm.startLocalOnlyHotspot(callback(), Handler(Looper.getMainLooper()))
    }

    private fun callback() = object : WifiManager.LocalOnlyHotspotCallback() {
        override fun onStarted(res: WifiManager.LocalOnlyHotspotReservation) {
            reservation = res
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                val cfg = res.softApConfiguration
                Bus.hotspotSsid = if (android.os.Build.VERSION.SDK_INT >= 33) {
                    cfg.wifiSsid?.toString()?.removeSurrounding("\"") ?: ""
                } else {
                    @Suppress("DEPRECATION")
                    cfg.ssid ?: ""
                }
                Bus.hotspotPass = cfg.passphrase ?: ""
            }
            val ip = getHotspotIp()
            Bus.hotspotIp = ip
            Bus.rxStatus = "Hotspot ON — IP: $ip — SSID: ${Bus.hotspotSsid} — pass: ${Bus.hotspotPass}"
        }
        override fun onStopped() { Bus.rxStatus = "Hotspot stopped"; reservation = null }
        override fun onFailed(reason: Int) { Bus.rxStatus = "Hotspot failed: $reason" }
    }

    private fun getHotspotIp(): String {
        try {
            val interfaces = java.net.NetworkInterface.getNetworkInterfaces()
            for (iface in interfaces) {
                if (!iface.isUp) continue
                val name = iface.name ?: continue
                if (!name.contains("ap") && !name.contains("wlan")) continue
                for (addr in iface.inetAddresses) {
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        return addr.hostAddress ?: ""
                    }
                }
            }
        } catch (_: Exception) {}
        return "192.168.43.1"
    }

    fun stop() {
        reservation?.close()
        reservation = null
    }
}
