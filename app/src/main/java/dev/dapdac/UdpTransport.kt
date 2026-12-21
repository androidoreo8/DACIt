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
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.random.Random

private const val UDP_MAX_PCM_PAYLOAD = 1344
private const val CONFIG_RESEND_FRAMES = 25
private const val CONFIG_RESEND_MS = 2000L

/**
 * UDP audio sender supporting:
 * - Legacy unfragmented 18-byte MAGIC_UDP datagrams for raw PCM / DoP
 * - Extended 26-byte MAGIC_UDP_FRAG datagrams for fragmented Opus/AAC/FLAC frames
 * - Automatic CSD-0 caching, periodic UDP re-transmission, and TCP control-channel mirroring
 */
class UdpAudioOutputStream(
    private val host: InetAddress,
    private val port: Int,
    private val network: Network? = null,
    private val onCodecConfig: ((CodecConfigPayload) -> Unit)? = null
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

    private var cachedCsdFrame: ByteArray? = null
    private var framesSinceConfig = 0
    private var lastConfigSentMs = 0L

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
                    val pkt = UdpWireCodec.buildLegacyPacket(streamId, seq++, rate, ch, enc, b, off + pos, take)
                    socket.send(DatagramPacket(pkt, pkt.size, host, port))
                    pos += take
                }
            } else {
                // Compressed frames arrive as discrete [len:4][payload] buffers where len < 0 signals CSD-0
                val isConfigFrame = if (len >= 4) {
                    val frameLen = ByteBuffer.wrap(b, off, 4).order(ByteOrder.BIG_ENDIAN).int
                    frameLen < 0
                } else false

                val now = System.currentTimeMillis()
                if (isConfigFrame) {
                    val rawFrame = b.copyOfRange(off, off + len)
                    cachedCsdFrame = rawFrame
                    lastConfigSentMs = now
                    framesSinceConfig = 0
                    val csdBytes = if (rawFrame.size > 4) rawFrame.copyOfRange(4, rawFrame.size) else ByteArray(0)
                    runCatching {
                        onCodecConfig?.invoke(CodecConfigPayload(enc, rate, ch, csdBytes))
                    }
                    sendExtendedFrame(rawFrame, UDP_FLAG_CODEC_CONFIG)
                    return
                }

                // Periodically re-transmit CSD-0 so late-joining or lossy UDP receivers recover automatically
                val csd = cachedCsdFrame
                if (csd != null && (framesSinceConfig >= CONFIG_RESEND_FRAMES || now - lastConfigSentMs >= CONFIG_RESEND_MS)) {
                    framesSinceConfig = 0
                    lastConfigSentMs = now
                    sendExtendedFrame(csd, UDP_FLAG_CODEC_CONFIG)
                }

                val frameBytes = b.copyOfRange(off, off + len)
                sendExtendedFrame(frameBytes, 0)
                framesSinceConfig++
            }
        }
    }

    private fun sendExtendedFrame(frameBytes: ByteArray, flags: Int) {
        val pkts = UdpWireCodec.buildFragPackets(
            streamId = streamId,
            frameSeq = seq++,
            sampleRate = rate,
            channels = ch,
            encoding = enc,
            flags = flags,
            framePayload = frameBytes,
            maxFragPayload = UdpWireCodec.MAX_FRAG_PAYLOAD
        )
        for (pkt in pkts) {
            socket.send(DatagramPacket(pkt, pkt.size, host, port))
        }
    }

    override fun close() {
        try { socket.close() } catch (_: Throwable) {}
    }
}

