package dev.dapdac

import android.content.Context
import android.net.Network
import android.os.Handler
import android.os.Looper
import java.io.Closeable
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.TreeMap
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.random.Random

/**
 * UDP datagram header (18 bytes):
 * [0..3]  MAGIC_UDP (0x44414333)
 * [4..7]  streamId
 * [8..11] seq
 * [12..15] sampleRate
 * [16]    channels
 * [17]    wireEncoding
 */
private const val UDP_HDR_SIZE = 18
private const val UDP_MAX_PCM_PAYLOAD = 1344

class UdpAudioOutputStream(
    private val host: InetAddress,
    private val port: Int,
    private val network: Network? = null
) : OutputStream() {
    private val socket = DatagramSocket().also { sock ->
        try { network?.bindSocket(sock) } catch (_: Throwable) {}
    }
    private val streamId = Random.nextInt()
    private var seq = 0
    private var headerParsed = false
    private var rate = 48000
    private var ch = 2
    private var enc = ENC_PCM_16
    private val sendLock = Any()

    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

    override fun write(b: ByteArray, off: Int, len: Int) {
        if (len <= 0) return
        synchronized(sendLock) {
            if (!headerParsed) {
                if (len >= 16) {
                    val bb = ByteBuffer.wrap(b, off, 16)
                    bb.int // skip magic
                    rate = bb.int.coerceIn(8000, 768000)
                    ch = bb.int.coerceIn(1, 2)
                    enc = bb.int
                    headerParsed = true
                }
                return
            }

            val isRawPcm = enc == ENC_PCM_16 || enc == ENC_PCM_24 || enc == ENC_PCM_FLOAT || enc == ENC_DOP_64
            if (isRawPcm) {
                val align = when (enc) {
                    ENC_PCM_24, ENC_DOP_64 -> 3 * ch
                    ENC_PCM_FLOAT -> 4 * ch
                    else -> 2 * ch
                }
                val chunkMax = (UDP_MAX_PCM_PAYLOAD / align) * align
                var pos = 0
                while (pos < len) {
                    val take = minOf(chunkMax, len - pos)
                    sendPacket(b, off + pos, take)
                    pos += take
                }
            } else {
                // Compressed frames arrive as discrete [len:4][payload] buffers; split only if huge
                val chunkMax = 1400
                if (len <= chunkMax) {
                    sendPacket(b, off, len)
                } else {
                    var pos = 0
                    while (pos < len) {
                        val take = minOf(chunkMax, len - pos)
                        sendPacket(b, off + pos, take)
                        pos += take
                    }
                }
            }
        }
    }

    private fun sendPacket(b: ByteArray, off: Int, len: Int) {
        val pkt = ByteArray(UDP_HDR_SIZE + len)
        val bb = ByteBuffer.wrap(pkt)
        bb.putInt(MAGIC_UDP)
        bb.putInt(streamId)
        bb.putInt(seq++)
        bb.putInt(rate)
        bb.put(ch.toByte())
        bb.put(enc.toByte())
        System.arraycopy(b, off, pkt, UDP_HDR_SIZE, len)
        socket.send(DatagramPacket(pkt, pkt.size, host, port))
    }

    override fun close() {
        try { socket.close() } catch (_: Throwable) {}
    }
}

