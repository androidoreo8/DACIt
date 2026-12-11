package dev.dapdac

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import java.io.IOException
import java.util.UUID
import kotlin.concurrent.thread

object BluetoothSppHelper {
    val DACIT_SPP_UUID: UUID = UUID.fromString("8f4b6c10-3a9d-4d2b-9f1a-7c5e2b8a1042")
    private const val SERVICE_NAME = "DACItAudioSPP"

    @Volatile private var serverSocket: BluetoothServerSocket? = null
    @Volatile private var listening = false

    private fun adapter(ctx: Context): BluetoothAdapter? =
        ctx.getSystemService(BluetoothManager::class.java)?.adapter

    fun isEnabled(ctx: Context): Boolean = adapter(ctx)?.isEnabled == true

    fun syncAdapterState(ctx: Context): Boolean {
        val enabled = isEnabled(ctx)
        Bus.btAdapterEnabled = enabled
        return enabled
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun tryEnableAutomatically(ctx: Context): Boolean {
        val adp = adapter(ctx) ?: return false
        if (adp.isEnabled) {
            Bus.btAdapterEnabled = true
            return true
        }
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            return false
        }
        return try {
            val ok = adp.enable()
            if (ok) Bus.btAdapterEnabled = true
            ok
        } catch (_: Throwable) {
            false
        }
    }

    @SuppressLint("MissingPermission")
    fun refreshPairedDevices(ctx: Context): Boolean {
        refreshPermissionState(ctx)
        syncAdapterState(ctx)
        if (!hasBluetoothPermission(ctx)) return false
        val adp = adapter(ctx) ?: return false
        val list = try {
            adp.bondedDevices.map { dev ->
                val name = dev.name?.takeIf { it.isNotBlank() } ?: dev.address
                name to dev.address
            }.sortedBy { it.first.lowercase() }
        } catch (_: SecurityException) {
            return false
        }
        Bus.btPeers.clear()
        Bus.btPeers.addAll(list)
        if (Bus.btTargetAddress.isBlank() && list.isNotEmpty()) {
            Bus.btTargetName = list.first().first
            Bus.btTargetAddress = list.first().second
        }
        return true
    }

    @SuppressLint("MissingPermission")
    fun startServer(ctx: Context, onClient: (BluetoothSocket) -> Unit) {
        if (!hasBluetoothPermission(ctx)) {
            refreshPermissionState(ctx)
            Bus.btOn = false
            Bus.rxStatus = "Grant Bluetooth permission to listen over Bluetooth"
            return
        }
        val adp = adapter(ctx)
        if (adp == null || !adp.isEnabled) {
            Bus.btOn = false
            Bus.rxStatus = "Enable Bluetooth first"
            return
        }
        stopServer()
        listening = true
        Bus.btOn = true
        thread(name = "bt-spp-accept", isDaemon = true) {
            try {
                val ss = adp.listenUsingRfcommWithServiceRecord(SERVICE_NAME, DACIT_SPP_UUID)
                serverSocket = ss
                Bus.rxStatus = "Bluetooth SPP listening (Opus/AAC)…"
                while (listening) {
                    val sock = try { ss.accept() } catch (_: IOException) { break }
                    onClient(sock)
                }
            } catch (t: Throwable) {
                if (listening) {
                    logCrash(ctx, t)
                    Bus.rxStatus = "Bluetooth listener error: ${t.message ?: t.javaClass.simpleName}"
                }
            } finally {
                listening = false
                Bus.btOn = false
                try { serverSocket?.close() } catch (_: Throwable) {}
                serverSocket = null
            }
        }
    }

    fun stopServer() {
        listening = false
        Bus.btOn = false
        try { serverSocket?.close() } catch (_: Throwable) {}
        serverSocket = null
    }

    @SuppressLint("MissingPermission")
    fun connectClient(ctx: Context, address: String): BluetoothSocket {
        if (!hasBluetoothPermission(ctx)) {
            throw SecurityException("Bluetooth permission denied")
        }
        val adp = adapter(ctx) ?: throw IOException("Bluetooth adapter unavailable")
        if (!adp.isEnabled) throw IOException("Bluetooth is turned off")
        val dev = adp.getRemoteDevice(address)
        val sock = dev.createRfcommSocketToServiceRecord(DACIT_SPP_UUID)
        try {
            if (adp.isDiscovering) adp.cancelDiscovery()
        } catch (_: SecurityException) {}
        sock.connect()
        return sock
    }
}
