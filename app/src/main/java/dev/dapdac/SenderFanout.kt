package dev.dapdac

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.roundToInt

class SenderFanout(
    private val ctx: Context,
    private val onRemoteCommand: (Int) -> Unit,
    private val onRemoteShutdown: (hostKey: String) -> Unit,
    private val onExtFrame: (hostKey: String, type: Int, payload: ByteArray) -> Unit = { _, _, _ -> }
) {
    data class DelayedFrame(val data: ByteArray, val sendAtNanos: Long)

    class TargetSink(
        val hostKey: String,
        val audioOut: OutputStream,
        val cmdOut: OutputStream?,
        val audioClosable: Closeable?,
        val cmdClosable: Closeable?,
        val audioIn: InputStream?,
        val cmdIn: InputStream?
    ) {
        val queue = ArrayBlockingQueue<DelayedFrame>(48)
        @Volatile var alive = true
        var writerThread: Thread? = null
        var readerThreads = ArrayList<Thread>()
    }

    private val sinks = CopyOnWriteArrayList<TargetSink>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val sentArtHashes = ConcurrentHashMap<String, String>()
    private val rttSamples = ConcurrentHashMap<String, MutableList<LongArray>>()
    private val rttLock = Any()
    @Volatile private var active = true

    fun sinkCount(): Int = sinks.count { it.alive }

    fun addSink(
        hostKey: String,
        headerBytes: ByteArray,
        audioOut: OutputStream,
        cmdOut: OutputStream?,
        audioClosable: Closeable?,
        cmdClosable: Closeable?,
        audioIn: InputStream?,
        cmdIn: InputStream?
    ) {
        audioOut.write(headerBytes)
        audioOut.flush()
        val sink = TargetSink(hostKey, audioOut, cmdOut, audioClosable, cmdClosable, audioIn, cmdIn)
        sinks.add(sink)
        setStatus(hostKey, "Streaming")

        sink.writerThread = thread(name = "tx-sink-$hostKey") {
            try {
                while (active && sink.alive) {
                    val item = sink.queue.take()
                    val delayNs = item.sendAtNanos - System.nanoTime()
                    if (delayNs > 1_000_000L) {
                        val waitMs = minOf(delayNs / 1_000_000L, 40L)
                        Thread.sleep(waitMs)
                    }
                    sink.audioOut.write(item.data)
                }
            } catch (_: InterruptedException) {
            } catch (t: Throwable) {
                if (active && sink.alive) {
                    setStatus(hostKey, "Disconnected (${t.javaClass.simpleName})")
                }
            } finally {
                removeSink(sink)
            }
        }

        if (audioIn != null) {
            sink.readerThreads += spawnCmdReader("tx-ain-$hostKey", audioIn, hostKey, notifyShutdown = true)
        }
        if (cmdIn != null) {
            sink.readerThreads += spawnCmdReader("tx-cin-$hostKey", cmdIn, hostKey, notifyShutdown = false)
        }

        val curMeta = TelemetryStore.txNowPlaying.value
        if (curMeta.isActive) {
            thread(name = "tx-meta-init-$hostKey", isDaemon = true) {
                sendNowPlayingToSink(sink, curMeta, TelemetryStore.cachedArtworkBytesForHash(curMeta.artHash))
            }
        }
    }

    private fun spawnCmdReader(
        name: String,
        stream: InputStream,
        hostKey: String,
        notifyShutdown: Boolean
    ): Thread = thread(name = name) {
        var shutdownHit = false
        val parser = ControlStreamParser(
            onSingleByte = { c ->
                when (c) {
                    CMD_SHUTDOWN -> {
                        shutdownHit = true
                        onRemoteShutdown(hostKey)
                    }
                    CMD_PAUSE_STREAM -> Bus.txPaused = true
                    CMD_RESUME_STREAM -> Bus.txPaused = false
                    else -> onRemoteCommand(c)
                }
            },
            onExtFrame = { type, payload ->
                if (type == EXT_PONG) {
                    ControlEnvelope.decodePong(payload)?.let { (txNs, rxNs) ->
                        val ackNs = System.nanoTime()
                        synchronized(rttLock) {
                            rttSamples.getOrPut(hostKey) { ArrayList() }
                                .add(longArrayOf(txNs, rxNs, ackNs))
                        }
                    }
                } else {
                    onExtFrame(hostKey, type, payload)
                }
            }
        )
        val buf = ByteArray(4096)
        while (active && !shutdownHit) {
            try {
                val n = stream.read(buf, 0, buf.size)
                if (n < 0) {
                    if (notifyShutdown) onRemoteShutdown(hostKey)
                    break
                }
                if (n > 0) {
                    parser.feedBytes(buf, 0, n)
                }
            } catch (_: Throwable) {
                if (notifyShutdown && active) onRemoteShutdown(hostKey)
                break
            }
        }
    }

    fun broadcastAudio(bytes: ByteArray, len: Int) {
        if (!active || len <= 0) return
        val copy = if (len == bytes.size) bytes.copyOf() else bytes.copyOfRange(0, len)
        val now = System.nanoTime()
        for (sink in sinks) {
            if (!sink.alive) continue
            val delayMs = (Bus.targetDelays[sink.hostKey] ?: 0).coerceIn(0, 200)
            val item = DelayedFrame(copy, now + delayMs * 1_000_000L)
            while (!sink.queue.offer(item)) {
                sink.queue.poll()
            }
        }
    }

    fun broadcastCommand(cmd: Int): Boolean {
        var sent = false
        for (sink in sinks) {
            if (!sink.alive) continue
            val out = sink.cmdOut ?: continue
            try {
                synchronized(out) {
                    out.write(cmd)
                    out.flush()
                }
                sent = true
            } catch (_: Throwable) {}
        }
        return sent
    }

    fun broadcastStateByte(stateByte: Int) {
        for (sink in sinks) {
            if (!sink.alive) continue
            val out = sink.cmdOut ?: continue
            try {
                synchronized(out) {
                    out.write(stateByte)
                    out.flush()
                }
            } catch (_: Throwable) {}
        }
    }

    fun broadcastExtFrame(frame: ByteArray) {
        if (!active || frame.isEmpty()) return
        for (sink in sinks) {
            if (!sink.alive) continue
            val out = sink.cmdOut ?: continue
            try {
                synchronized(out) {
                    out.write(frame)
                    out.flush()
                }
            } catch (_: Throwable) {}
        }
    }

    private fun sendNowPlayingToSink(sink: TargetSink, snap: NowPlayingSnapshot, artBytes: ByteArray?) {
        if (!active || !sink.alive) return
        val out = sink.cmdOut ?: return
        val metaFrame = ControlEnvelope.encodeMeta(
            title = snap.title,
            artist = snap.artist,
            album = snap.album,
            sourceLabel = snap.sourceLabel,
            durationMs = snap.durationMs,
            positionMs = snap.estimatedPositionMs(),
            isPlaying = snap.isPlaying,
            artHash = snap.artHash
        )
        try {
            synchronized(out) {
                out.write(metaFrame)
                val bytes = artBytes ?: TelemetryStore.cachedArtworkBytesForHash(snap.artHash)
                if (snap.artHash.isNotBlank() && bytes != null && bytes.isNotEmpty() && sentArtHashes[sink.hostKey] != snap.artHash) {
                    out.write(ControlEnvelope.encodeArt(snap.artHash, bytes))
                    sentArtHashes[sink.hostKey] = snap.artHash
                }
                out.flush()
            }
        } catch (_: Throwable) {}
    }

    fun broadcastNowPlaying(snap: NowPlayingSnapshot, artBytes: ByteArray?) {
        if (!active) return
        for (sink in sinks) {
            sendNowPlayingToSink(sink, snap, artBytes)
        }
    }

    fun broadcastSignalPath(path: SignalPathPayload) {
        TelemetryStore.publishTxSignalPath(path)
        if (!active) return
        broadcastExtFrame(ControlEnvelope.encodeSignalPath(path))
    }

    fun runLatencyCalibration() {
        if (!active || Bus.isCalibrating) return
        val targetHosts = sinks.filter { it.alive && it.cmdOut != null }.map { it.hostKey }
        if (targetHosts.isEmpty()) return
        mainHandler.post { Bus.isCalibrating = true }
        thread(name = "tx-rtt-cal", isDaemon = true) {
            try {
                synchronized(rttLock) { rttSamples.clear() }
                repeat(6) {
                    val nowNs = System.nanoTime()
                    val ping = ControlEnvelope.encodePing(nowNs)
                    for (sink in sinks) {
                        if (!sink.alive) continue
                        val out = sink.cmdOut ?: continue
                        try {
                            synchronized(out) {
                                out.write(ping)
                                out.flush()
                            }
                        } catch (_: Throwable) {}
                    }
                    Thread.sleep(75)
                }
                Thread.sleep(200)

                val measured = synchronized(rttLock) {
                    rttSamples.mapValues { (_, list) -> list.toList() }
                }
                val rttMeans = HashMap<String, Float>()
                val jitters = HashMap<String, Float>()
                val drifts = HashMap<String, Float>()

                for ((host, list) in measured) {
                    if (list.isEmpty()) continue
                    val rtts = list.map { ((it[2] - it[0]) / 1_000_000f).coerceAtLeast(0.1f) }
                    val mean = rtts.average().toFloat()
                    val mad = rtts.map { abs(it - mean) }.average().toFloat()
                    var driftPpm = 0f
                    if (list.size >= 2) {
                        val first = list.first()
                        val last = list.last()
                        val dLocal = (last[0] - first[0]).toDouble()
                        val dRemote = (last[1] - first[1]).toDouble()
                        if (dLocal > 50_000_000.0 && dRemote > 0.0) {
                            driftPpm = (((dRemote - dLocal) / dLocal) * 1_000_000.0).toFloat().coerceIn(-500f, 500f)
                        }
                    }
                    rttMeans[host] = mean
                    jitters[host] = mad
                    drifts[host] = driftPpm
                }

                val maxOneWay = (rttMeans.values.maxOrNull() ?: 0f) * 0.5f
                val stats = rttMeans.keys.sorted().map { host ->
                    val rtt = rttMeans[host] ?: 0f
                    val delay = ((maxOneWay - rtt * 0.5f).roundToInt()).coerceIn(0, 200)
                    CalibrationStat(
                        host = host,
                        rttMs = rtt,
                        jitterMs = jitters[host] ?: 0f,
                        recommendedDelayMs = delay,
                        driftPpm = drifts[host] ?: 0f
                    )
                }
                mainHandler.post {
                    Bus.calibrationStats.clear()
                    Bus.calibrationStats.addAll(stats)
                    if (stats.size > 1) {
                        for (s in stats) {
                            Bus.targetDelays[s.host] = s.recommendedDelayMs
                        }
                        Prefs.scheduleSave(ctx)
                    }
                    Bus.isCalibrating = false
                }
            } catch (_: Throwable) {
                mainHandler.post { Bus.isCalibrating = false }
            }
        }
    }

    private fun setStatus(hostKey: String, status: String) {
        mainHandler.post {
            Bus.targetStatuses[hostKey] = status
        }
    }

    private fun removeSink(sink: TargetSink) {
        sink.alive = false
        sinks.remove(sink)
        sentArtHashes.remove(sink.hostKey)
        for (rt in sink.readerThreads) {
            try { rt.interrupt() } catch (_: Throwable) {}
        }
        try { sink.audioOut.close() } catch (_: Throwable) {}
        try { sink.audioClosable?.close() } catch (_: Throwable) {}
        try { sink.cmdClosable?.close() } catch (_: Throwable) {}
    }

    fun closeAll(sendShutdown: Boolean) {
        active = false
        if (sendShutdown) {
            for (sink in sinks) {
                val out = sink.cmdOut
                if (out != null && (sink.cmdClosable as? Socket)?.isClosed != true) {
                    thread { try { synchronized(out) { out.write(CMD_SHUTDOWN); out.flush() } } catch (_: Throwable) {} }
                }
            }
            if (sinks.isNotEmpty()) try { Thread.sleep(40) } catch (_: InterruptedException) {}
        }
        for (sink in sinks.toList()) {
            sink.alive = false
            try { sink.writerThread?.interrupt() } catch (_: Throwable) {}
            removeSink(sink)
        }
        mainHandler.post {
            Bus.targetStatuses.clear()
            Bus.isCalibrating = false
        }
    }
}
