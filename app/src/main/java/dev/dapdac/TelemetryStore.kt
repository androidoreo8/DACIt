package dev.dapdac

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

enum class BitPerfectTier {
    BIT_PERFECT_HAL,
    DIRECT_HAL,
    NON_BIT_PERFECT
}

data class AudioTelemetrySnapshot(
    val level: Float = 0f,
    val kbps: Int = 0,
    val packetLossPct: Float = 0f,
    val info: String = "",
    val waveform: FloatArray = FloatArray(32),
    val bitPerfectTier: BitPerfectTier = BitPerfectTier.NON_BIT_PERFECT,
    val bitPerfectReason: String = "",
    val bufferMs: Int = 0,
    val underrunCount: Int = 0,
    val jitterMs: Float = 0f,
    val targetBufferMs: Int = 0,
    val rttMs: Float = 0f,
    val reorderedCount: Int = 0,
    val concealedFrames: Int = 0,
    val fragDropCount: Int = 0
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AudioTelemetrySnapshot) return false
        return level == other.level &&
            kbps == other.kbps &&
            packetLossPct == other.packetLossPct &&
            info == other.info &&
            waveform.contentEquals(other.waveform) &&
            bitPerfectTier == other.bitPerfectTier &&
            bitPerfectReason == other.bitPerfectReason &&
            bufferMs == other.bufferMs &&
            underrunCount == other.underrunCount &&
            jitterMs == other.jitterMs &&
            targetBufferMs == other.targetBufferMs &&
            rttMs == other.rttMs &&
            reorderedCount == other.reorderedCount &&
            concealedFrames == other.concealedFrames &&
            fragDropCount == other.fragDropCount
    }

    override fun hashCode(): Int {
        var result = level.hashCode()
        result = 31 * result + kbps
        result = 31 * result + packetLossPct.hashCode()
        result = 31 * result + info.hashCode()
        result = 31 * result + waveform.contentHashCode()
        result = 31 * result + bitPerfectTier.hashCode()
        result = 31 * result + bitPerfectReason.hashCode()
        result = 31 * result + bufferMs
        result = 31 * result + underrunCount
        result = 31 * result + jitterMs.hashCode()
        result = 31 * result + targetBufferMs
        result = 31 * result + rttMs.hashCode()
        result = 31 * result + reorderedCount
        result = 31 * result + concealedFrames
        result = 31 * result + fragDropCount
        return result
    }
}