class UdpAudioReceiver(
    private val ctx: Context,
    private val isRunning: () -> Boolean,
    private val onSession: (id: String, label: String, dis: DataInputStream, closable: Closeable) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var socket: DatagramSocket? = null
    private val sessions = ConcurrentHashMap<String, UdpSession>()

    private inner class UdpSession(
        val key: String,
        val senderLabel: String,
        val rate: Int,
        val ch: Int,
        val enc: Int
    ) : Closeable {
        val reorderMap = TreeMap<Int, ByteArray>()
        val lock = Object()
        val queue = ArrayBlockingQueue<ByteArray>(96)
        val queuedBytes = AtomicInteger(0)
        val closed = AtomicBoolean(false)
        val eofSentinel = ByteArray(0)
        var nextExpectedSeq = 0
        var initializedSeq = false
        var lastPacketMs = System.currentTimeMillis()
        var lastGoodFrame: ByteArray? = null
        var receivedCount = 0L
        var lostCount = 0L
        var consecutiveLosses = 0

        val audioStream = object : InputStream() {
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
                val rem = cur?.let { it.size - curPos } ?: 0
                return rem + queuedBytes.get().coerceAtLeast(0)
            }

            override fun close() = this@UdpSession.close()
        }

        init {
            val hdr = ByteBuffer.allocate(16)
                .putInt(MAGIC)
                .putInt(rate)
                .putInt(ch)
                .putInt(enc)
                .array()
            enqueueAudio(hdr)
            thread(name = "udp-plc-$key", isDaemon = true) { pumpReorderLoop() }
        }

        fun offerPacket(seq: Int, payload: ByteArray) {
            synchronized(lock) {
                lastPacketMs = System.currentTimeMillis()
                if (!initializedSeq) {
                    initializedSeq = true
                    nextExpectedSeq = seq
                }
                if (seq < nextExpectedSeq) return
                reorderMap[seq] = payload
                while (reorderMap.size > 48) {
                    reorderMap.pollFirstEntry()
                }
                lock.notifyAll()
            }
        }

        private fun pumpReorderLoop() {
            var gapWaitStartMs = 0L
            while (!closed.get() && isRunning()) {
                val now = System.currentTimeMillis()
                var chunkToEmit: ByteArray? = null
                synchronized(lock) {
                    if (now - lastPacketMs > 3000L) {
                        close()
                        return
                    }
                    val exact = reorderMap.remove(nextExpectedSeq)
                    if (exact != null) {
                        nextExpectedSeq++
                        gapWaitStartMs = 0L
                        consecutiveLosses = 0
                        receivedCount++
                        lastGoodFrame = exact
                        chunkToEmit = exact
                    } else if (reorderMap.isNotEmpty()) {
                        val earliest = reorderMap.firstKey()
                        if (earliest > nextExpectedSeq) {
                            if (gapWaitStartMs == 0L) {
                                gapWaitStartMs = now
                            }
                            if (now - gapWaitStartMs >= 18L || reorderMap.size >= 4) {
                                lostCount++
                                consecutiveLosses++
                                nextExpectedSeq++
                                gapWaitStartMs = 0L
                                chunkToEmit = concealPacketLoss()
                            } else {
                                lock.wait(6L)
                            }
                        } else {
                            reorderMap.remove(earliest)
                        }
                    } else {
                        lock.wait(25L)
                    }
                }
                if (chunkToEmit != null) {
                    enqueueAudio(chunkToEmit!!)
                    publishLossStats()
                }
            }
            close()
        }

        private fun concealPacketLoss(): ByteArray? {
            if (enc != ENC_PCM_16 && enc != ENC_PCM_24 && enc != ENC_PCM_FLOAT) {
                return null
            }
            val prev = lastGoodFrame ?: return null
            if (consecutiveLosses > 6) {
                return ByteArray(prev.size)
            }
            val decay = when (consecutiveLosses) {
                1 -> 0.65f
                2 -> 0.40f
                3 -> 0.22f
                else -> 0.10f
            }
            return attenuatePcmBytes(prev, enc, decay)
        }

        private fun publishLossStats() {
            val total = receivedCount + lostCount
            if (total > 0 && total % 25L == 0L) {
                val pct = (lostCount.toFloat() * 100f) / total.toFloat()
                TelemetryStore.updateRx(packetLossPct = pct)
                mainHandler.post { Bus.rxPacketLossPct = pct }
            }
        }

        private fun enqueueAudio(bytes: ByteArray) {
            if (bytes.isEmpty()) return
            while (!queue.offer(bytes)) {
                val dropped = queue.poll() ?: break
                queuedBytes.addAndGet(-dropped.size)
            }
            queuedBytes.addAndGet(bytes.size)
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                sessions.remove(key)
                synchronized(lock) { lock.notifyAll() }
                queue.offer(eofSentinel)
                if (sessions.isEmpty()) {
                    TelemetryStore.updateRx(packetLossPct = 0f)
                    mainHandler.post { Bus.rxPacketLossPct = 0f }
                }
            }
        }
    }

    fun startLoop() {
        var bound: DatagramSocket? = null
        var tries = 0
        while (isRunning() && bound == null && tries < 15) {
            tries++
            try {
                bound = DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(PORT))
                    soTimeout = 1000
                }
            } catch (_: Exception) {
                if (!isRunning()) break
                try { Thread.sleep(150) } catch (_: InterruptedException) { return }
            }
        }
        if (bound == null) return
        socket = bound
        val buf = ByteArray(4096)
        try {
            while (isRunning()) {
                val pkt = DatagramPacket(buf, buf.size)
                try {
                    bound.receive(pkt)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                if (pkt.length <= UDP_HDR_SIZE) continue
                val bb = ByteBuffer.wrap(pkt.data, 0, UDP_HDR_SIZE)
                if (bb.int != MAGIC_UDP) continue
                val streamId = bb.int
                val seq = bb.int
                val rate = bb.int.coerceIn(8000, 768000)
                val ch = bb.get().toInt().coerceIn(1, 2)
                val enc = bb.get().toInt()
                val host = pkt.address.hostAddress ?: "UDP"
                val key = "udp-$host-$streamId"
                val payload = pkt.data.copyOfRange(UDP_HDR_SIZE, pkt.length)

                var session = sessions[key]
                if (session == null) {
                    val hostPrefix = "udp-$host-"
                    for ((oldKey, oldSession) in sessions) {
                        if (oldKey != key && oldKey.startsWith(hostPrefix)) {
                            oldSession.close()
                        }
                    }
                    session = UdpSession(key, "$host (UDP)", rate, ch, enc)
                    val prev = sessions.putIfAbsent(key, session)
                    if (prev != null) {
                        session.close()
                        session = prev
                    } else {
                        val sRef = session
                        thread(name = "rx-udp-mixer-$host", isDaemon = true) {
                            try {
                                onSession(key, sRef.senderLabel, DataInputStream(sRef.audioStream), sRef)
                            } catch (t: Throwable) {
                                if (isRunning()) logCrash(ctx, t)
                            } finally {
                                sRef.close()
                            }
                        }
                    }
                }
                session.offerPacket(seq, payload)
            }
        } catch (_: Exception) {
        } finally {
            close()
        }
    }

    fun close() {
        for (s in sessions.values) {
            try { s.close() } catch (_: Throwable) {}
        }
        sessions.clear()
        try { socket?.close() } catch (_: Throwable) {}
        socket = null
        TelemetryStore.updateRx(packetLossPct = 0f)
        mainHandler.post { Bus.rxPacketLossPct = 0f }
    }
}

