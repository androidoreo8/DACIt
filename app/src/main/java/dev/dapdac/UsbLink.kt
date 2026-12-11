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

    /** Bytes the Receiver sends back (media commands). Null if the accessory exposes no IN endpoint. */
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

/**
 * Multiplexes a raw single-pipe OutputStream (USB AOA or Bluetooth SPP) into separate
 * synchronized audio and command streams using `[type:1][len:4][payload:len]` frames
 * after the initial 16-byte stream header.
 */
class FramedTransportMux(private val rawOut: OutputStream) {
    private val lock = Any()
    private var headerSent = false
    private var scratch = ByteArray(8192)

    val audioOut: OutputStream = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len <= 0) return
            synchronized(lock) {
                if (!headerSent) {
                    headerSent = true
                    rawOut.write(b, off, len)
                    rawOut.flush()
                    return
                }
                val needed = 5 + len
                if (scratch.size < needed) scratch = ByteArray(needed)
                scratch[0] = PKT_AUDIO.toByte()
                scratch[1] = (len ushr 24).toByte()
                scratch[2] = (len ushr 16).toByte()
                scratch[3] = (len ushr 8).toByte()
                scratch[4] = len.toByte()
                System.arraycopy(b, off, scratch, 5, len)
                rawOut.write(scratch, 0, needed)
            }
        }

        override fun flush() {
            synchronized(lock) { rawOut.flush() }
        }
    }

    val cmdOut: OutputStream = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len <= 0) return
            synchronized(lock) {
                if (!headerSent) return
                val pkt = ByteArray(5 + len)
                pkt[0] = PKT_CMD.toByte()
                pkt[1] = (len ushr 24).toByte()
                pkt[2] = (len ushr 16).toByte()
                pkt[3] = (len ushr 8).toByte()
                pkt[4] = len.toByte()
                System.arraycopy(b, off, pkt, 5, len)
                rawOut.write(pkt, 0, pkt.size)
                rawOut.flush()
            }
        }

        override fun flush() {
            synchronized(lock) { rawOut.flush() }
        }
    }
}

class FramedDemuxResult(
    val audioStream: java.io.DataInputStream,
    private val closeFn: () -> Unit
) : java.io.Closeable {
    override fun close() = closeFn()
}

/**
 * Inspects the initial 16-byte stream header.
 * - If magic == MAGIC_FRAMED, launches a demux thread that dispatches PKT_CMD bytes
 *   immediately to [onCommand] and forwards pure PKT_AUDIO bytes into [audioStream].
 * - Otherwise (legacy MAGIC), replays the 16-byte header + remaining stream directly.
 */
fun openFramedOrLegacyStream(
    rawIn: java.io.InputStream,
    onCommand: (Int) -> Unit,
    onExtFrame: ((Int, ByteArray) -> Unit)? = null
): FramedDemuxResult {
    val header16 = ByteArray(16)
    val rawDis = java.io.DataInputStream(rawIn)
    rawDis.readFully(header16)
    val magic = java.nio.ByteBuffer.wrap(header16, 0, 4).int
    if (magic != MAGIC_FRAMED) {
        val combined = java.io.SequenceInputStream(java.io.ByteArrayInputStream(header16), rawIn)
        return FramedDemuxResult(java.io.DataInputStream(combined)) {
            try { rawIn.close() } catch (_: Throwable) {}
        }
    }

    // Rewrite normalized MAGIC so downstream mixer/decoders remain transport-agnostic.
    val normalizedHeader = header16.copyOf()
    normalizedHeader[0] = (MAGIC ushr 24).toByte()
    normalizedHeader[1] = (MAGIC ushr 16).toByte()
    normalizedHeader[2] = (MAGIC ushr 8).toByte()
    normalizedHeader[3] = MAGIC.toByte()

    val eofSentinel = ByteArray(0)
    val queue = java.util.concurrent.ArrayBlockingQueue<ByteArray>(96)
    val queuedBytes = java.util.concurrent.atomic.AtomicInteger(0)
    val closed = java.util.concurrent.atomic.AtomicBoolean(false)
    queue.offer(normalizedHeader)
    queuedBytes.addAndGet(normalizedHeader.size)

    val audioPipe = object : java.io.InputStream() {
        private var cur: ByteArray? = null
        private var curPos = 0

        private fun nextChunk(): ByteArray? {
            while (true) {
                val c = cur
                if (c != null && curPos < c.size) return c
                if (closed.get() && queue.isEmpty()) return null
                val pulled = try { queue.take() } catch (_: InterruptedException) { return null }
                if (pulled === eofSentinel) {
                    closed.set(true)
                    return null
                }
                queuedBytes.addAndGet(-pulled.size)
                cur = pulled
                curPos = 0
                if (pulled.isNotEmpty()) return pulled
            }
        }

        override fun read(): Int {
            val c = nextChunk() ?: return -1
            return c[curPos++].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            val c = nextChunk() ?: return -1
            val n = minOf(len, c.size - curPos)
            System.arraycopy(c, curPos, b, off, n)
            curPos += n
            return n
        }

        override fun available(): Int {
            val curRem = cur?.let { it.size - curPos } ?: 0
            return curRem + queuedBytes.get().coerceAtLeast(0)
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                queue.offer(eofSentinel)
                try { rawIn.close() } catch (_: Throwable) {}
            }
        }
    }

    val demuxThread = thread(name = "usb-framed-demux", isDaemon = true) {
        var stopRequested = false
        val cmdParser = ControlStreamParser(
            onSingleByte = { cmd ->
                if (cmd == CMD_SHUTDOWN) {
                    stopRequested = true
                } else {
                    try { onCommand(cmd) } catch (_: Throwable) {}
                }
            },
            onExtFrame = { type, extPayload ->
                try { onExtFrame?.invoke(type, extPayload) } catch (_: Throwable) {}
            }
        )
        try {
            while (!closed.get() && !stopRequested) {
                val type = rawDis.readUnsignedByte()
                val len = rawDis.readInt()
                if (len < 0 || len > 524_288) break
                val payload = ByteArray(len)
                rawDis.readFully(payload)
                when (type) {
                    PKT_AUDIO -> {
                        if (payload.isNotEmpty()) {
                            while (!queue.offer(payload)) {
                                val dropped = queue.poll() ?: break
                                queuedBytes.addAndGet(-dropped.size)
                            }
                            queuedBytes.addAndGet(payload.size)
                        }
                    }
                    PKT_CMD -> {
                        cmdParser.feedBytes(payload, 0, payload.size)
                    }
                }
            }
        } catch (_: Throwable) {
        } finally {
            closed.set(true)
            queue.offer(eofSentinel)
        }
    }

    return FramedDemuxResult(java.io.DataInputStream(audioPipe)) {
        audioPipe.close()
        try { demuxThread.interrupt() } catch (_: Throwable) {}
    }
}