class UdpAudioReceiver(
    private val ctx: Context,
    private val listenPort: Int = PORT,
    private val isRunning: () -> Boolean,
    private val onSession: (id: String, label: String, dis: DataInputStream, closable: Closeable) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var socket: DatagramSocket? = null
    private val sessions = ConcurrentHashMap<String, UdpSession>()
    @Volatile private var externalCsd: CodecConfigPayload? = null

    /** Injects a codec config received reliably over TCP control channel (EXT_CODEC_CONFIG). */
    fun injectExternalCodecConfig(cfg: CodecConfigPayload) {
        externalCsd = cfg
        for (s in sessions.values) {
            s.injectCodecConfig(cfg)
        }
    }

    private inner class UdpSession(
        val key: String,
        val senderLabel: String,
        val rate: Int,
        val ch: Int,
        val enc: Int
    ) : Closeable {
        val reassembler = UdpFragmentReassembler(timeoutMs = 140L)
        val jitterBuffer = AdaptiveJitterBuffer(enc, rate, ch, maxQueueFrames = 96)
        val lock = Object()
        val queue = ArrayBlockingQueue<ByteArray>(96)
        val queuedBytes = AtomicInteger(0)
        val closed = AtomicBoolean(false)
        val eofSentinel = ByteArray(0)
        @Volatile var lastPacketMs = System.currentTimeMillis()
        @Volatile private var cachedCsdFrame: ByteArray? = null
        @Volatile private var csdInjected = false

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
            externalCsd?.let { cfg ->
                if (cfg.encodingCode == enc && cfg.csd0.isNotEmpty()) {
                    injectCodecConfig(cfg)
                }
            }
            thread(name = "udp-jb-$key", isDaemon = true) { pumpReorderLoop() }
        }

        fun injectCodecConfig(cfg: CodecConfigPayload) {
            if (cfg.encodingCode != enc || cfg.csd0.isEmpty()) return
            val frame = ByteArray(4 + cfg.csd0.size)
            ByteBuffer.wrap(frame, 0, 4).order(ByteOrder.BIG_ENDIAN).putInt(-cfg.csd0.size)
            System.arraycopy(cfg.csd0, 0, frame, 4, cfg.csd0.size)
            synchronized(lock) {
                cachedCsdFrame = frame
                if (!csdInjected) {
                    csdInjected = true
                    enqueueAudio(frame)
                }
            }
        }

        fun offerDatagram(parsed: UdpWireCodec.ParsedDatagram) {
            val now = System.currentTimeMillis()
            synchronized(lock) {
                lastPacketMs = now
                val frame = reassembler.offer(parsed, now) ?: return
                if (frame.isCodecConfig) {
                    cachedCsdFrame = frame.data
                    if (!csdInjected) {
                        csdInjected = true
                        enqueueAudio(frame.data)
                    }
                    lock.notifyAll()
                    return
                }
                if (!csdInjected) {
                    val csd = cachedCsdFrame
                    if (csd != null) {
                        csdInjected = true
                        enqueueAudio(csd)
                    }
                }
                jitterBuffer.offer(frame.seq, frame.data, now)
                lock.notifyAll()
            }
        }

        private fun pumpReorderLoop() {
            var lastStatsMs = 0L
            while (!closed.get() && isRunning()) {
                val now = System.currentTimeMillis()
                var emitted: EmittedFrame? = null
                var statsSnapshot: JitterBufferStats? = null
                var fragDrops = 0L
                synchronized(lock) {
                    if (now - lastPacketMs > 3000L) {
                        close()
                        return
                    }
                    reassembler.evictExpired(now)
                    emitted = jitterBuffer.pollNext(now, Bus.bufferMode, Bus.customBufferMs)
                    if (emitted == null) {
                        val waitMs = if (jitterBuffer.bufferedFrameCount() > 0) 4L else 18L
                        lock.wait(waitMs)
                    }
                    if (now - lastStatsMs >= 250L) {
                        lastStatsMs = now
                        statsSnapshot = jitterBuffer.stats(Bus.bufferMode, Bus.customBufferMs)
                        fragDrops = reassembler.droppedFrames
                    }
                }
                if (emitted != null) {
                    enqueueAudio(emitted!!.data)
                }
                if (statsSnapshot != null) {
                    publishStats(statsSnapshot!!, fragDrops)
                }
            }
            close()
        }

        private fun publishStats(s: JitterBufferStats, fragDrops: Long) {
            val targetInt = s.targetBufferMs.toInt()
            val reordInt = s.reorderedCount.toInt()
            val plcInt = s.concealedFrames.toInt()
            val fragInt = fragDrops.toInt()
            TelemetryStore.updateRx(
                packetLossPct = s.packetLossPct,
                jitterMs = s.jitterMs,
                targetBufferMs = targetInt,
                reorderedCount = reordInt,
                concealedFrames = plcInt,
                fragDropCount = fragInt
            )
            mainHandler.post {
                Bus.rxPacketLossPct = s.packetLossPct
                Bus.rxJitterMs = s.jitterMs
                Bus.rxTargetBufferMs = targetInt
                Bus.rxReorderedCount = reordInt
                Bus.rxConcealedFrames = plcInt
                Bus.rxFragDropCount = fragInt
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
                synchronized(lock) {
                    reassembler.clear()
                    jitterBuffer.clear()
                    lock.notifyAll()
                }
                queue.offer(eofSentinel)
                if (sessions.isEmpty()) {
                    TelemetryStore.updateRx(
                        packetLossPct = 0f,
                        jitterMs = 0f,
                        targetBufferMs = 0,
                        reorderedCount = 0,
                        concealedFrames = 0,
                        fragDropCount = 0
                    )
                    mainHandler.post {
                        Bus.rxPacketLossPct = 0f
                        Bus.rxJitterMs = 0f
                        Bus.rxTargetBufferMs = 0
                        Bus.rxReorderedCount = 0
                        Bus.rxConcealedFrames = 0
                        Bus.rxFragDropCount = 0
                    }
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
                    bind(InetSocketAddress(listenPort))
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
                val parsed = UdpWireCodec.parseDatagram(pkt.data, pkt.length) ?: continue
                val host = pkt.address.hostAddress ?: "UDP"
                val key = "udp-$listenPort-$host-${parsed.streamId}"

                var session = sessions[key]
                if (session == null) {
                    val hostPrefix = "udp-$listenPort-$host-"
                    for ((oldKey, oldSession) in sessions) {
                        if (oldKey != key && oldKey.startsWith(hostPrefix)) {
                            oldSession.close()
                        }
                    }
                    session = UdpSession(key, "$host (UDP)", parsed.sampleRate, parsed.channels, parsed.encoding)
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
                session.offerDatagram(parsed)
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
        TelemetryStore.updateRx(
            packetLossPct = 0f,
            jitterMs = 0f,
            targetBufferMs = 0,
            reorderedCount = 0,
            concealedFrames = 0,
            fragDropCount = 0
        )
        mainHandler.post {
            Bus.rxPacketLossPct = 0f
            Bus.rxJitterMs = 0f
            Bus.rxTargetBufferMs = 0
            Bus.rxReorderedCount = 0
            Bus.rxConcealedFrames = 0
            Bus.rxFragDropCount = 0
        }
    }
}
