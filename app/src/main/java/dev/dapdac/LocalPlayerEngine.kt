package dev.dapdac

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.random.Random

data class LocalTrack(
    val uriString: String,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val sampleRateHz: Int,
    val bitDepth: Int,
    val channelCount: Int,
    val formatTag: String
)

object LocalPlayerEngine {
    val queue = mutableStateListOf<LocalTrack>()
    var currentIndex by mutableIntStateOf(0)
    var playing by mutableStateOf(false)
    var repeatMode by mutableStateOf(RepeatMode.Off)
    var shuffle by mutableStateOf(false)
    var loadingFiles by mutableStateOf(false)

    private val trackJumpIndex = AtomicInteger(-1)
    private val pendingSeekMs = AtomicLong(-1L)
    private val queueChanged = AtomicBoolean(false)
    @Volatile private var initialized = false
    @Volatile var onMetadataBroadcast: ((NowPlayingSnapshot, ByteArray?) -> Unit)? = null

    fun init(ctx: Context) {
        if (initialized) return
        initialized = true
        val (uris, rep, shuf) = Prefs.loadPlayerQueue(ctx)
        repeatMode = rep
        shuffle = shuf
        if (uris.isNotEmpty()) {
            thread(name = "player-restore", isDaemon = true) {
                loadingFiles = true
                val loaded = uris.mapNotNull { u -> inspectTrack(ctx, Uri.parse(u)) }
                loadingFiles = false
                if (loaded.isNotEmpty()) {
                    queue.clear()
                    queue.addAll(loaded)
                    if (currentIndex !in queue.indices) currentIndex = 0
                }
            }
        }
    }

    fun currentTrack(): LocalTrack? = queue.getOrNull(currentIndex)

    fun addFileUris(ctx: Context, uris: List<Uri>) {
        if (uris.isEmpty()) return
        thread(name = "player-add-files", isDaemon = true) {
            loadingFiles = true
            try {
                for (u in uris) {
                    try {
                        ctx.contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    } catch (_: Throwable) {}
                    if (queue.none { it.uriString == u.toString() }) {
                        inspectTrack(ctx, u)?.let { queue.add(it) }
                    }
                }
                if (currentIndex !in queue.indices) currentIndex = 0
                saveQueueState(ctx)
            } finally {
                loadingFiles = false
            }
        }
    }

    fun addFolderTreeUri(ctx: Context, treeUri: Uri) {
        thread(name = "player-add-folder", isDaemon = true) {
            loadingFiles = true
            try {
                try {
                    ctx.contentResolver.takePersistableUriPermission(treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: Throwable) {}
                val collected = ArrayList<Uri>()
                collectAudioUrisInTree(ctx, treeUri, DocumentsContract.getTreeDocumentId(treeUri), collected, depth = 0)
                for (u in collected) {
                    if (queue.none { it.uriString == u.toString() }) {
                        inspectTrack(ctx, u)?.let { queue.add(it) }
                    }
                }
                if (currentIndex !in queue.indices) currentIndex = 0
                saveQueueState(ctx)
            } finally {
                loadingFiles = false
            }
        }
    }

    private fun collectAudioUrisInTree(
        ctx: Context,
        treeUri: Uri,
        docId: String,
        out: MutableList<Uri>,
        depth: Int
    ) {
        if (depth > 4 || out.size >= 400) return
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )
        val entries = ArrayList<Triple<String, String, String>>()
        try {
            ctx.contentResolver.query(childrenUri, projection, null, null, null)?.use { c ->
                val idIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                while (c.moveToNext()) {
                    val cid = if (idIdx >= 0) c.getString(idIdx) ?: continue else continue
                    val cname = if (nameIdx >= 0) c.getString(nameIdx).orEmpty() else ""
                    val cmime = if (mimeIdx >= 0) c.getString(mimeIdx).orEmpty() else ""
                    entries.add(Triple(cid, cname, cmime))
                }
            }
        } catch (_: Throwable) {
            return
        }
        entries.sortBy { it.second.lowercase() }
        for ((cid, cname, cmime) in entries) {
            if (cmime == DocumentsContract.Document.MIME_TYPE_DIR) {
                collectAudioUrisInTree(ctx, treeUri, cid, out, depth + 1)
            } else if (isLikelyAudioFile(cname, cmime)) {
                out.add(DocumentsContract.buildDocumentUriUsingTree(treeUri, cid))
            }
        }
    }

