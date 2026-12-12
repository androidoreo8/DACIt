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
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.pow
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
    val formatTag: String,
    val trackGainDb: Float? = null,
    val trackPeak: Float? = null
)

object LocalPlayerEngine {
    class RateSwitchRequiredException(val targetRate: Int, val targetDepth: Int) :
        RuntimeException("Stream rate switch required: $targetRate Hz / $targetDepth-bit")

    val queue = mutableStateListOf<LocalTrack>()
    var currentIndex by mutableIntStateOf(0)
    var playing by mutableStateOf(false)
    var repeatMode by mutableStateOf(RepeatMode.Off)
    var shuffle by mutableStateOf(false)
    var loadingFiles by mutableStateOf(false)
    var fixedFallbackActive by mutableStateOf(false)

    private val trackJumpIndex = AtomicInteger(-1)
    private val pendingSeekMs = AtomicLong(-1L)
    private val plannedNextIdx = AtomicInteger(-1)
    @Volatile private var initialized = false
    @Volatile var onMetadataBroadcast: ((NowPlayingSnapshot, ByteArray?) -> Unit)? = null

    fun init(ctx: Context, onRestored: (() -> Unit)? = null) {
        if (initialized) {
            onRestored?.invoke()
            return
        }
        initialized = true
        val (uris, rep, shuf) = Prefs.loadPlayerQueue(ctx)
        repeatMode = rep
        shuffle = shuf
        if (uris.isNotEmpty()) {
            thread(name = "player-restore", isDaemon = true) {
                loadingFiles = true
                val loaded = uris.mapNotNull { u -> inspectTrack(ctx, Uri.parse(u)) }
                Handler(Looper.getMainLooper()).post {
                    loadingFiles = false
                    if (loaded.isNotEmpty()) {
                        queue.clear()
                        queue.addAll(loaded)
                        if (currentIndex !in queue.indices) currentIndex = 0
                    }
                    onRestored?.invoke()
                }
            }
        } else {
            onRestored?.invoke()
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

        val (rgGainDb, rgPeak) = parseReplayGainTags(ctx, uri)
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
            formatTag = "$mimeTag · ${formatRateKHz(sampleRate)} / ${bitDepth}-bit",
            trackGainDb = rgGainDb,
            trackPeak = rgPeak
        )
    }

    private fun parseReplayGainTags(ctx: Context, uri: Uri): Pair<Float?, Float?> {
        return try {
            ctx.contentResolver.openInputStream(uri)?.use { stream ->
                val head = ByteArray(4)
                if (readFully(stream, head, 4) < 4) return null to null
                if (head[0] == 'f'.code.toByte() && head[1] == 'L'.code.toByte() &&
                    head[2] == 'a'.code.toByte() && head[3] == 'C'.code.toByte()
                ) {
                    return parseFlacReplayGain(stream)
                }
                val rest = ByteArray(131_072)
                val n = stream.read(rest, 0, rest.size).coerceAtLeast(0)
                val combined = ByteArray(4 + n)
                System.arraycopy(head, 0, combined, 0, 4)
                if (n > 0) System.arraycopy(rest, 0, combined, 4, n)
                scanReplayGainAscii(combined, combined.size)
            } ?: (null to null)
        } catch (_: Throwable) {
            null to null
        }
    }

    private fun parseFlacReplayGain(stream: InputStream): Pair<Float?, Float?> {
        var gainDb: Float? = null
        var peak: Float? = null
        val hdr = ByteArray(4)
        var blocks = 0
        while (blocks < 32) {
            blocks++
            if (readFully(stream, hdr, 4) < 4) break
            val headerByte = hdr[0].toInt() and 0xFF
            val isLast = (headerByte and 0x80) != 0
            val blockType = headerByte and 0x7F
            val len = ((hdr[1].toInt() and 0xFF) shl 16) or
                ((hdr[2].toInt() and 0xFF) shl 8) or
                (hdr[3].toInt() and 0xFF)
            if (len < 0 || len > 16_000_000) break
            if (blockType == 4 && len in 8..262_144) {
                val block = ByteArray(len)
                if (readFully(stream, block, len) == len) {
                    val parsed = parseVorbisCommentReplayGain(block)
                    if (parsed.first != null) gainDb = parsed.first
                    if (parsed.second != null) peak = parsed.second
                }
                break
            } else {
                skipFully(stream, len.toLong())
            }
            if (isLast) break
        }
        return gainDb to peak
    }