data class NowPlayingSnapshot(
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val sourceLabel: String = "",
    val durationMs: Long = 0L,
    val positionMs: Long = 0L,
    val positionUpdatedElapsedMs: Long = 0L,
    val isPlaying: Boolean = false,
    val artHash: String = "",
    val artBitmap: Bitmap? = null,
    val accentArgb: Int = 0
) {
    val isActive: Boolean get() = title.isNotBlank() || artist.isNotBlank()

    fun estimatedPositionMs(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Long {
        if (durationMs <= 0L) return positionMs.coerceAtLeast(0L)
        if (!isPlaying || positionUpdatedElapsedMs <= 0L) {
            return positionMs.coerceIn(0L, durationMs)
        }
        val delta = (nowElapsedMs - positionUpdatedElapsedMs).coerceAtLeast(0L)
        return (positionMs + delta).coerceIn(0L, durationMs)
    }
}

object TelemetryStore {
    private val _rxTelemetry = MutableStateFlow(AudioTelemetrySnapshot())
    val rxTelemetry: StateFlow<AudioTelemetrySnapshot> = _rxTelemetry.asStateFlow()

    private val _txTelemetry = MutableStateFlow(AudioTelemetrySnapshot())
    val txTelemetry: StateFlow<AudioTelemetrySnapshot> = _txTelemetry.asStateFlow()

    private val _micTelemetry = MutableStateFlow(AudioTelemetrySnapshot())
    val micTelemetry: StateFlow<AudioTelemetrySnapshot> = _micTelemetry.asStateFlow()

    private val _rxNowPlaying = MutableStateFlow(NowPlayingSnapshot())
    val rxNowPlaying: StateFlow<NowPlayingSnapshot> = _rxNowPlaying.asStateFlow()

    private val _txNowPlaying = MutableStateFlow(NowPlayingSnapshot())
    val txNowPlaying: StateFlow<NowPlayingSnapshot> = _txNowPlaying.asStateFlow()

    private val _txSignalPath = MutableStateFlow(SignalPathPayload())
    val txSignalPath: StateFlow<SignalPathPayload> = _txSignalPath.asStateFlow()

    private val _rxSignalPath = MutableStateFlow(SignalPathPayload())
    val rxSignalPath: StateFlow<SignalPathPayload> = _rxSignalPath.asStateFlow()

    private val artLock = Any()
    private var cachedArtHash: String = ""
    private var cachedArtBytes: ByteArray = ByteArray(0)
    private var cachedArtBitmap: Bitmap? = null
    private var cachedArtAccent: Int = 0

    fun updateRx(
        level: Float = _rxTelemetry.value.level,
        kbps: Int = _rxTelemetry.value.kbps,
        packetLossPct: Float = _rxTelemetry.value.packetLossPct,
        info: String = _rxTelemetry.value.info,
        waveform: FloatArray = _rxTelemetry.value.waveform,
        bitPerfectTier: BitPerfectTier = _rxTelemetry.value.bitPerfectTier,
        bitPerfectReason: String = _rxTelemetry.value.bitPerfectReason,
        bufferMs: Int = _rxTelemetry.value.bufferMs,
        underrunCount: Int = _rxTelemetry.value.underrunCount,
        jitterMs: Float = _rxTelemetry.value.jitterMs,
        targetBufferMs: Int = _rxTelemetry.value.targetBufferMs,
        rttMs: Float = _rxTelemetry.value.rttMs,
        reorderedCount: Int = _rxTelemetry.value.reorderedCount,
        concealedFrames: Int = _rxTelemetry.value.concealedFrames,
        fragDropCount: Int = _rxTelemetry.value.fragDropCount
    ) {
        _rxTelemetry.value = AudioTelemetrySnapshot(
            level = level,
            kbps = kbps,
            packetLossPct = packetLossPct,
            info = info,
            waveform = waveform,
            bitPerfectTier = bitPerfectTier,
            bitPerfectReason = bitPerfectReason,
            bufferMs = bufferMs,
            underrunCount = underrunCount,
            jitterMs = jitterMs,
            targetBufferMs = targetBufferMs,
            rttMs = rttMs,
            reorderedCount = reorderedCount,
            concealedFrames = concealedFrames,
            fragDropCount = fragDropCount
        )
    }

    fun resetRx() {
        _rxTelemetry.value = AudioTelemetrySnapshot()
        _rxNowPlaying.value = NowPlayingSnapshot()
        _rxSignalPath.value = SignalPathPayload()
    }

    fun updateTx(
        level: Float = _txTelemetry.value.level,
        kbps: Int = _txTelemetry.value.kbps,
        info: String = _txTelemetry.value.info,
        waveform: FloatArray = _txTelemetry.value.waveform,
        bitPerfectTier: BitPerfectTier = _txTelemetry.value.bitPerfectTier,
        bitPerfectReason: String = _txTelemetry.value.bitPerfectReason,
        bufferMs: Int = _txTelemetry.value.bufferMs,
        underrunCount: Int = _txTelemetry.value.underrunCount,
        rttMs: Float = _txTelemetry.value.rttMs
    ) {
        _txTelemetry.value = AudioTelemetrySnapshot(
            level = level,
            kbps = kbps,
            packetLossPct = 0f,
            info = info,
            waveform = waveform,
            bitPerfectTier = bitPerfectTier,
            bitPerfectReason = bitPerfectReason,
            bufferMs = bufferMs,
            underrunCount = underrunCount,
            rttMs = rttMs
        )
    }

    fun resetTx() {
        _txTelemetry.value = AudioTelemetrySnapshot()
        _txNowPlaying.value = NowPlayingSnapshot()
        _txSignalPath.value = SignalPathPayload()
    }

    fun updateMic(
        level: Float = _micTelemetry.value.level,
        kbps: Int = _micTelemetry.value.kbps,
        info: String = _micTelemetry.value.info,
        waveform: FloatArray = _micTelemetry.value.waveform,
        bufferMs: Int = _micTelemetry.value.bufferMs,
        rttMs: Float = _micTelemetry.value.rttMs
    ) {
        _micTelemetry.value = AudioTelemetrySnapshot(
            level = level,
            kbps = kbps,
            info = info,
            waveform = waveform,
            bufferMs = bufferMs,
            rttMs = rttMs
        )
    }

    fun resetMic() {
        _micTelemetry.value = AudioTelemetrySnapshot()
    }

    fun publishTxSignalPath(path: SignalPathPayload) {
        _txSignalPath.value = path
    }

    fun publishRxSignalPath(path: SignalPathPayload) {
        _rxSignalPath.value = path
    }

    fun publishTxNowPlaying(snapshot: NowPlayingSnapshot) {
        _txNowPlaying.value = snapshot
    }

    fun publishRxMetadata(
        title: String,
        artist: String,
        album: String,
        sourceLabel: String,
        durationMs: Long,
        positionMs: Long,
        isPlaying: Boolean,
        artHash: String
    ) {
        val cur = _rxNowPlaying.value
        val (bmp, accent) = synchronized(artLock) {
            when {
                artHash.isBlank() -> null to 0
                artHash == cachedArtHash -> cachedArtBitmap to cachedArtAccent
                artHash == cur.artHash -> cur.artBitmap to cur.accentArgb
                else -> null to 0
            }
        }
        _rxNowPlaying.value = NowPlayingSnapshot(
            title = title,
            artist = artist,
            album = album,
            sourceLabel = sourceLabel,
            durationMs = durationMs.coerceAtLeast(0L),
            positionMs = positionMs.coerceAtLeast(0L),
            positionUpdatedElapsedMs = SystemClock.elapsedRealtime(),
            isPlaying = isPlaying,
            artHash = artHash,
            artBitmap = bmp,
            accentArgb = accent
        )
    }

    fun publishRxArtwork(hash: String, webpBytes: ByteArray) {
        if (hash.isBlank() || webpBytes.isEmpty()) return
        val decoded = runCatching {
            BitmapFactory.decodeByteArray(webpBytes, 0, webpBytes.size)
        }.getOrNull() ?: return
        val accent = sampleAccentArgb(decoded)
        synchronized(artLock) {
            cachedArtHash = hash
            cachedArtBytes = webpBytes
            cachedArtBitmap = decoded
            cachedArtAccent = accent
        }
        val cur = _rxNowPlaying.value
        if (cur.artHash == hash || cur.artHash.isBlank()) {
            _rxNowPlaying.value = cur.copy(
                artHash = hash,
                artBitmap = decoded,
                accentArgb = accent
            )
        }
    }

    fun cachedArtworkBytesForHash(hash: String): ByteArray? = synchronized(artLock) {
        if (hash.isNotBlank() && hash == cachedArtHash && cachedArtBytes.isNotEmpty()) cachedArtBytes else null
    }

    fun encodeArtworkWebp(bmp: Bitmap): Pair<String, ByteArray>? {
        return try {
            val maxDim = 256
            val w = bmp.width.coerceAtLeast(1)
            val h = bmp.height.coerceAtLeast(1)
            val scale = minOf(maxDim.toFloat() / w, maxDim.toFloat() / h, 1f)
            val scaled = if (scale < 0.99f) {
                Bitmap.createScaledBitmap(bmp, maxOf(1, (w * scale).toInt()), maxOf(1, (h * scale).toInt()), true)
            } else {
                bmp
            }
            val baos = ByteArrayOutputStream()
            val fmt = if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else @Suppress("DEPRECATION") Bitmap.CompressFormat.WEBP
            scaled.compress(fmt, 78, baos)
            val bytes = baos.toByteArray()
            if (bytes.isEmpty() || bytes.size > 160_000) return null
            val md = MessageDigest.getInstance("SHA-256").digest(bytes)
            val hash = md.take(8).joinToString("") { "%02x".format(it) }
            synchronized(artLock) {
                cachedArtHash = hash
                cachedArtBytes = bytes
                cachedArtBitmap = scaled
                cachedArtAccent = sampleAccentArgb(scaled)
            }
            hash to bytes
        } catch (_: Throwable) {
            null
        }
    }

    fun sampleAccentArgb(bmp: Bitmap): Int {
        return try {
            val tiny = Bitmap.createScaledBitmap(bmp, 6, 6, true)
            var rSum = 0L
            var gSum = 0L
            var bSum = 0L
            var count = 0L
            for (y in 0 until 6) {
                for (x in 0 until 6) {
                    val c = tiny.getPixel(x, y)
                    val r = (c shr 16) and 0xFF
                    val g = (c shr 8) and 0xFF
                    val b = c and 0xFF
                    val lum = (r * 299 + g * 587 + b * 114) / 1000
                    if (lum in 28..225) {
                        rSum += r; gSum += g; bSum += b; count++
                    }
                }
            }
            if (tiny !== bmp) tiny.recycle()
            if (count == 0L) return 0
            val r = (rSum / count).toInt().coerceIn(0, 255)
            val g = (gSum / count).toInt().coerceIn(0, 255)
            val b = (bSum / count).toInt().coerceIn(0, 255)
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        } catch (_: Throwable) {
            0
        }
    }
}
