package dev.dapdac

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

class SenderFanout(
    private val ctx: Context,
    private val onRemoteCommand: (Int) -> Unit,
    private val onRemoteShutdown: (hostKey: String) -> Unit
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
    }

    private fun spawnCmdReader(
        name: String,
        stream: InputStream,
        hostKey: String,
        notifyShutdown: Boolean
    ): Thread = thread(name = name) {
        val buf = ByteArray(1)
        while (active) {
            try {
                val n = stream.read(buf)
                if (n < 0) {
                    if (notifyShutdown) onRemoteShutdown(hostKey)
                    break
                }
                if (n == 1) {
                    val c = buf[0].toInt() and 0xFF
                    when (c) {
                        CMD_SHUTDOWN -> {
                            onRemoteShutdown(hostKey)
                            break
                        }
                        CMD_PAUSE_STREAM -> Bus.txPaused = true
                        CMD_RESUME_STREAM -> Bus.txPaused = false
                        else -> onRemoteCommand(c)
                    }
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

    private fun setStatus(hostKey: String, status: String) {
        mainHandler.post {
            Bus.targetStatuses[hostKey] = status
        }
    }

    private fun removeSink(sink: TargetSink) {
        sink.alive = false
        sinks.remove(sink)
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
                    thread { try { out.write(CMD_SHUTDOWN); out.flush() } catch (_: Throwable) {} }
                }
            }
            if (sinks.isNotEmpty()) try { Thread.sleep(40) } catch (_: InterruptedException) {}
        }
        for (sink in sinks.toList()) {
            sink.alive = false
            try { sink.writerThread?.interrupt() } catch (_: Throwable) {}
            removeSink(sink)
        }
        mainHandler.post { Bus.targetStatuses.clear() }
    }
}