private fun attenuatePcmBytes(src: ByteArray, enc: Int, gain: Float): ByteArray {
    val out = ByteArray(src.size)
    when (enc) {
        ENC_PCM_16 -> {
            var i = 0
            while (i + 1 < src.size) {
                val s = ((src[i + 1].toInt() shl 8) or (src[i].toInt() and 0xFF)).toShort().toInt()
                val v = (s * gain).toInt().coerceIn(-32768, 32767)
                out[i] = (v and 0xFF).toByte()
                out[i + 1] = ((v shr 8) and 0xFF).toByte()
                i += 2
            }
        }
        ENC_PCM_24 -> {
            var i = 0
            while (i + 2 < src.size) {
                val s24 = (src[i + 2].toInt() shl 16) or
                    ((src[i + 1].toInt() and 0xFF) shl 8) or
                    (src[i].toInt() and 0xFF)
                val v = (s24 * gain).toInt().coerceIn(-8388608, 8388607)
                out[i] = (v and 0xFF).toByte()
                out[i + 1] = ((v shr 8) and 0xFF).toByte()
                out[i + 2] = ((v shr 16) and 0xFF).toByte()
                i += 3
            }
        }
        ENC_PCM_FLOAT -> {
            val inBb = ByteBuffer.wrap(src).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            val outBb = ByteBuffer.wrap(out).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            val count = src.size / 4
            repeat(count) {
                outBb.putFloat(inBb.getFloat() * gain)
            }
        }
    }
    return out
}