    private fun parseVorbisCommentReplayGain(block: ByteArray): Pair<Float?, Float?> {
        if (block.size < 8) return null to null
        val bb = ByteBuffer.wrap(block).order(ByteOrder.LITTLE_ENDIAN)
        val vendorLen = bb.int
        if (vendorLen < 0 || 4 + vendorLen + 4 > block.size) return scanReplayGainAscii(block, block.size)
        bb.position(4 + vendorLen)
        val count = bb.int.coerceIn(0, 1024)
        var gainDb: Float? = null
        var peak: Float? = null
        repeat(count) {
            if (bb.remaining() < 4) return gainDb to peak
            val cLen = bb.int
            if (cLen <= 0 || cLen > bb.remaining()) return gainDb to peak
            val strBytes = ByteArray(cLen)
            bb.get(strBytes)
            val entry = String(strBytes, Charsets.UTF_8)
            val eq = entry.indexOf('=')
            if (eq > 0) {
                val key = entry.substring(0, eq).trim().uppercase(Locale.US)
                val value = entry.substring(eq + 1).trim()
                if (key == "REPLAYGAIN_TRACK_GAIN") {
                    parseGainDbValue(value)?.let { gainDb = it }
                } else if (key == "REPLAYGAIN_TRACK_PEAK") {
                    value.toFloatOrNull()?.takeIf { it > 0f && it <= 4f }?.let { peak = it }
                }
            }
        }
        return gainDb to peak
    }