    private fun isLikelyAudioFile(name: String, mime: String): Boolean {
        if (mime.startsWith("audio/")) return true
        val lower = name.lowercase()
        return lower.endsWith(".flac") || lower.endsWith(".wav") || lower.endsWith(".aiff") ||
            lower.endsWith(".aif") || lower.endsWith(".m4a") || lower.endsWith(".alac") ||
            lower.endsWith(".opus") || lower.endsWith(".ogg") || lower.endsWith(".mp3") ||
            lower.endsWith(".dsf") || lower.endsWith(".wv")
    }

    fun inspectTrack(ctx: Context, uri: Uri): LocalTrack? {
        var title = queryDisplayName(ctx, uri) ?: "Track"
        var artist = ""
        var album = ""
        var durationMs = 0L
        var sampleRate = 48000
        var channels = 2
        var bitDepth = 16
        var mimeTag = "PCM"

        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(ctx, uri)
            mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() }?.let { title = it }
            artist = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST).orEmpty()
            album = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM).orEmpty()
            durationMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            if (Build.VERSION.SDK_INT >= 31) {
                mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_SAMPLERATE)?.toIntOrNull()?.let { sampleRate = it }
                mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITS_PER_SAMPLE)?.toIntOrNull()?.let {
                    if (it in listOf(16, 24, 32)) bitDepth = it
                }
            }
        } catch (_: Throwable) {
        } finally {
            runCatching { mmr.release() }
        }

        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(ctx, uri, null)
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        sampleRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    }
                    if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 2)
                    }
                    if (durationMs <= 0L && fmt.containsKey(MediaFormat.KEY_DURATION)) {
                        durationMs = fmt.getLong(MediaFormat.KEY_DURATION) / 1000L
                    }
                    if (Build.VERSION.SDK_INT >= 24 && fmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                        bitDepth = when (fmt.getInteger(MediaFormat.KEY_PCM_ENCODING)) {
                            AudioFormat.ENCODING_PCM_FLOAT -> 32
                            AudioFormat.ENCODING_PCM_24BIT_PACKED -> 24
                            AudioFormat.ENCODING_PCM_32BIT -> 24
                            else -> bitDepth
                        }
                    }
                    mimeTag = when {
                        mime.contains("flac") -> "FLAC"
                        mime.contains("raw") -> "WAV/PCM"
                        mime.contains("alac") -> "ALAC"
                        mime.contains("opus") -> "Opus"
                        mime.contains("vorbis") -> "Ogg"
                        mime.contains("mpeg") -> "MP3"
                        mime.contains("mp4a") -> "AAC/M4A"
                        else -> mime.substringAfter('/').uppercase()
                    }
                    break
                }
            }
        } catch (_: Throwable) {
            return null
        } finally {
            runCatching { extractor.release() }
        }

        val cleanTitle = title.substringBeforeLast('.').ifBlank { title }
        return LocalTrack(
            uriString = uri.toString(),
            title = cleanTitle,
            artist = artist,
            album = album,
            durationMs = durationMs,
            sampleRateHz = sampleRate.coerceIn(8000, 192000),
            bitDepth = bitDepth,
            channelCount = channels,
            formatTag = "$mimeTag · ${formatRateKHz(sampleRate)} / ${bitDepth}-bit"
        )
    }

    private fun queryDisplayName(ctx: Context, uri: Uri): String? {
        return try {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun extractArtworkWebp(ctx: Context, uriString: String): Pair<String, ByteArray>? {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(ctx, Uri.parse(uriString))
            val raw = mmr.embeddedPicture ?: return null
            val bmp = BitmapFactory.decodeByteArray(raw, 0, raw.size) ?: return null
            TelemetryStore.encodeArtworkWebp(bmp)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { mmr.release() }
        }
    }

    fun removeAt(ctx: Context, index: Int) {
        if (index !in queue.indices) return
        queue.removeAt(index)
        if (queue.isEmpty()) {
            currentIndex = 0
            playing = false
        } else if (currentIndex >= queue.size) {
            currentIndex = queue.lastIndex
        } else if (index == currentIndex) {
            trackJumpIndex.set(currentIndex)
        } else if (index < currentIndex) {
            currentIndex--
        }
        saveQueueState(ctx)
    }

    fun clearQueue(ctx: Context) {
        queue.clear()
        currentIndex = 0
        playing = false
        TelemetryStore.publishTxNowPlaying(NowPlayingSnapshot())
        saveQueueState(ctx)
    }

    fun selectTrack(index: Int) {
        if (index !in queue.indices) return
        currentIndex = index
        pendingSeekMs.set(-1L)
        trackJumpIndex.set(index)
        playing = true
    }

    fun skipNext(): Boolean {
        if (queue.isEmpty()) return false
        val next = when {
            shuffle && queue.size > 1 -> {
                var r = Random.nextInt(queue.size)
                if (r == currentIndex) r = (r + 1) % queue.size
                r
            }
            currentIndex + 1 < queue.size -> currentIndex + 1
            repeatMode == RepeatMode.All -> 0
            else -> return false
        }
        selectTrack(next)
        return true
    }

    fun skipPrev(): Boolean {
        if (queue.isEmpty()) return false
        val prev = if (currentIndex - 1 >= 0) currentIndex - 1 else if (repeatMode == RepeatMode.All) queue.lastIndex else 0
        selectTrack(prev)
        return true
    }

    fun togglePlayPause(): Boolean {
        playing = !playing
        val cur = TelemetryStore.txNowPlaying.value
        if (cur.isActive) {
            val upd = cur.copy(isPlaying = playing)
            TelemetryStore.publishTxNowPlaying(upd)
            onMetadataBroadcast?.invoke(upd, null)
        }
        return playing
    }

    fun seekToMs(posMs: Long) {
        pendingSeekMs.set(posMs.coerceAtLeast(0L))
    }

    fun seekRelativeSec(deltaSec: Int) {
        val curPos = TelemetryStore.txNowPlaying.value.estimatedPositionMs()
        val dur = TelemetryStore.txNowPlaying.value.durationMs
        val target = (curPos + deltaSec * 1000L).let { t ->
            if (dur > 0L) t.coerceIn(0L, dur) else t.coerceAtLeast(0L)
        }
        seekToMs(target)
    }

    fun toggleShuffle(ctx: Context) {
        shuffle = !shuffle
        saveQueueState(ctx)
    }

    fun cycleRepeat(ctx: Context) {
        repeatMode = when (repeatMode) {
            RepeatMode.Off -> RepeatMode.All
            RepeatMode.All -> RepeatMode.One
            RepeatMode.One -> RepeatMode.Off
        }
        saveQueueState(ctx)
    }

    private fun saveQueueState(ctx: Context) {
        Prefs.savePlayerQueue(ctx, queue.map { it.uriString }, repeatMode, shuffle)
    }

    fun desiredStreamFormat(): Triple<Int, Int, CodecMode> {
        val t = currentTrack() ?: return Triple(Bus.sampleRate, Bus.bitDepth, CodecMode.PCM)
        val rate = t.sampleRateHz.coerceIn(16000, 192000)
        val depth = when (t.bitDepth) {
            24, 32 -> t.bitDepth
            else -> 16
        }
        val codec = if (Bus.transport == Transport.BLUETOOTH) CodecMode.OPUS else CodecMode.PCM
        return Triple(rate, depth, codec)
    }

    /**
     * Streams the active queue as raw decoded PCM stereo chunks normalized to [streamRate] and [wireEncoding].
     * Uses MediaExtractor + MediaCodec directly without AudioPlaybackCapture or MediaProjection.
     */
    fun pumpQueueAudio(
        ctx: Context,
        streamRate: Int,
        wireEncoding: Int,
        encoder: AudioStreamEncoder?,
        fo: SenderFanout,
        isAlive: () -> Boolean,
        onStatusLine: (String) -> Unit
    ) {
        if (queue.isEmpty()) throw IllegalStateException("Add tracks in the Player tab first")
        if (currentIndex !in queue.indices) currentIndex = 0
        playing = true
        trackJumpIndex.set(-1)

        val framesPerTick = maxOf(1, streamRate / 100)
        val tickNs = 10_000_000L // 10 ms precise clock pacing
        val silenceBytes = ByteArray(
            when (wireEncoding) {
                ENC_PCM_FLOAT -> framesPerTick * 8
                ENC_PCM_24 -> framesPerTick * 6
                else -> framesPerTick * 4
            }
        )
        var nextDeadlineNs = System.nanoTime()
        var lastKbpsMs = System.currentTimeMillis()
        var bytesSinceKbps = 0L
        var lastWaveNs = 0L

        while (isAlive() && fo.sinkCount() > 0) {
            val jump = trackJumpIndex.getAndSet(-1)
            if (jump in queue.indices) currentIndex = jump
            val track = queue.getOrNull(currentIndex) ?: break

            val artPair = extractArtworkWebp(ctx, track.uriString)
            val artHash = artPair?.first.orEmpty()
            val artBytes = artPair?.second
            var currentPosMs = 0L
            val initialSnap = NowPlayingSnapshot(
                title = track.title,
                artist = track.artist,
                album = track.album,
                sourceLabel = "Bit-Perfect Player · ${track.formatTag}",
                durationMs = track.durationMs,
                positionMs = 0L,
                isPlaying = playing,
                artHash = artHash,
                artBitmap = artBytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
            )
            TelemetryStore.publishTxNowPlaying(initialSnap)
            onMetadataBroadcast?.invoke(initialSnap, artBytes)
            onStatusLine("${track.title} · ${track.formatTag}")

            var extractor: MediaExtractor? = null
            var codec: MediaCodec? = null
            try {
                extractor = MediaExtractor().apply { setDataSource(ctx, Uri.parse(track.uriString), null) }
                var audioTrackIdx = -1
                var trackFmt: MediaFormat? = null
                for (i in 0 until extractor.trackCount) {
                    val f = extractor.getTrackFormat(i)
                    if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                        audioTrackIdx = i
                        trackFmt = f
                        break
                    }
                }
                if (audioTrackIdx < 0 || trackFmt == null) {
                    if (!advanceAfterTrack()) break
                    continue
                }
                extractor.selectTrack(audioTrackIdx)
                val mime = trackFmt.getString(MediaFormat.KEY_MIME)!!
                var srcRate = if (trackFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) trackFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else track.sampleRateHz
                var srcCh = if (trackFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) trackFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 2) else track.channelCount
                var srcPcmEnc = if (Build.VERSION.SDK_INT >= 24 && trackFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                    trackFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                } else AudioFormat.ENCODING_PCM_16BIT

                val isRawPcm = mime == MediaFormat.MIMETYPE_AUDIO_RAW
                if (!isRawPcm) {
                    // Request high precision output when decoding compressed lossless (FLAC/ALAC) on Android 12+
                    if (wireEncoding != ENC_PCM_16 && Build.VERSION.SDK_INT >= 31) {
                        trackFmt.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_FLOAT)
                    }
                    codec = MediaCodec.createDecoderByType(mime).apply {
                        configure(trackFmt, null, null, 0)
                        start()
                    }
                }

                val info = MediaCodec.BufferInfo()
                var inputEof = false
                var outputEof = false
                var lastMetaSyncMs = 0L
                val rawBuf = ByteBuffer.allocate(65536)
                var leftoverFloats = FloatArray(0)
                var leftoverPos = 0

                while (isAlive() && fo.sinkCount() > 0 && trackJumpIndex.get() < 0 && !outputEof) {
                    val seekTarget = pendingSeekMs.getAndSet(-1L)
                    if (seekTarget >= 0L) {
                        extractor.seekTo(seekTarget * 1000L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                        codec?.flush()
                        inputEof = false
                        outputEof = false
                        leftoverFloats = FloatArray(0)
                        leftoverPos = 0
                        currentPosMs = seekTarget
                        val seekSnap = initialSnap.copy(positionMs = currentPosMs, isPlaying = playing)
                        TelemetryStore.publishTxNowPlaying(seekSnap)
                        onMetadataBroadcast?.invoke(seekSnap, null)
                    }

                    if (!playing || Bus.txPaused) {
                        val now = System.nanoTime()
                        if (now - nextDeadlineNs >= tickNs) {
                            nextDeadlineNs = now + tickNs
                            if (encoder != null) {
                                val zero16 = ByteArray(framesPerTick * 4)
                                encoder.encodePcm16(zero16, zero16.size, currentPosMs * 1000L) { pkt ->
                                    fo.broadcastAudio(pkt, pkt.size)
                                }
                            } else {
                                fo.broadcastAudio(silenceBytes, silenceBytes.size)
                            }
                            TelemetryStore.updateTx(level = 0f, kbps = 0, info = "Paused · ${track.title}")
                        } else {
                            Thread.sleep(5)
                        }
                        continue
                    }

                    // Decode more stereo floats when leftover is exhausted
                    while (leftoverPos >= leftoverFloats.size && !outputEof) {
                        if (isRawPcm) {
                            rawBuf.clear()
                            val read = extractor.readSampleData(rawBuf, 0)
                            if (read <= 0) {
                                outputEof = true
                                break
                            }
                            currentPosMs = (extractor.sampleTime / 1000L).coerceAtLeast(0L)
                            val chunk = ByteArray(read)
                            rawBuf.get(chunk)
                            extractor.advance()
                            val decoded = decodeBytesToStereoFloat(chunk, read, srcCh, srcPcmEnc)
                            leftoverFloats = AudioSamples.resampleStereo(decoded, srcRate, streamRate)
                            leftoverPos = 0
                        } else {
                            val dec = codec!!
                            if (!inputEof) {
                                val inIdx = dec.dequeueInputBuffer(2000)
                                if (inIdx >= 0) {
                                    val inBuf = dec.getInputBuffer(inIdx)!!
                                    inBuf.clear()
                                    val sampleSize = extractor.readSampleData(inBuf, 0)
                                    if (sampleSize < 0) {
                                        dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                        inputEof = true
                                    } else {
                                        dec.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                                        extractor.advance()
                                    }
                                }
                            }
                            val outIdx = dec.dequeueOutputBuffer(info, 4000)
                            when {
                                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                    val outFmt = dec.outputFormat
                                    if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) srcRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                                    if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) srcCh = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 2)
                                    if (Build.VERSION.SDK_INT >= 24 && outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                                        srcPcmEnc = outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                                    }
                                }
                                outIdx >= 0 -> {
                                    val outBuf = dec.getOutputBuffer(outIdx)
                                    if (outBuf != null && info.size > 0) {
                                        outBuf.position(info.offset)
                                        outBuf.limit(info.offset + info.size)
                                        val pcm = ByteArray(info.size)
                                        outBuf.get(pcm)
                                        currentPosMs = (info.presentationTimeUs / 1000L).coerceAtLeast(0L)
                                        val decoded = decodeBytesToStereoFloat(pcm, pcm.size, srcCh, srcPcmEnc)
                                        leftoverFloats = AudioSamples.resampleStereo(decoded, srcRate, streamRate)
                                        leftoverPos = 0
                                    }
                                    dec.releaseOutputBuffer(outIdx, false)
                                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                        outputEof = true
                                    }
                                }
                            }
                        }
                    }

                    if (leftoverPos >= leftoverFloats.size && outputEof) break

                    // Emit fixed 10 ms chunks synchronized to wall monotonic clock
                    while (leftoverPos < leftoverFloats.size && isAlive() && trackJumpIndex.get() < 0 && pendingSeekMs.get() < 0L) {
                        if (!playing || Bus.txPaused) break
                        val take = minOf(framesPerTick * 2, leftoverFloats.size - leftoverPos)
                        val chunkFloats = leftoverFloats.copyOfRange(leftoverPos, leftoverPos + take)
                        leftoverPos += take

                        val waitNs = nextDeadlineNs - System.nanoTime()
                        if (waitNs > 1_000_000L) {
                            Thread.sleep(minOf(waitNs / 1_000_000L, 12L))
                        }
                        val chunkDurationNs = ((take / 2).toLong() * 1_000_000_000L) / streamRate
                        nextDeadlineNs = maxOf(System.nanoTime(), nextDeadlineNs + chunkDurationNs)

                        val outLen: Int
                        if (encoder != null) {
                            val pcm16 = floatToPcm16Bytes(chunkFloats, take)
                            var sent = 0
                            encoder.encodePcm16(pcm16, pcm16.size, currentPosMs * 1000L) { pkt ->
                                fo.broadcastAudio(pkt, pkt.size)
                                sent += pkt.size
                            }
                            outLen = sent
                        } else {
                            val wireBytes = packFloatToWire(chunkFloats, take, wireEncoding)
                            fo.broadcastAudio(wireBytes, wireBytes.size)
                            outLen = wireBytes.size
                        }

                        bytesSinceKbps += outLen
                        val nowNs = System.nanoTime()
                        if (nowNs - lastWaveNs >= 45_000_000L) {
                            lastWaveNs = nowNs
                            val peak = AudioSamples.peakFloat(chunkFloats, take)
                            val wave = AudioSamples.waveformFloat(chunkFloats, take)
                            val curSnap = initialSnap.copy(positionMs = currentPosMs, isPlaying = true)
                            TelemetryStore.publishTxNowPlaying(curSnap)
                            TelemetryStore.updateTx(
                                level = peak,
                                kbps = TelemetryStore.txTelemetry.value.kbps,
                                info = "${track.formatTag} · Bit-Perfect Player",
                                waveform = wave
                            )
                        }

                        val nowMs = System.currentTimeMillis()
                        if (nowMs - lastKbpsMs >= 500L) {
                            val elapsed = (nowMs - lastKbpsMs).coerceAtLeast(1L)
                            val kbps = ((bytesSinceKbps * 8L) / elapsed).toInt()
                            bytesSinceKbps = 0L
                            lastKbpsMs = nowMs
                            TelemetryStore.updateTx(kbps = kbps)
                        }
                        if (nowMs - lastMetaSyncMs >= 1000L) {
                            lastMetaSyncMs = nowMs
                            val curSnap = initialSnap.copy(positionMs = currentPosMs, isPlaying = playing)
                            onMetadataBroadcast?.invoke(curSnap, null)
                        }
                    }
                }
            } catch (t: Throwable) {
                if (isAlive()) logCrash(ctx, t)
            } finally {
                try { codec?.stop() } catch (_: Throwable) {}
                try { codec?.release() } catch (_: Throwable) {}
                try { extractor?.release() } catch (_: Throwable) {}
            }

            if (!isAlive() || fo.sinkCount() == 0) break
            if (trackJumpIndex.get() >= 0) continue
            if (!advanceAfterTrack()) {
                playing = false
                val doneSnap = initialSnap.copy(positionMs = track.durationMs, isPlaying = false)
                TelemetryStore.publishTxNowPlaying(doneSnap)
                onMetadataBroadcast?.invoke(doneSnap, null)
                while (isAlive() && !playing && trackJumpIndex.get() < 0) {
                    val now = System.nanoTime()
                    if (now - nextDeadlineNs >= tickNs) {
                        nextDeadlineNs = now + tickNs
                        if (encoder != null) {
                            val zero16 = ByteArray(framesPerTick * 4)
                            encoder.encodePcm16(zero16, zero16.size, currentPosMs * 1000L) { pkt -> fo.broadcastAudio(pkt, pkt.size) }
                        } else {
                            fo.broadcastAudio(silenceBytes, silenceBytes.size)
                        }
                    } else Thread.sleep(10)
                }
            }
        }
    }

    private fun advanceAfterTrack(): Boolean {
        if (queue.isEmpty()) return false
        if (repeatMode == RepeatMode.One) return true
        return if (shuffle && queue.size > 1) {
            var r = Random.nextInt(queue.size)
            if (r == currentIndex) r = (r + 1) % queue.size
            currentIndex = r
            true
        } else if (currentIndex + 1 < queue.size) {
            currentIndex++
            true
        } else if (repeatMode == RepeatMode.All) {
            currentIndex = 0
            true
        } else {
            false
        }
    }

    private fun decodeBytesToStereoFloat(bytes: ByteArray, len: Int, ch: Int, pcmEnc: Int): FloatArray = when (pcmEnc) {
        AudioFormat.ENCODING_PCM_FLOAT -> AudioSamples.pcmFloatBytesToFloatStereo(bytes, len, ch)
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> AudioSamples.pcm24ToFloatStereo(bytes, len, ch)
        AudioFormat.ENCODING_PCM_32BIT -> {
            val samples = len / 4
            val bb = ByteBuffer.wrap(bytes, 0, samples * 4).order(ByteOrder.LITTLE_ENDIAN)
            if (ch == 1) {
                FloatArray(samples * 2).also { out ->
                    var fi = 0
                    repeat(samples) {
                        val s = (bb.int.toFloat() / 2147483648f).coerceIn(-1f, 1f)
                        out[fi] = s; out[fi + 1] = s; fi += 2
                    }
                }
            } else {
                FloatArray(samples) { (bb.int.toFloat() / 2147483648f).coerceIn(-1f, 1f) }
            }
        }
        else -> AudioSamples.pcm16ToFloatStereo(bytes, len, ch)
    }

    private fun floatToPcm16Bytes(floats: FloatArray, count: Int): ByteArray {
        val out = ByteArray(count * 2)
        var bi = 0
        for (i in 0 until count) {
            val s = (floats[i].coerceIn(-1f, 0.999999f) * 32767f).toInt().toShort()
            out[bi] = (s.toInt() and 0xFF).toByte()
            out[bi + 1] = ((s.toInt() shr 8) and 0xFF).toByte()
            bi += 2
        }
        return out
    }

    private fun packFloatToWire(floats: FloatArray, count: Int, wireEncoding: Int): ByteArray = when (wireEncoding) {
        ENC_PCM_FLOAT -> ByteArray(count * 4).also { AudioSamples.floatArrayToLeBytes(floats, count, it) }
        ENC_PCM_24 -> ByteArray(count * 3).also { AudioSamples.floatToPcm24Packed(floats, count, it) }
        else -> floatToPcm16Bytes(floats, count)
    }
}
