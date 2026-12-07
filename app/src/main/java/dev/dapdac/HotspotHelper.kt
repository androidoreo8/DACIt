package dev.dapdac

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.SoftApConfiguration
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.net.Inet4Address

object HotspotHelper {
    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null

    @SuppressLint("MissingPermission")
    fun start(ctx: Context) {
        val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager

        if (Build.VERSION.SDK_INT >= 33) {
            // Android 13+: custom SSID/pass via SoftApConfiguration
            val ssid = Bus.customSsid.ifBlank { "DACIt_${System.currentTimeMillis() % 10000}" }
            val pass = Bus.customPass.ifBlank { "dacit12345" }
            try {
                val config = SoftApConfiguration.Builder()
                    .setSsid(ssid)
                    .setPassphrase(pass, SoftApConfiguration.SECURITY_TYPE_WPA2_PSK)
                    .build()
                wm.startLocalOnlyHotspotWithConfiguration(config, ctx.mainExecutor, callback(wm))
                Bus.hotspotSsid = ssid
                Bus.hotspotPass = pass
            } catch (e: Exception) {
                Bus.rxStatus = "Hotspot failed: ${e.message}"
            }
        } else {
            // Android 12 and below: system generates random credentials
            wm.startLocalOnlyHotspot(callback(wm), Handler(Looper.getMainLooper()))
        }
    }

    private fun callback(wm: WifiManager) = object : WifiManager.LocalOnlyHotspotCallback() {
        override fun onStarted(res: WifiManager.LocalOnlyHotspotReservation) {
            reservation = res
            val cfg = res.softApConfiguration
            Bus.hotspotSsid = cfg.ssid ?: ""
            Bus.hotspotPass = cfg.passphrase ?: ""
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
