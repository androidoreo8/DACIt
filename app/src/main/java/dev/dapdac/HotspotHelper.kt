package dev.dapdac

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper

/** Local-only hotspot. DAP turns it on; the sender joins it through the system Wi-Fi UI. */
object HotspotHelper {
    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null

    @SuppressLint("MissingPermission")
    fun start(ctx: Context) {
        val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        wm.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
            override fun onStarted(res: WifiManager.LocalOnlyHotspotReservation) {
                reservation = res
                val cfg = res.softApConfiguration
                Bus.rxStatus = "Hotspot ON — SSID: ${cfg.ssid} — pass: ${cfg.passphrase ?: "(open)"}"
            }
            override fun onStopped() { Bus.rxStatus = "Hotspot stopped"; reservation = null }
            override fun onFailed(reason: Int) { Bus.rxStatus = "Hotspot failed: $reason" }
        }, Handler(Looper.getMainLooper()))
    }

    fun stop() {
        reservation?.close()
        reservation = null
    }
}
