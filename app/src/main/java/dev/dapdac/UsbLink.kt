package dev.dapdac

import android.app.PendingIntent
import android.content.*
import android.hardware.usb.*
import androidx.core.content.ContextCompat
import java.io.IOException
import java.io.OutputStream
import kotlin.concurrent.thread

object UsbLink {
    private const val ACT = "dev.dapdac.USB_PERM"
    private fun isAcc(d: UsbDevice) = d.vendorId == 0x18D1 && (d.productId == 0x2D00 || d.productId == 0x2D01)

    fun permit(ctx: Context, d: UsbDevice, ok: () -> Unit) {
        val um = ctx.getSystemService(UsbManager::class.java)
        if (um.hasPermission(d)) { ok(); return }
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                ctx.unregisterReceiver(this)
                if (i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) ok() else Bus.txStatus = "USB permission denied"
            }
        }
        ContextCompat.registerReceiver(ctx, r, IntentFilter(ACT), ContextCompat.RECEIVER_NOT_EXPORTED)
        um.requestPermission(d, PendingIntent.getBroadcast(ctx, 0, Intent(ACT).setPackage(ctx.packageName), PendingIntent.FLAG_MUTABLE))
    }

    fun toAccessory(ctx: Context, d: UsbDevice, done: (UsbDevice?) -> Unit) = thread {
        val um = ctx.getSystemService(UsbManager::class.java)
        if (isAcc(d)) {
            Bus.txStatus = "Device is already in accessory mode"
            return@thread done(d)
        }
        Bus.txStatus = "Opening device for AOA handshake..."
        val c = um.openDevice(d) ?: run {
            Bus.txStatus = "Failed to open USB device"
            return@thread done(null)
        }
        val v = ByteArray(2)
        val protocol = c.controlTransfer(0xC0, 51, 0, 0, v, 2, 1000)
        if (protocol < 2 || v[0].toInt() < 1) {
            Bus.txStatus = "Device does not support AOA (protocol: ${v[0]})"
            c.close()
            return@thread done(null)
        }
        Bus.txStatus = "AOA supported (v${v[0]}). Sending strings..."
        listOf("DapDac", "DAC", "Audio DAC", "1", "", "1").forEachIndexed { i, s ->
            val b = (s + "\u0000").toByteArray()
            c.controlTransfer(0x40, 52, 0, i, b, b.size, 1000)
        }
        Bus.txStatus = "Sending ACCESSORY_START..."
        c.controlTransfer(0x40, 53, 0, 0, null, 0, 1000)
        c.close()
        Bus.txStatus = "Waiting for device to re-enumerate..."
        repeat(50) {
            Thread.sleep(200)
            um.deviceList.values.firstOrNull { isAcc(it) }?.let {
                Bus.txStatus = "Found accessory-mode device"
                return@thread done(it)
            }
        }
        val actual = um.deviceList.values.joinToString { "VID=${it.vendorId.toString(16)} PID=${it.productId.toString(16)}" }
        Bus.txStatus = "Timeout. Devices: ${actual.ifEmpty { "none" }}"
        done(null)
    }

    fun open(ctx: Context, name: String): OutputStream? {
        val um = ctx.getSystemService(UsbManager::class.java)
        val d = um.deviceList[name] ?: run {
            Bus.txStatus = "USB device $name not found"
            return null
        }
        val c = um.openDevice(d) ?: run {
            Bus.txStatus = "Failed to open USB device $name"
            return null
        }
        for (i in 0 until d.interfaceCount) {
            val itf = d.getInterface(i)
            if (!c.claimInterface(itf, true)) {
                Bus.txStatus = "claimInterface $i failed"
                continue
            }
            var outEp: UsbEndpoint? = null
            var inEp: UsbEndpoint? = null
            for (j in 0 until itf.endpointCount) {
                val e = itf.getEndpoint(j)
                if (e.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
                if (e.direction == UsbConstants.USB_DIR_OUT) { if (outEp == null) outEp = e }
                else if (inEp == null) inEp = e
            }
            if (outEp != null) {
                Bus.txStatus = "Using itf $i (max packet ${outEp.maxPacketSize}, return channel ${if (inEp != null) "yes" else "no"})"
                return UsbOut(c, outEp, inEp)
            }
            c.releaseInterface(itf)
        }
        c.close()
        Bus.txStatus = "No bulk OUT endpoint found on $name"
        return null
    }
}

class UsbOut(
    private val c: UsbDeviceConnection,
    private val ep: UsbEndpoint,
    private val epIn: UsbEndpoint? = null
) : OutputStream() {
    @Volatile private var closed = false
    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
    override fun write(b: ByteArray, off: Int, len: Int) {
        val src = if (off == 0) b else b.copyOfRange(off, off + len)
        val rc = c.bulkTransfer(ep, src, len, 1000)
        if (rc < 0) throw IOException("USB write failed (rc=$rc, len=$len, timeout 1000 ms)")
    }
    override fun close() { closed = true; c.close() }

    /** Bytes the DAP sends back (media commands). Null if the accessory exposes no IN endpoint. */
    fun input(): java.io.InputStream? = epIn?.let { inEp ->
        object : java.io.InputStream() {
            private val tmp = ByteArray(512)
            private var pos = 0
            private var end = 0
            override fun read(): Int { val one = ByteArray(1); return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                while (pos >= end) {
                    if (closed) return -1
                    val n = c.bulkTransfer(inEp, tmp, tmp.size, 250) // -1 on timeout: just poll again
                    if (n > 0) { pos = 0; end = n }
                }
                val n = minOf(len, end - pos)
                System.arraycopy(tmp, pos, b, off, n); pos += n
                return n
            }
        }
    }
}