    private fun scanReplayGainAscii(bytes: ByteArray, len: Int): Pair<Float?, Float?> {
        val text = String(bytes, 0, len.coerceAtMost(bytes.size), Charsets.ISO_8859_1)
        val gainRegex = Regex("""REPLAYGAIN_TRACK_GAIN[\u0000=:\s]+([+\-]?\d+(?:\.\d+)?)\s*(?:dB)?""", RegexOption.IGNORE_CASE)
        val peakRegex = Regex("""REPLAYGAIN_TRACK_PEAK[\u0000=:\s]+(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
        val g = gainRegex.find(text)?.groupValues?.getOrNull(1)?.toFloatOrNull()?.coerceIn(-24f, 24f)
        val p = peakRegex.find(text)?.groupValues?.getOrNull(1)?.toFloatOrNull()?.takeIf { it > 0f && it <= 4f }
        return g to p
    }

    private fun parseGainDbValue(raw: String): Float? {
        val cleaned = raw.replace("dB", "", ignoreCase = true).replace("+", "").trim()
        return cleaned.toFloatOrNull()?.coerceIn(-24f, 24f)
    }

    private fun readFully(stream: InputStream, buf: ByteArray, len: Int): Int {
        var total = 0
        while (total < len) {
            val r = stream.read(buf, total, len - total)
            if (r <= 0) break
            total += r
        }
        return total
    }

    private fun skipFully(stream: InputStream, bytes: Long) {
        var rem = bytes
        val scratch = ByteArray(4096)
        while (rem > 0) {
            val step = minOf(rem, scratch.size.toLong()).toInt()
            val r = stream.read(scratch, 0, step)
            if (r <= 0) break
            rem -= r
        }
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
        plannedNextIdx.set(-1)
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
        plannedNextIdx.set(-1)
        queue.clear()
        currentIndex = 0
        playing = false
        TelemetryStore.publishTxNowPlaying(NowPlayingSnapshot())
        saveQueueState(ctx)
    }

    fun selectTrack(index: Int) {
        if (index !in queue.indices) return
        plannedNextIdx.set(-1)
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
        plannedNextIdx.set(-1)
        shuffle = !shuffle
        saveQueueState(ctx)
    }

    fun cycleRepeat(ctx: Context) {
        plannedNextIdx.set(-1)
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
        val codec = if (Bus.transport == Transport.BLUETOOTH) CodecMode.OPUS else CodecMode.PCM
        if (!Bus.localPlayerAutoRate || fixedFallbackActive || codec != CodecMode.PCM) {
            return Triple(Bus.sampleRate, Bus.bitDepth, codec)
        }
        val rate = t.sampleRateHz.coerceIn(16000, 192000)
        val depth = when (t.bitDepth) {
            24, 32 -> t.bitDepth
            else -> 16
        }
        return Triple(rate, depth, codec)
    }

    private class PreparedDecoder(
        val track: LocalTrack,
        val extractor: MediaExtractor,
        val codec: MediaCodec?,
        val isRawPcm: Boolean,
        var srcRate: Int,
        var srcCh: Int,
        var srcPcmEnc: Int,
        var inputEof: Boolean,
        var outputEof: Boolean,
        var leftoverFloats: FloatArray,
        var leftoverPos: Int,
        var initialPosMs: Long,
        val artPair: Pair<String, ByteArray>?
    ) {
        fun release() {
            try { codec?.stop() } catch (_: Throwable) {}
            try { codec?.release() } catch (_: Throwable) {}
            try { extractor.release() } catch (_: Throwable) {}
        }
    }

    private fun openPreparedDecoder(
        ctx: Context,
        track: LocalTrack,
        wireEncoding: Int,
        streamRate: Int
    ): PreparedDecoder? {
        var extractor: MediaExtractor? = null
        var codec: MediaCodec? = null
        return try {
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
                extractor.release()
                return null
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
                if (wireEncoding != ENC_PCM_16 && Build.VERSION.SDK_INT >= 31) {
                    trackFmt.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_FLOAT)
                }
                codec = MediaCodec.createDecoderByType(mime).apply {
                    configure(trackFmt, null, null, 0)
                    start()
                }
            }

            val artPair = extractArtworkWebp(ctx, track.uriString)
            var inputEof = false
            var outputEof = false
            var initialFloats = FloatArray(0)
            var initialPosMs = 0L
            val info = MediaCodec.BufferInfo()
            val rawBuf = ByteBuffer.allocate(65536)
            var attempts = 0
            while (initialFloats.isEmpty() && !outputEof && attempts < 24) {
                attempts++
                if (isRawPcm) {
                    rawBuf.clear()
                    val read = extractor.readSampleData(rawBuf, 0)
                    if (read <= 0) {
                        outputEof = true
                        break
                    }
                    initialPosMs = (extractor.sampleTime / 1000L).coerceAtLeast(0L)
                    val chunk = ByteArray(read)
                    rawBuf.get(chunk)
                    extractor.advance()
                    val decoded = decodeBytesToStereoFloat(chunk, read, srcCh, srcPcmEnc)
                    initialFloats = AudioSamples.resampleStereo(decoded, srcRate, streamRate)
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
                                initialPosMs = (info.presentationTimeUs / 1000L).coerceAtLeast(0L)
                                val decoded = decodeBytesToStereoFloat(pcm, pcm.size, srcCh, srcPcmEnc)
                                initialFloats = AudioSamples.resampleStereo(decoded, srcRate, streamRate)
                            }
                            dec.releaseOutputBuffer(outIdx, false)
                            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                outputEof = true
                            }
                        }
                    }
                }
            }

            PreparedDecoder(
                track = track,
                extractor = extractor,
                codec = codec,
                isRawPcm = isRawPcm,
                srcRate = srcRate,
                srcCh = srcCh,
                srcPcmEnc = srcPcmEnc,
                inputEof = inputEof,
                outputEof = outputEof,
                leftoverFloats = initialFloats,
                leftoverPos = 0,
                initialPosMs = initialPosMs,
                artPair = artPair
            )
        } catch (_: Throwable) {
            try { codec?.stop() } catch (_: Throwable) {}
            try { codec?.release() } catch (_: Throwable) {}
            try { extractor?.release() } catch (_: Throwable) {}
            null
        }
    }

    /**
     * Streams the active queue as raw decoded PCM stereo chunks normalized to [streamRate] and [wireEncoding].
     * Uses MediaExtractor + MediaCodec directly without AudioPlaybackCapture or MediaProjection,
     * pre-buffering matching-format next tracks for gapless transitions.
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

        val streamDepth = when (wireEncoding) {
            ENC_PCM_FLOAT -> 32
            ENC_PCM_24 -> 24
            else -> 16
        }

        val rgCoeff = (1.0 - Math.exp(-1.0 / (0.020 * streamRate.coerceAtLeast(8000)))).toFloat()
        var curRgMultiplier = 1f
        var rgInitialized = false

        val preopenLock = Any()
        var preopenedNext: PreparedDecoder? = null
        val preopening = AtomicBoolean(false)

        fun computeRgState(t: LocalTrack): Triple<Boolean, Float, Float> {
            val enabled = Bus.localPlayerReplayGain && t.trackGainDb != null
            val rawDb = if (enabled) (t.trackGainDb!! + Bus.localPlayerReplayGainPreampDb) else 0f
            var target = if (enabled && abs(rawDb) > 0.05f) {
                10.0.pow(rawDb / 20.0).toFloat()
            } else {
                1f
            }
            val peak = t.trackPeak
            if (enabled && peak != null && peak > 0f && target * peak > 0.99f) {
                target = 0.99f / peak
            }
            return Triple(enabled, rawDb, target)
        }

        try {
            while (isAlive() && fo.sinkCount() > 0) {
                val jump = trackJumpIndex.getAndSet(-1)
                if (jump in queue.indices) currentIndex = jump
                val track = queue.getOrNull(currentIndex) ?: break

                if (Bus.localPlayerAutoRate && !fixedFallbackActive &&
                    encoder == null && Bus.transport != Transport.BLUETOOTH
                ) {
                    val wantRate = track.sampleRateHz.coerceIn(16000, 192000)
                    val wantDepth = when (track.bitDepth) {
                        24, 32 -> track.bitDepth
                        else -> 16
                    }
                    if (wantRate != streamRate || wantDepth != streamDepth) {
                        throw RateSwitchRequiredException(wantRate, wantDepth)
                    }
                }

                plannedNextIdx.set(computeNextIndex())
                Bus.localPlayerTrackGainDb = track.trackGainDb

                var candidatePre = synchronized(preopenLock) {
                    preopenedNext.also { preopenedNext = null }
                }
                if (candidatePre != null && candidatePre.track.uriString != track.uriString) {
                    candidatePre.release()
                    candidatePre = null
                }

                var extractor: MediaExtractor? = candidatePre?.extractor
                var codec: MediaCodec? = candidatePre?.codec
                var preopenTriggered = false
                try {
                    val isRawPcm: Boolean
                    var srcRate: Int
                    var srcCh: Int
                    var srcPcmEnc: Int
                    var inputEof: Boolean
                    var outputEof: Boolean
                    var leftoverFloats: FloatArray
                    var leftoverPos: Int
                    var currentPosMs: Long
                    val artPair: Pair<String, ByteArray>?

                    if (candidatePre != null) {
                        isRawPcm = candidatePre.isRawPcm
                        srcRate = candidatePre.srcRate
                        srcCh = candidatePre.srcCh
                        srcPcmEnc = candidatePre.srcPcmEnc
                        inputEof = candidatePre.inputEof
                        outputEof = candidatePre.outputEof
                        leftoverFloats = candidatePre.leftoverFloats
                        leftoverPos = candidatePre.leftoverPos
                        currentPosMs = candidatePre.initialPosMs
                        artPair = candidatePre.artPair
                        candidatePre = null
                    } else {
                        artPair = extractArtworkWebp(ctx, track.uriString)
                        currentPosMs = 0L
                        val openedExtractor = MediaExtractor().apply { setDataSource(ctx, Uri.parse(track.uriString), null) }
                        extractor = openedExtractor
                        var audioTrackIdx = -1
                        var trackFmt: MediaFormat? = null
                        for (i in 0 until openedExtractor.trackCount) {
                            val f = openedExtractor.getTrackFormat(i)
                            if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                                audioTrackIdx = i
                                trackFmt = f
                                break
                            }
                        }
                        if (audioTrackIdx < 0 || trackFmt == null) {
                            val nxtIdx = plannedNextIdx.getAndSet(-1)
                            if (!advanceAfterTrack(nxtIdx)) break
                            continue
                        }
                        openedExtractor.selectTrack(audioTrackIdx)
                        val mime = trackFmt.getString(MediaFormat.KEY_MIME)!!
                        srcRate = if (trackFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) trackFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else track.sampleRateHz
                        srcCh = if (trackFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) trackFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 2) else track.channelCount
                        srcPcmEnc = if (Build.VERSION.SDK_INT >= 24 && trackFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            trackFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        } else AudioFormat.ENCODING_PCM_16BIT

                        isRawPcm = mime == MediaFormat.MIMETYPE_AUDIO_RAW
                        if (!isRawPcm) {
                            if (wireEncoding != ENC_PCM_16 && Build.VERSION.SDK_INT >= 31) {
                                trackFmt.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_FLOAT)
                            }
                            codec = MediaCodec.createDecoderByType(mime).apply {
                                configure(trackFmt, null, null, 0)
                                start()
                            }
                        }
                        inputEof = false
                        outputEof = false
                        leftoverFloats = FloatArray(0)
                        leftoverPos = 0
                    }

                    val artHash = artPair?.first.orEmpty()
                    val artBytes = artPair?.second
                    val initialSnap = NowPlayingSnapshot(
                        title = track.title,
                        artist = track.artist,
                        album = track.album,
                        sourceLabel = "Local Player · ${track.formatTag}",
                        durationMs = track.durationMs,
                        positionMs = currentPosMs,
                        isPlaying = playing,
                        artHash = artHash,
                        artBitmap = artBytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                    )
                    TelemetryStore.publishTxNowPlaying(initialSnap)
                    onMetadataBroadcast?.invoke(initialSnap, artBytes)
                    onStatusLine("${track.title} · ${track.formatTag}")

                    val trackResampled = srcRate != streamRate
                    val depthDownconverted = track.bitDepth > streamDepth && encoder == null
                    var lastBroadcastRgActive: Boolean? = null
                    var lastBroadcastRgDb = 0f
                    var txTier = BitPerfectTier.BIT_PERFECT_HAL
                    var txReason = ""

                    fun syncTxSignalPathIfChanged(rgEnabled: Boolean, rawRgDb: Float) {
                        val rgActive = rgEnabled && abs(rawRgDb) > 0.05f
                        if (lastBroadcastRgActive == rgActive && (!rgActive || abs(rawRgDb - lastBroadcastRgDb) < 0.05f)) {
                            return
                        }
                        lastBroadcastRgActive = rgActive
                        lastBroadcastRgDb = rawRgDb
                        val bitPerfectTx = encoder == null && !trackResampled && !depthDownconverted && !rgActive && !fixedFallbackActive
                        txTier = if (bitPerfectTx) BitPerfectTier.BIT_PERFECT_HAL else BitPerfectTier.NON_BIT_PERFECT
                        txReason = when {
                            encoder != null -> "Compressed wireless codec active"
                            fixedFallbackActive -> "Fixed fallback stream @ ${formatRateKHz(streamRate)} / ${streamDepth}-bit"
                            trackResampled -> "Resampled ${formatRateKHz(srcRate)} -> ${formatRateKHz(streamRate)}"
                            rgActive -> "ReplayGain ${"%+.1f".format(Locale.US, rawRgDb)} dB applied"
                            depthDownconverted -> "Truncated ${track.bitDepth}-bit -> ${streamDepth}-bit"
                            else -> "Native ${formatRateKHz(streamRate)} / ${streamDepth}-bit PCM"
                        }
                        val sigPath = SignalPathPayload(
                            bitPerfectTx = bitPerfectTx,
                            sourceKind = "LocalPlayer",
                            rateHz = streamRate,
                            bitDepth = streamDepth,
                            reason = txReason
                        )
                        fo.broadcastSignalPath(sigPath)
                        TelemetryStore.updateTx(
                            info = "${track.formatTag} · Local Player",
                            bitPerfectTier = txTier,
                            bitPerfectReason = txReason
                        )
                    }

                    val initialRg = computeRgState(track)
                    if (!rgInitialized) {
                        curRgMultiplier = initialRg.third
                        rgInitialized = true
                    }
                    syncTxSignalPathIfChanged(initialRg.first, initialRg.second)

                    val info = MediaCodec.BufferInfo()
                    var lastMetaSyncMs = 0L
                    val rawBuf = ByteBuffer.allocate(65536)

                    while (isAlive() && fo.sinkCount() > 0 && trackJumpIndex.get() < 0 && !outputEof) {
                        val seekTarget = pendingSeekMs.getAndSet(-1L)
                        if (seekTarget >= 0L) {
                            extractor?.seekTo(seekTarget * 1000L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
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

                        // Trigger gapless pre-buffering near end of current track if next track matches format
                        val nearEnd = inputEof || (track.durationMs > 0L && track.durationMs - currentPosMs in 1..3000L)
                        if (nearEnd && !preopenTriggered && !preopening.get()) {
                            preopenTriggered = true
                            val nxtIdx = plannedNextIdx.get()
                            val nxtTrack = queue.getOrNull(nxtIdx)
                            if (nxtTrack != null) {
                                val nxtRate = nxtTrack.sampleRateHz.coerceIn(16000, 192000)
                                val nxtDepth = when (nxtTrack.bitDepth) { 24, 32 -> nxtTrack.bitDepth else -> 16 }
                                val rateMatches = !Bus.localPlayerAutoRate || fixedFallbackActive ||
                                    encoder != null || Bus.transport == Transport.BLUETOOTH ||
                                    (nxtRate == streamRate && nxtDepth == streamDepth)
                                if (rateMatches && preopening.compareAndSet(false, true)) {
                                    thread(name = "player-prebuffer", isDaemon = true) {
                                        try {
                                            val prep = openPreparedDecoder(ctx, nxtTrack, wireEncoding, streamRate)
                                            if (prep != null) {
                                                synchronized(preopenLock) {
                                                    if (isAlive() && trackJumpIndex.get() < 0 && plannedNextIdx.get() == nxtIdx) {
                                                        preopenedNext?.release()
                                                        preopenedNext = prep
                                                    } else {
                                                        prep.release()
                                                    }
                                                }
                                            }
                                        } finally {
                                            preopening.set(false)
                                        }
                                    }
                                }
                            }
                        }

                        // Decode more stereo floats when leftover is exhausted
                        while (leftoverPos >= leftoverFloats.size && !outputEof) {
                            if (isRawPcm) {
                                val ex = extractor!!
                                rawBuf.clear()
                                val read = ex.readSampleData(rawBuf, 0)
                                if (read <= 0) {
                                    outputEof = true
                                    break
                                }
                                currentPosMs = (ex.sampleTime / 1000L).coerceAtLeast(0L)
                                val chunk = ByteArray(read)
                                rawBuf.get(chunk)
                                ex.advance()
                                val decoded = decodeBytesToStereoFloat(chunk, read, srcCh, srcPcmEnc)
                                leftoverFloats = AudioSamples.resampleStereo(decoded, srcRate, streamRate)
                                leftoverPos = 0
                            } else {
                                val ex = extractor!!
                                val dec = codec!!
                                if (!inputEof) {
                                    val inIdx = dec.dequeueInputBuffer(2000)
                                    if (inIdx >= 0) {
                                        val inBuf = dec.getInputBuffer(inIdx)!!
                                        inBuf.clear()
                                        val sampleSize = ex.readSampleData(inBuf, 0)
                                        if (sampleSize < 0) {
                                            dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                            inputEof = true
                                        } else {
                                            dec.queueInputBuffer(inIdx, 0, sampleSize, ex.sampleTime, 0)
                                            ex.advance()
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

                            val (rgEnabledNow, rawRgDbNow, targetRgNow) = computeRgState(track)
                            syncTxSignalPathIfChanged(rgEnabledNow, rawRgDbNow)

                            if (abs(curRgMultiplier - targetRgNow) > 0.0004f || abs(curRgMultiplier - 1f) > 0.001f) {
                                var fi = 0
                                while (fi + 1 < take) {
                                    curRgMultiplier += rgCoeff * (targetRgNow - curRgMultiplier)
                                    chunkFloats[fi] = (chunkFloats[fi] * curRgMultiplier).coerceIn(-1f, 0.999999f)
                                    chunkFloats[fi + 1] = (chunkFloats[fi + 1] * curRgMultiplier).coerceIn(-1f, 0.999999f)
                                    fi += 2
                                }
                            } else {
                                curRgMultiplier = targetRgNow
                            }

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
                                val peakLevel = AudioSamples.peakFloat(chunkFloats, take)
                                val wave = AudioSamples.waveformFloat(chunkFloats, take)
                                val curSnap = initialSnap.copy(positionMs = currentPosMs, isPlaying = true)
                                TelemetryStore.publishTxNowPlaying(curSnap)
                                TelemetryStore.updateTx(
                                    level = peakLevel,
                                    kbps = TelemetryStore.txTelemetry.value.kbps,
                                    info = "${track.formatTag} · Local Player",
                                    waveform = wave,
                                    bitPerfectTier = txTier,
                                    bitPerfectReason = txReason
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
                if (trackJumpIndex.get() >= 0) {
                    synchronized(preopenLock) {
                        preopenedNext?.release()
                        preopenedNext = null
                    }
                    continue
                }
                val nextIdx = plannedNextIdx.getAndSet(-1)
                if (!advanceAfterTrack(nextIdx)) {
                    synchronized(preopenLock) {
                        preopenedNext?.release()
                        preopenedNext = null
                    }
                    playing = false
                    val doneSnap = initialSnapOrEmpty(track).copy(positionMs = track.durationMs, isPlaying = false)
                    TelemetryStore.publishTxNowPlaying(doneSnap)
                    onMetadataBroadcast?.invoke(doneSnap, null)
                    while (isAlive() && !playing && trackJumpIndex.get() < 0) {
                        val now = System.nanoTime()
                        if (now - nextDeadlineNs >= tickNs) {
                            nextDeadlineNs = now + tickNs
                            if (encoder != null) {
                                val zero16 = ByteArray(framesPerTick * 4)
                                encoder.encodePcm16(zero16, zero16.size, 0L) { pkt -> fo.broadcastAudio(pkt, pkt.size) }
                            } else {
                                fo.broadcastAudio(silenceBytes, silenceBytes.size)
                            }
                        } else Thread.sleep(10)
                    }
                }
            }
        } finally {
            synchronized(preopenLock) {
                preopenedNext?.release()
                preopenedNext = null
            }
        }
    }

    private fun initialSnapOrEmpty(track: LocalTrack): NowPlayingSnapshot {
        val cur = TelemetryStore.txNowPlaying.value
        return if (cur.isActive && cur.title == track.title) cur
        else NowPlayingSnapshot(
            title = track.title,
            artist = track.artist,
            album = track.album,
            sourceLabel = "Local Player · ${track.formatTag}",
            durationMs = track.durationMs,
            positionMs = track.durationMs,
            isPlaying = false
        )
    }

    private fun computeNextIndex(): Int {
        if (queue.isEmpty()) return -1
        if (repeatMode == RepeatMode.One) return currentIndex
        return if (shuffle && queue.size > 1) {
            var r = Random.nextInt(queue.size)
            if (r == currentIndex) r = (r + 1) % queue.size
            r
        } else if (currentIndex + 1 < queue.size) {
            currentIndex + 1
        } else if (repeatMode == RepeatMode.All) {
            0
        } else {
            -1
        }
    }

    private fun advanceAfterTrack(precomputedIdx: Int = -1): Boolean {
        if (queue.isEmpty()) return false
        if (repeatMode == RepeatMode.One) return true
        if (precomputedIdx in queue.indices) {
            currentIndex = precomputedIdx
            return true
        }
        val next = computeNextIndex()
        if (next in queue.indices) {
            currentIndex = next
            return true
        }
        return false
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
