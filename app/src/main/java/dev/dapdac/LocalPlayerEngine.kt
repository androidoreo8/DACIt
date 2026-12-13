package dev.dapdac

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioMixerAttributes
import android.media.AudioTrack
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
import java.io.FileInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.math.abs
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
    val trackPeak: Float? = null,
    val albumArtist: String = "",
    val trackNumber: Int = 0,
    val discNumber: Int = 1,
    val albumGainDb: Float? = null,
    val albumPeak: Float? = null,
    val isDsd: Boolean = false,
    val dsdRateHz: Int = 0,
    val folderName: String = "",
    val folderUri: String = ""
)

object LocalPlayerEngine {
    class RateSwitchRequiredException(val targetRate: Int, val targetDepth: Int, val wireEncoding: Int = ENC_PCM_16) :
        RuntimeException("Stream rate switch required: $targetRate Hz / $targetDepth-bit / enc=$wireEncoding")

    val queue = mutableStateListOf<LocalTrack>()
    var currentIndex by mutableIntStateOf(0)
    var playing by mutableStateOf(false)
    var repeatMode by mutableStateOf(RepeatMode.Off)
    var shuffle by mutableStateOf(false)
    var loadingFiles by mutableStateOf(false)
    var fixedFallbackActive by mutableStateOf(false)
    var standaloneActive by mutableStateOf(false)

    private val trackJumpIndex = AtomicInteger(-1)
    private val pendingSeekMs = AtomicLong(-1L)
    private val plannedNextIdx = AtomicInteger(-1)
    private val standaloneStopFlag = AtomicBoolean(false)
    @Volatile private var standaloneThread: Thread? = null
    @Volatile private var initialized = false
    @Volatile var onMetadataBroadcast: ((NowPlayingSnapshot, ByteArray?) -> Unit)? = null
    @Volatile var onPlaybackStateRefresh: ((Context) -> Unit)? = null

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

    fun isSupportedAudioFile(name: String, mime: String): Boolean {
        val lower = name.lowercase(Locale.US)
        if (lower.endsWith(".wv") || mime.contains("wavpack", ignoreCase = true)) return false
        if (mime.startsWith("audio/")) return true
        return lower.endsWith(".flac") || lower.endsWith(".wav") || lower.endsWith(".aiff") ||
            lower.endsWith(".aif") || lower.endsWith(".m4a") || lower.endsWith(".alac") ||
            lower.endsWith(".opus") || lower.endsWith(".ogg") || lower.endsWith(".mp3") ||
            lower.endsWith(".dsf") || lower.endsWith(".dff")
    }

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

    fun enqueueTracks(
        ctx: Context,
        tracks: List<LocalTrack>,
        playNow: Boolean = false,
        replaceQueue: Boolean = false
    ) {
        if (tracks.isEmpty()) return
        val wasEmpty = queue.isEmpty()
        var firstAddedIndex = -1
        if (replaceQueue) {
            queue.clear()
            queue.addAll(tracks)
            currentIndex = 0
            firstAddedIndex = 0
        } else {
            for (t in tracks) {
                val existingIdx = queue.indexOfFirst { it.uriString == t.uriString }
                if (existingIdx >= 0) {
                    if (firstAddedIndex < 0) firstAddedIndex = existingIdx
                } else {
                    queue.add(t)
                    if (firstAddedIndex < 0) firstAddedIndex = queue.lastIndex
                }
            }
            if (wasEmpty && queue.isNotEmpty()) currentIndex = 0
        }
        saveQueueState(ctx)
        if (playNow && firstAddedIndex in queue.indices) {
            selectTrack(firstAddedIndex)
            if (Bus.localOutputTarget == LocalOutputTarget.ThisDevice && !standaloneActive && !Bus.txOn) {
                startStandalonePlayback(ctx)
            }
        }
    }

    fun moveQueueItem(ctx: Context, fromIndex: Int, toIndex: Int) {
        if (fromIndex !in queue.indices || toIndex !in queue.indices || fromIndex == toIndex) return
        plannedNextIdx.set(-1)
        val item = queue.removeAt(fromIndex)
        queue.add(toIndex, item)
        currentIndex = when {
            currentIndex == fromIndex -> toIndex
            fromIndex < currentIndex && toIndex >= currentIndex -> currentIndex - 1
            fromIndex > currentIndex && toIndex <= currentIndex -> currentIndex + 1
            else -> currentIndex
        }
        saveQueueState(ctx)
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
            } else if (isSupportedAudioFile(cname, cmime)) {
                out.add(DocumentsContract.buildDocumentUriUsingTree(treeUri, cid))
            }
        }
    }

    private fun tryReadDsdInfo(ctx: Context, uri: Uri): DsdStreamInfo? {
        return try {
            ctx.contentResolver.openInputStream(uri)?.use { s ->
                val head = ByteArray(65536)
                var total = 0
                while (total < head.size) {
                    val r = s.read(head, total, head.size - total)
                    if (r <= 0) break
                    total += r
                }
                if (total < 48) return null
                val slice = if (total == head.size) head else head.copyOf(total)
                DsdContainerParser.parseHeader(slice)
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun inspectTrack(
        ctx: Context,
        uri: Uri,
        folderName: String = "",
        folderUri: String = ""
    ): LocalTrack? {
        val displayName = queryDisplayName(ctx, uri) ?: "Track"
        if (displayName.lowercase(Locale.US).endsWith(".wv")) return null
        var title = displayName
        var artist = ""
        var album = ""
        var mmrAlbumArtist = ""
        var mmrTrackNum = 0
        var mmrDiscNum = 1
        var durationMs = 0L
        var sampleRate = 48000
        var channels = 2
        var bitDepth = 16
        var mimeTag = "PCM"

        val dsdInfo = tryReadDsdInfo(ctx, uri)
        if (dsdInfo != null) {
            if (dsdInfo.isCompressedDst) return null
            val mmr = MediaMetadataRetriever()
            try {
                mmr.setDataSource(ctx, uri)
                mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() }?.let { title = it }
                artist = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST).orEmpty()
                album = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM).orEmpty()
                mmrAlbumArtist = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST).orEmpty()
                mmrTrackNum = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER)
                    ?.substringBefore('/')?.trim()?.toIntOrNull() ?: 0
                mmrDiscNum = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DISC_NUMBER)
                    ?.substringBefore('/')?.trim()?.toIntOrNull() ?: 1
            } catch (_: Throwable) {
            } finally {
                runCatching { mmr.release() }
            }
            val tags = TagAndReplayGainParser.readTagsFromUri(ctx, uri, dsdInfo)
            val cleanTitle = title.substringBeforeLast('.').ifBlank { title }
            return LocalTrack(
                uriString = uri.toString(),
                title = cleanTitle,
                artist = artist,
                album = album,
                durationMs = dsdInfo.durationMs,
                sampleRateHz = dsdInfo.dopPcmRateHz.coerceIn(44100, 768000),
                bitDepth = 24,
                channelCount = dsdInfo.channels.coerceIn(1, 2),
                formatTag = "DSD${dsdInfo.dsdMultiple} · ${formatRateKHz(dsdInfo.sampleRateDsd)}",
                trackGainDb = tags.trackGainDb,
                trackPeak = tags.trackPeak,
                albumArtist = tags.albumArtist.ifBlank { mmrAlbumArtist },
                trackNumber = if (tags.trackNumber > 0) tags.trackNumber else mmrTrackNum,
                discNumber = if (tags.discNumber > 0) tags.discNumber else mmrDiscNum,
                albumGainDb = tags.albumGainDb,
                albumPeak = tags.albumPeak,
                isDsd = true,
                dsdRateHz = dsdInfo.sampleRateDsd,
                folderName = folderName,
                folderUri = folderUri
            )
        }

        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(ctx, uri)
            mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() }?.let { title = it }
            artist = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST).orEmpty()
            album = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM).orEmpty()
            mmrAlbumArtist = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST).orEmpty()
            mmrTrackNum = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER)
                ?.substringBefore('/')?.trim()?.toIntOrNull() ?: 0
            mmrDiscNum = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DISC_NUMBER)
                ?.substringBefore('/')?.trim()?.toIntOrNull() ?: 1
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

        val tags = TagAndReplayGainParser.readTagsFromUri(ctx, uri, null)
        val cleanTitle = title.substringBeforeLast('.').ifBlank { title }
        val clampedRate = sampleRate.coerceIn(8000, 768000)
        return LocalTrack(
            uriString = uri.toString(),
            title = cleanTitle,
            artist = artist,
            album = album,
            durationMs = durationMs,
            sampleRateHz = clampedRate,
            bitDepth = bitDepth,
            channelCount = channels,
            formatTag = "$mimeTag · ${formatRateKHz(clampedRate)} / ${bitDepth}-bit",
            trackGainDb = tags.trackGainDb,
            trackPeak = tags.trackPeak,
            albumArtist = tags.albumArtist.ifBlank { mmrAlbumArtist },
            trackNumber = if (tags.trackNumber > 0) tags.trackNumber else mmrTrackNum,
            discNumber = if (tags.discNumber > 0) tags.discNumber else mmrDiscNum,
            albumGainDb = tags.albumGainDb,
            albumPeak = tags.albumPeak,
            isDsd = false,
            dsdRateHz = 0,
            folderName = folderName,
            folderUri = folderUri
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
        Bus.localPlayerSourceIsDsd = false
        Bus.localPlayerDsdMode = ""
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

    private fun canUseDoP64ForReceiver(t: LocalTrack): Boolean {
        if (!t.isDsd || t.dsdRateHz !in 2_800_000..2_900_000) return false
        if (Bus.transport == Transport.BLUETOOTH || fixedFallbackActive || Bus.localPlayerReplayGain) return false
        if (!Bus.localPlayerAutoRate) return false
        val maxRate = Bus.receiverMaxSampleRateHz
        val supports176 = maxRate >= 176400 || Bus.receiverSupportedRates.any { it >= 176400 }
        if (!supports176) return false
        val targetPeer = Bus.foundPeerInfo[Bus.target]
        if (targetPeer != null && !targetPeer.supportsDop) return false
        return true
    }

    fun desiredWireFormat(): Triple<Int, Int, CodecMode> {
        val t = currentTrack() ?: return Triple(Bus.sampleRate, if (Bus.bitDepth == 24) ENC_PCM_24 else if (Bus.bitDepth == 32) ENC_PCM_FLOAT else ENC_PCM_16, CodecMode.PCM)
        val codec = if (Bus.transport == Transport.BLUETOOTH) CodecMode.OPUS else CodecMode.PCM
        if (codec == CodecMode.OPUS) {
            val rate = if (t.sampleRateHz in listOf(16000, 24000, 48000)) t.sampleRateHz else 48000
            return Triple(rate, ENC_OPUS, CodecMode.OPUS)
        }
        if (canUseDoP64ForReceiver(t)) {
            return Triple(176400, ENC_DOP_64, CodecMode.PCM)
        }
        if (!Bus.localPlayerAutoRate || fixedFallbackActive) {
            val enc = when (Bus.bitDepth) {
                32 -> ENC_PCM_FLOAT
                24 -> ENC_PCM_24
                else -> ENC_PCM_16
            }
            return Triple(Bus.sampleRate, enc, CodecMode.PCM)
        }
        val maxRx = Bus.receiverMaxSampleRateHz.coerceIn(44100, 768000)
        val rawRate = if (t.isDsd) minOf(176400, maxRx) else t.sampleRateHz.coerceIn(16000, maxRx)
        val rate = AudioHalHelper.ALL_PCM_RATES.firstOrNull { it == rawRate }
            ?: Bus.receiverSupportedRates.firstOrNull { it >= rawRate }
            ?: rawRate.coerceAtMost(maxRx)
        val enc = when (t.bitDepth) {
            32 -> ENC_PCM_FLOAT
            24 -> ENC_PCM_24
            else -> ENC_PCM_16
        }
        return Triple(rate, enc, CodecMode.PCM)
    }

    fun desiredStreamFormat(): Triple<Int, Int, CodecMode> {
        val (rate, enc, codec) = desiredWireFormat()
        val depth = when (enc) {
            ENC_PCM_FLOAT -> 32
            ENC_PCM_24, ENC_DOP_64 -> 24
            else -> 16
        }
        return Triple(rate, depth, codec)
    }

    private fun isAlbumSequenceAt(idx: Int, track: LocalTrack): Boolean {
        if (track.album.isBlank()) return false
        val prev = queue.getOrNull(idx - 1)
        val next = queue.getOrNull(idx + 1)
        return (prev != null && prev.album.equals(track.album, ignoreCase = true)) ||
            (next != null && next.album.equals(track.album, ignoreCase = true))
    }

    private fun computeReplayGainStateForTrack(idx: Int, t: LocalTrack): Triple<Boolean, Float, Float> {
        val albumSeq = isAlbumSequenceAt(idx, t)
        val (resolvedDb, resolvedPeak) = TagAndReplayGainParser.resolveReplayGainDbAndPeak(
            mode = Bus.localPlayerReplayGainMode,
            trackGainDb = t.trackGainDb,
            trackPeak = t.trackPeak,
            albumGainDb = t.albumGainDb,
            albumPeak = t.albumPeak,
            isAlbumSequence = albumSeq
        )
        val enabled = Bus.localPlayerReplayGainMode != ReplayGainMode.Off && resolvedDb != null
        val totalDb = if (enabled) (resolvedDb!! + Bus.localPlayerReplayGainPreampDb) else 0f
        val mult = if (enabled) {
            TagAndReplayGainParser.computeLinearMultiplier(
                gainDb = resolvedDb,
                peak = resolvedPeak,
                preampDb = Bus.localPlayerReplayGainPreampDb,
                preventClipping = true
            )
        } else 1f
        return Triple(enabled, totalDb, mult)
    }

    /**
     * Streams sequential MSB-first stereo DSD bytes from .dsf (planar block-interleaved)
     * or .dff (byte-interleaved) files, supporting fast FileChannel seeking.
     */
    private class DsdStreamReader(
        private val ctx: Context,
        private val uri: Uri,
        val info: DsdStreamInfo
    ) {
        private var pfd = runCatching { ctx.contentResolver.openFileDescriptor(uri, "r") }.getOrNull()
        private var fis: FileInputStream? = null
        private var fallbackStream: InputStream? = null
        private var bytesConsumedTotal = 0L

        private val blockSize = info.blockSizePerChannel.coerceIn(1, 65536)
        private val dsfFrameBytes = blockSize * info.channels
        private val tmpBlock = ByteArray(maxOf(8192, dsfFrameBytes))
        private var planarLeft = ByteArray(blockSize)
        private var planarRight = ByteArray(blockSize)
        private var planarPos = 0
        private var planarAvail = 0

        init {
            openAtStart()
        }

        private fun openAtStart() {
            closeStreamsOnly()
            val fd = pfd?.fileDescriptor
            if (fd != null) {
                try {
                    val f = FileInputStream(fd)
                    f.channel.position(info.dataStartOffset)
                    fis = f
                    bytesConsumedTotal = 0L
                    planarPos = 0
                    planarAvail = 0
                    return
                } catch (_: Throwable) {}
            }
            val s = ctx.contentResolver.openInputStream(uri)
            if (s != null) {
                skipFully(s, info.dataStartOffset)
                fallbackStream = s
            }
            bytesConsumedTotal = 0L
            planarPos = 0
            planarAvail = 0
        }

        private fun activeStream(): InputStream? = fis ?: fallbackStream

        private fun readBytes(buf: ByteArray, off: Int, len: Int): Int {
            val remAllowed = (info.dataSizeBytes - bytesConsumedTotal).coerceAtLeast(0L)
            if (remAllowed <= 0L) return -1
            val toRead = minOf(len.toLong(), remAllowed).toInt()
            val s = activeStream() ?: return -1
            var got = 0
            while (got < toRead) {
                val r = s.read(buf, off + got, toRead - got)
                if (r <= 0) break
                got += r
            }
            if (got <= 0) return -1
            bytesConsumedTotal += got
            return got
        }

        fun seekToMs(ms: Long) {
            val targetByteOffset = if (info.sampleRateDsd > 0) {
                val samples = (ms.coerceAtLeast(0L) * info.sampleRateDsd) / 1000L
                val bytesPerCh = samples / 8L
                if (info.isDff) {
                    (bytesPerCh * info.channels).coerceIn(0L, info.dataSizeBytes)
                } else {
                    val blockIdx = bytesPerCh / blockSize.toLong()
                    (blockIdx * dsfFrameBytes.toLong()).coerceIn(0L, info.dataSizeBytes)
                }
            } else 0L

            val f = fis
            if (f != null) {
                try {
                    f.channel.position(info.dataStartOffset + targetByteOffset)
                    bytesConsumedTotal = targetByteOffset
                    planarPos = 0
                    planarAvail = 0
                    return
                } catch (_: Throwable) {}
            }
            try { pfd?.close() } catch (_: Throwable) {}
            pfd = runCatching { ctx.contentResolver.openFileDescriptor(uri, "r") }.getOrNull()
            openAtStart()
            if (targetByteOffset > 0L) {
                val s = activeStream()
                if (s != null) {
                    skipFully(s, targetByteOffset)
                    bytesConsumedTotal = targetByteOffset
                }
            }
        }

        fun positionMs(): Long {
            if (info.sampleRateDsd <= 0 || info.channels <= 0) return 0L
            val bytesPerCh = bytesConsumedTotal / info.channels
            val bits = bytesPerCh * 8L
            return (bits * 1000L) / info.sampleRateDsd
        }

        /**
         * Reads up to [maxBytesPerCh] MSB-first DSD bytes per channel into [outLeft] & [outRight].
         * Returns bytes read per channel, or -1 at EOF.
         */
        fun readStereoMsb(outLeft: ByteArray, outRight: ByteArray, maxBytesPerCh: Int): Int {
            val target = minOf(maxBytesPerCh, outLeft.size, outRight.size)
            if (target <= 0) return 0
            if (info.isDff) {
                val wantBytes = target * info.channels
                val raw = if (tmpBlock.size >= wantBytes) tmpBlock else ByteArray(wantBytes)
                val n = readBytes(raw, 0, wantBytes)
                if (n <= 0) return -1
                if (info.channels == 1) {
                    DsdContainerParser.normalizeDsdBytesInPlace(raw, 0, n, info.isLsbFirst)
                    System.arraycopy(raw, 0, outLeft, 0, n)
                    System.arraycopy(raw, 0, outRight, 0, n)
                    return n
                } else {
                    val perCh = n / 2
                    for (i in 0 until perCh) {
                        val bL = raw[i * 2]
                        val bR = raw[i * 2 + 1]
                        outLeft[i] = if (info.isLsbFirst) DsdContainerParser.bitReverse(bL) else bL
                        outRight[i] = if (info.isLsbFirst) DsdContainerParser.bitReverse(bR) else bR
                    }
                    return perCh
                }
            } else {
                var written = 0
                while (written < target) {
                    if (planarPos >= planarAvail) {
                        val readN = readBytes(tmpBlock, 0, dsfFrameBytes)
                        if (readN <= 0) break
                        if (info.channels == 1) {
                            DsdContainerParser.normalizeDsdBytesInPlace(tmpBlock, 0, readN, info.isLsbFirst)
                            System.arraycopy(tmpBlock, 0, planarLeft, 0, readN)
                            System.arraycopy(tmpBlock, 0, planarRight, 0, readN)
                            planarAvail = readN
                        } else {
                            val half = minOf(blockSize, readN / 2)
                            System.arraycopy(tmpBlock, 0, planarLeft, 0, half)
                            System.arraycopy(tmpBlock, half, planarRight, 0, minOf(half, readN - half))
                            DsdContainerParser.normalizeDsdBytesInPlace(planarLeft, 0, half, info.isLsbFirst)
                            DsdContainerParser.normalizeDsdBytesInPlace(planarRight, 0, half, info.isLsbFirst)
                            planarAvail = half
                        }
                        planarPos = 0
                    }
                    val avail = planarAvail - planarPos
                    val take = minOf(target - written, avail)
                    if (take <= 0) break
                    System.arraycopy(planarLeft, planarPos, outLeft, written, take)
                    System.arraycopy(planarRight, planarPos, outRight, written, take)
                    planarPos += take
                    written += take
                }
                return if (written == 0) -1 else written
            }
        }

        private fun closeStreamsOnly() {
            try { fis?.close() } catch (_: Throwable) {}
            try { fallbackStream?.close() } catch (_: Throwable) {}
            fis = null
            fallbackStream = null
        }

        fun close() {
            closeStreamsOnly()
            try { pfd?.close() } catch (_: Throwable) {}
            pfd = null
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
    }

    private class PreparedDecoder(
        val track: LocalTrack,
        val extractor: MediaExtractor?,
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
            try { extractor?.release() } catch (_: Throwable) {}
        }
    }

    private fun openPreparedDecoder(
        ctx: Context,
        track: LocalTrack,
        wireEncoding: Int,
        streamRate: Int
    ): PreparedDecoder? {
        if (track.isDsd) return null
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
     * Streams the active queue to remote Receiver(s) over SenderFanout.
     * Supports PCM, compressed codecs (Opus/AAC/FLAC), DSD64 DoP v1.1 (176.4 kHz 24-bit),
     * and DSD64/DSD128 Blackman-Harris FIR decimation for DACs below 192 kHz, plus Track/Album/Smart ReplayGain.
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
        val tickNs = 10_000_000L
        val silenceBytes = ByteArray(
            when (wireEncoding) {
                ENC_PCM_FLOAT -> framesPerTick * 8
                ENC_PCM_24, ENC_DOP_64 -> framesPerTick * 6
                else -> framesPerTick * 4
            }
        )
        var nextDeadlineNs = System.nanoTime()
        var lastKbpsMs = System.currentTimeMillis()
        var bytesSinceKbps = 0L
        var lastWaveNs = 0L

        val streamDepth = when (wireEncoding) {
            ENC_PCM_FLOAT -> 32
            ENC_PCM_24, ENC_DOP_64 -> 24
            else -> 16
        }

        val rgCoeff = (1.0 - Math.exp(-1.0 / (0.020 * streamRate.coerceAtLeast(8000)))).toFloat()
        var curRgMultiplier = 1f
        var rgInitialized = false

        val preopenLock = Any()
        var preopenedNext: PreparedDecoder? = null
        val preopening = AtomicBoolean(false)

        try {
            while (isAlive() && fo.sinkCount() > 0) {
                val jump = trackJumpIndex.getAndSet(-1)
                if (jump in queue.indices) currentIndex = jump
                val track = queue.getOrNull(currentIndex) ?: break

                val (wantRate, wantEnc, wantCodec) = desiredWireFormat()
                val wantDepth = when (wantEnc) {
                    ENC_PCM_FLOAT -> 32
                    ENC_PCM_24, ENC_DOP_64 -> 24
                    else -> 16
                }
                if (Bus.localPlayerAutoRate && !fixedFallbackActive &&
                    encoder == null && Bus.transport != Transport.BLUETOOTH &&
                    (wantRate != streamRate || wantEnc != wireEncoding || wantCodec != CodecMode.PCM)
                ) {
                    throw RateSwitchRequiredException(wantRate, wantDepth, wantEnc)
                }

                plannedNextIdx.set(computeNextIndex())
                val rgInitTuple = computeReplayGainStateForTrack(currentIndex, track)
                Bus.localPlayerTrackGainDb = if (rgInitTuple.first) rgInitTuple.second else null
                Bus.localPlayerAlbumGainDb = track.albumGainDb

                if (track.isDsd) {
                    synchronized(preopenLock) {
                        preopenedNext?.release()
                        preopenedNext = null
                    }
                    Bus.localPlayerSourceIsDsd = true
                    Bus.localPlayerDsdMode = if (wireEncoding == ENC_DOP_64) "DoP64 (176.4 kHz)" else "DSD->PCM (${formatRateKHz(streamRate)})"
                    val completedNaturally = pumpDsdTrackToFanout(
                        ctx = ctx,
                        track = track,
                        streamRate = streamRate,
                        wireEncoding = wireEncoding,
                        encoder = encoder,
                        fo = fo,
                        framesPerTick = framesPerTick,
                        tickNs = tickNs,
                        silenceBytes = silenceBytes,
                        rgCoeff = rgCoeff,
                        initialRg = rgInitTuple,
                        isAlive = isAlive,
                        onStatusLine = onStatusLine
                    )
                    if (!isAlive() || fo.sinkCount() == 0) break
                    if (trackJumpIndex.get() >= 0) continue
                    if (!completedNaturally) break
                    val nextIdx = plannedNextIdx.getAndSet(-1)
                    if (!advanceAfterTrack(nextIdx)) {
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
                    continue
                }

                Bus.localPlayerSourceIsDsd = false
                Bus.localPlayerDsdMode = ""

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
                    onPlaybackStateRefresh?.invoke(ctx)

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
                            rgActive -> "ReplayGain (${Bus.localPlayerReplayGainMode.name}) ${"%+.1f".format(Locale.US, rawRgDb)} dB"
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

                    if (!rgInitialized) {
                        curRgMultiplier = rgInitTuple.third
                        rgInitialized = true
                    }
                    syncTxSignalPathIfChanged(rgInitTuple.first, rgInitTuple.second)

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

                        val nearEnd = inputEof || (track.durationMs > 0L && track.durationMs - currentPosMs in 1..3000L)
                        if (nearEnd && !preopenTriggered && !preopening.get()) {
                            preopenTriggered = true
                            val nxtIdx = plannedNextIdx.get()
                            val nxtTrack = queue.getOrNull(nxtIdx)
                            if (nxtTrack != null && !nxtTrack.isDsd) {
                                val nxtRate = nxtTrack.sampleRateHz.coerceIn(16000, Bus.receiverMaxSampleRateHz.coerceIn(44100, 768000))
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

                        while (leftoverPos < leftoverFloats.size && isAlive() && trackJumpIndex.get() < 0 && pendingSeekMs.get() < 0L) {
                            if (!playing || Bus.txPaused) break
                            val take = minOf(framesPerTick * 2, leftoverFloats.size - leftoverPos)
                            val chunkFloats = leftoverFloats.copyOfRange(leftoverPos, leftoverPos + take)
                            leftoverPos += take

                            val (rgEnabledNow, rawRgDbNow, targetRgNow) = computeReplayGainStateForTrack(currentIndex, track)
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
            Bus.localPlayerSourceIsDsd = false
            Bus.localPlayerDsdMode = ""
            synchronized(preopenLock) {
                preopenedNext?.release()
                preopenedNext = null
            }
        }
    }

    private fun pumpDsdTrackToFanout(
        ctx: Context,
        track: LocalTrack,
        streamRate: Int,
        wireEncoding: Int,
        encoder: AudioStreamEncoder?,
        fo: SenderFanout,
        framesPerTick: Int,
        tickNs: Long,
        silenceBytes: ByteArray,
        rgCoeff: Float,
        initialRg: Triple<Boolean, Float, Float>,
        isAlive: () -> Boolean,
        onStatusLine: (String) -> Unit
    ): Boolean {
        val uri = Uri.parse(track.uriString)
        val dsdInfo = tryReadDsdInfo(ctx, uri) ?: return true
        val reader = DsdStreamReader(ctx, uri, dsdInfo)
        val artPair = extractArtworkWebp(ctx, track.uriString)
        val artHash = artPair?.first.orEmpty()
        val artBytes = artPair?.second

        val isDoPWire = wireEncoding == ENC_DOP_64
        val decimationTargetRate = minOf(streamRate, 176400)
        val decimator = if (!isDoPWire) DsdToPcmDecimator(dsdInfo.sampleRateDsd, decimationTargetRate) else null

        val snap = NowPlayingSnapshot(
            title = track.title,
            artist = track.artist,
            album = track.album,
            sourceLabel = "Local Player · ${track.formatTag}",
            durationMs = track.durationMs,
            positionMs = 0L,
            isPlaying = playing,
            artHash = artHash,
            artBitmap = artBytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
        )
        TelemetryStore.publishTxNowPlaying(snap)
        onMetadataBroadcast?.invoke(snap, artBytes)
        onStatusLine("${track.title} · ${track.formatTag}")
        onPlaybackStateRefresh?.invoke(ctx)

        val reasonText = if (isDoPWire) {
            "DSD64 DoP v1.1 Unity (${formatRateKHz(streamRate)} / 24-bit)"
        } else {
            "DSD${dsdInfo.dsdMultiple} decimated -> ${formatRateKHz(streamRate)} PCM"
        }
        fo.broadcastSignalPath(
            SignalPathPayload(
                bitPerfectTx = isDoPWire,
                sourceKind = "LocalPlayer",
                rateHz = streamRate,
                bitDepth = if (wireEncoding == ENC_PCM_FLOAT) 32 else if (wireEncoding == ENC_PCM_16) 16 else 24,
                reason = reasonText
            )
        )
        val tier = if (isDoPWire) BitPerfectTier.BIT_PERFECT_HAL else BitPerfectTier.NON_BIT_PERFECT
        TelemetryStore.updateTx(info = "${track.formatTag} · $reasonText", bitPerfectTier = tier, bitPerfectReason = reasonText)

        var dopToggle = false
        val dsdBytesPerChChunk = if (isDoPWire) {
            framesPerTick * 2
        } else {
            (framesPerTick * decimator!!.dsdBytesPerOutFrame)
        }
        val leftMsb = ByteArray(dsdBytesPerChChunk)
        val rightMsb = ByteArray(dsdBytesPerChChunk)
        val dopWireOut = if (isDoPWire) ByteArray(framesPerTick * 6) else ByteArray(0)
        val decOutFloats = if (!isDoPWire) FloatArray(framesPerTick * 2 + 16) else FloatArray(0)

        var nextDeadlineNs = System.nanoTime()
        var lastWaveNs = 0L
        var lastKbpsMs = System.currentTimeMillis()
        var lastMetaSyncMs = 0L
        var bytesSinceKbps = 0L
        var curRgMult = initialRg.third

        try {
            while (isAlive() && fo.sinkCount() > 0 && trackJumpIndex.get() < 0) {
                val seekTarget = pendingSeekMs.getAndSet(-1L)
                if (seekTarget >= 0L) {
                    reader.seekToMs(seekTarget)
                    decimator?.reset()
                    val sSnap = snap.copy(positionMs = seekTarget, isPlaying = playing)
                    TelemetryStore.publishTxNowPlaying(sSnap)
                    onMetadataBroadcast?.invoke(sSnap, null)
                }

                if (!playing || Bus.txPaused) {
                    val now = System.nanoTime()
                    if (now - nextDeadlineNs >= tickNs) {
                        nextDeadlineNs = now + tickNs
                        if (encoder != null) {
                            val zero16 = ByteArray(framesPerTick * 4)
                            encoder.encodePcm16(zero16, zero16.size, reader.positionMs() * 1000L) { pkt -> fo.broadcastAudio(pkt, pkt.size) }
                        } else {
                            fo.broadcastAudio(silenceBytes, silenceBytes.size)
                        }
                    } else Thread.sleep(5)
                    continue
                }

                val readPerCh = reader.readStereoMsb(leftMsb, rightMsb, dsdBytesPerChChunk)
                if (readPerCh <= 0) break

                val waitNs = nextDeadlineNs - System.nanoTime()
                if (waitNs > 1_000_000L) Thread.sleep(minOf(waitNs / 1_000_000L, 12L))
                val posMs = reader.positionMs()

                if (isDoPWire) {
                    val pair = DsdContainerParser.packDoP64Stereo24(leftMsb, rightMsb, readPerCh, dopToggle, dopWireOut)
                    val outLen = pair.first
                    dopToggle = pair.second
                    if (outLen > 0) {
                        val chunkFrames = outLen / 6
                        val durNs = (chunkFrames.toLong() * 1_000_000_000L) / streamRate
                        nextDeadlineNs = maxOf(System.nanoTime(), nextDeadlineNs + durNs)
                        fo.broadcastAudio(dopWireOut, outLen)
                        bytesSinceKbps += outLen
                    }
                } else {
                    val dec = decimator!!
                    val floatCount = dec.processStereo(leftMsb, rightMsb, readPerCh, decOutFloats)
                    if (floatCount > 0) {
                        val readyFloats = if (decimationTargetRate != streamRate) {
                            AudioSamples.resampleStereo(decOutFloats.copyOf(floatCount), decimationTargetRate, streamRate)
                        } else {
                            decOutFloats.copyOf(floatCount)
                        }
                        val targetRg = computeReplayGainStateForTrack(currentIndex, track).third
                        if (abs(curRgMult - targetRg) > 0.0004f || abs(curRgMult - 1f) > 0.001f) {
                            var fi = 0
                            while (fi + 1 < readyFloats.size) {
                                curRgMult += rgCoeff * (targetRg - curRgMult)
                                readyFloats[fi] = (readyFloats[fi] * curRgMult).coerceIn(-1f, 0.999999f)
                                readyFloats[fi + 1] = (readyFloats[fi + 1] * curRgMult).coerceIn(-1f, 0.999999f)
                                fi += 2
                            }
                        } else {
                            curRgMult = targetRg
                        }

                        val chunkFrames = readyFloats.size / 2
                        val durNs = (chunkFrames.toLong() * 1_000_000_000L) / streamRate
                        nextDeadlineNs = maxOf(System.nanoTime(), nextDeadlineNs + durNs)

                        if (encoder != null) {
                            val pcm16 = floatToPcm16Bytes(readyFloats, readyFloats.size)
                            encoder.encodePcm16(pcm16, pcm16.size, posMs * 1000L) { pkt ->
                                fo.broadcastAudio(pkt, pkt.size)
                                bytesSinceKbps += pkt.size
                            }
                        } else {
                            val wireBytes = packFloatToWire(readyFloats, readyFloats.size, wireEncoding)
                            fo.broadcastAudio(wireBytes, wireBytes.size)
                            bytesSinceKbps += wireBytes.size
                        }

                        val nowNs = System.nanoTime()
                        if (nowNs - lastWaveNs >= 45_000_000L) {
                            lastWaveNs = nowNs
                            val curSnap = snap.copy(positionMs = posMs, isPlaying = true)
                            TelemetryStore.publishTxNowPlaying(curSnap)
                            TelemetryStore.updateTx(
                                level = AudioSamples.peakFloat(readyFloats),
                                waveform = AudioSamples.waveformFloat(readyFloats),
                                info = "${track.formatTag} · $reasonText",
                                bitPerfectTier = tier,
                                bitPerfectReason = reasonText
                            )
                        }
                    }
                }

                val nowMs = System.currentTimeMillis()
                if (isDoPWire && System.nanoTime() - lastWaveNs >= 65_000_000L) {
                    lastWaveNs = System.nanoTime()
                    val curSnap = snap.copy(positionMs = posMs, isPlaying = true)
                    TelemetryStore.publishTxNowPlaying(curSnap)
                    TelemetryStore.updateTx(
                        level = 0.38f,
                        info = "${track.formatTag} · $reasonText",
                        bitPerfectTier = tier,
                        bitPerfectReason = reasonText
                    )
                }
                if (nowMs - lastKbpsMs >= 500L) {
                    val elapsed = (nowMs - lastKbpsMs).coerceAtLeast(1L)
                    TelemetryStore.updateTx(kbps = ((bytesSinceKbps * 8L) / elapsed).toInt())
                    bytesSinceKbps = 0L
                    lastKbpsMs = nowMs
                }
                if (nowMs - lastMetaSyncMs >= 1000L) {
                    lastMetaSyncMs = nowMs
                    onMetadataBroadcast?.invoke(snap.copy(positionMs = posMs, isPlaying = playing), null)
                }
            }
        } finally {
            reader.close()
        }
        return true
    }

    /**
     * Standalone "This Device" playback directly to the phone's wired / USB DAC via AudioTrack
     * without running the Sender->Receiver network/USB streamer. Uses ReceiverDspEngine,
     * VolumeSafetyManager, AudioHalHelper BIT_PERFECT, and UsbUacDriver clock control.
     */
    fun startStandalonePlayback(ctx: Context) {
        if (queue.isEmpty()) return
        stopStandalonePlayback()
        val appCtx = ctx.applicationContext
        standaloneStopFlag.set(false)
        standaloneActive = true
        playing = true
        trackJumpIndex.set(-1)
        if (currentIndex !in queue.indices) currentIndex = 0

        standaloneThread = thread(name = "local-standalone-dac") {
            val powerLocks = PowerLocks("LocalStandalone")
            powerLocks.acquire(appCtx)
            try {
                runStandaloneLoop(appCtx)
            } catch (t: Throwable) {
                logCrash(appCtx, t)
            } finally {
                standaloneActive = false
                playing = false
                Bus.localPlayerSourceIsDsd = false
                Bus.localPlayerDsdMode = ""
                powerLocks.release()
                TelemetryStore.resetTx()
                onPlaybackStateRefresh?.invoke(appCtx)
            }
        }
    }

    fun stopStandalonePlayback() {
        standaloneStopFlag.set(true)
        try { standaloneThread?.interrupt() } catch (_: Throwable) {}
        standaloneThread = null
        standaloneActive = false
    }

    private fun runStandaloneLoop(ctx: Context) {
        val am = ctx.getSystemService(AudioManager::class.java)
        val dsp = ReceiverDspEngine()
        var currentRoutedDev = AudioHalHelper.resolveTargetOutputDevice(ctx)
        val devCallback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                AudioHalHelper.inspectOutputHal(ctx)
                val nextDev = AudioHalHelper.resolveTargetOutputDevice(ctx)
                val plugged = addedDevices.any(VolumeSafetyManager::isExternalPluggable)
                if (nextDev != null && nextDev.id != currentRoutedDev?.id) {
                    currentRoutedDev = nextDev
                    VolumeSafetyManager.syncRouteAndApplySafety(ctx, nextDev, isPlugEvent = plugged)
                }
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                VolumeSafetyManager.onDevicesRemoved(removedDevices)
                AudioHalHelper.inspectOutputHal(ctx)
                currentRoutedDev = AudioHalHelper.resolveTargetOutputDevice(ctx)
            }
        }
        try { am.registerAudioDeviceCallback(devCallback, Handler(Looper.getMainLooper())) } catch (_: Throwable) {}

        try {
            while (!standaloneStopFlag.get() && queue.isNotEmpty()) {
                val jump = trackJumpIndex.getAndSet(-1)
                if (jump in queue.indices) currentIndex = jump
                val track = queue.getOrNull(currentIndex) ?: break

                plannedNextIdx.set(computeNextIndex())
                val rgTuple = computeReplayGainStateForTrack(currentIndex, track)
                Bus.localPlayerTrackGainDb = if (rgTuple.first) rgTuple.second else null
                Bus.localPlayerAlbumGainDb = track.albumGainDb

                val targetDev = AudioHalHelper.resolveTargetOutputDevice(ctx)
                currentRoutedDev = targetDev
                val wantRate = if (Bus.localPlayerAutoRate) track.sampleRateHz else Bus.sampleRate
                val outRate = AudioHalHelper.pickBestMixerSampleRate(wantRate, targetDev, ctx)

                val useDoPDirect = track.isDsd &&
                    track.dsdRateHz in 2_800_000..2_900_000 &&
                    Bus.localPlayerAutoRate &&
                    !Bus.localPlayerReplayGain &&
                    !ReceiverDspEngine.isAnyDspActive() &&
                    AudioHalHelper.maxSupportedSampleRate(ctx) >= 176400 &&
                    (Build.VERSION.SDK_INT >= 34 || AudioHalHelper.probeDirectHalSupport(176400, 24, 2, true) || Bus.rxVendorDirectHal)

                if (track.isDsd && useDoPDirect) {
                    Bus.localPlayerSourceIsDsd = true
                    Bus.localPlayerDsdMode = "Direct DoP64 Unity (176.4 kHz)"
                    playStandaloneDoP64(ctx, am, track, targetDev)
                } else {
                    Bus.localPlayerSourceIsDsd = track.isDsd
                    Bus.localPlayerDsdMode = if (track.isDsd) "DSD->PCM (${formatRateKHz(outRate)})" else ""
                    playStandalonePcmOrDecimatedDsd(ctx, am, dsp, track, outRate, targetDev)
                }

                if (standaloneStopFlag.get()) break
                if (trackJumpIndex.get() >= 0) continue
                val nxt = plannedNextIdx.getAndSet(-1)
                if (!advanceAfterTrack(nxt)) {
                    playing = false
                    while (!standaloneStopFlag.get() && !playing && trackJumpIndex.get() < 0) {
                        Thread.sleep(30)
                    }
                }
            }
        } finally {
            try { am.unregisterAudioDeviceCallback(devCallback) } catch (_: Throwable) {}
        }
    }

    private fun playStandaloneDoP64(
        ctx: Context,
        am: AudioManager,
        track: LocalTrack,
        targetDev: AudioDeviceInfo?
    ) {
        val uri = Uri.parse(track.uriString)
        val dsdInfo = tryReadDsdInfo(ctx, uri) ?: return
        val reader = DsdStreamReader(ctx, uri, dsdInfo)
        val rate = 176400
        var bpDev: AudioDeviceInfo? = null
        if (Build.VERSION.SDK_INT >= 34) {
            bpDev = AudioHalHelper.tryEnableBitPerfect(am, rate, 24, 2, targetDev)?.first
        }
        val activeDev = bpDev ?: targetDev
        if (Bus.rxUacEngineMode != UsbEngineMode.AndroidHal && activeDev != null && AudioHalHelper.isUsbOutputDevice(activeDev)) {
            runCatching { UsbUacDriver.setClockSampleRate(ctx, rate) }
        }
        val useInt32 = Build.VERSION.SDK_INT < 31 || AudioHalHelper.probeDirectHalSupport(rate, 24, 2, true)
        val enc = if (useInt32) AudioFormat.ENCODING_PCM_32BIT else AudioFormat.ENCODING_PCM_24BIT_PACKED
        val minBytes = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_STEREO, enc).coerceAtLeast(16384)
        val audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .setEncoding(enc)
                    .build()
            )
            .setBufferSizeInBytes(minBytes * 3)
            .build()
        if (activeDev != null) runCatching { audioTrack.preferredDevice = activeDev }
        AudioHalHelper.publishActiveOutput(activeDev, bpDev != null, ctx)
        runCatching { audioTrack.setVolume(1f) } // Strict DoP Unity

        val artPair = extractArtworkWebp(ctx, track.uriString)
        val snap = NowPlayingSnapshot(
            title = track.title,
            artist = track.artist,
            album = track.album,
            sourceLabel = "This Device · DoP64 Unity",
            durationMs = track.durationMs,
            positionMs = 0L,
            isPlaying = playing,
            artHash = artPair?.first.orEmpty(),
            artBitmap = artPair?.second?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
        )
        TelemetryStore.publishTxNowPlaying(snap)
        TelemetryStore.updateTx(
            level = 0.38f,
            kbps = (rate * 48) / 1000,
            info = "${track.formatTag} · This Device DoP Unity",
            bitPerfectTier = if (bpDev != null) BitPerfectTier.BIT_PERFECT_HAL else BitPerfectTier.DIRECT_HAL,
            bitPerfectReason = "DoP64 Unity Lock -> ${activeDev?.let(AudioHalHelper::deviceLabel) ?: "DAC"}"
        )
        onPlaybackStateRefresh?.invoke(ctx)

        val frames = rate / 100
        val leftMsb = ByteArray(frames * 2)
        val rightMsb = ByteArray(frames * 2)
        val packed24 = ByteArray(frames * 6)
        val int32Buf = if (useInt32) ByteArray(frames * 8) else ByteArray(0)
        var toggle = false
        var lastUiMs = 0L

        try {
            audioTrack.play()
            while (!standaloneStopFlag.get() && trackJumpIndex.get() < 0) {
                val seekTarget = pendingSeekMs.getAndSet(-1L)
                if (seekTarget >= 0L) {
                    reader.seekToMs(seekTarget)
                    audioTrack.pause()
                    audioTrack.flush()
                    audioTrack.play()
                }
                if (!playing) {
                    Thread.sleep(20)
                    continue
                }
                val readCh = reader.readStereoMsb(leftMsb, rightMsb, leftMsb.size)
                if (readCh <= 0) break
                val pair = DsdContainerParser.packDoP64Stereo24(leftMsb, rightMsb, readCh, toggle, packed24)
                val out24Len = pair.first
                toggle = pair.second
                if (out24Len > 0) {
                    if (useInt32) {
                        val len32 = AudioSamples.pcm24ToInt32Le(packed24, out24Len, int32Buf)
                        audioTrack.write(int32Buf, 0, len32)
                    } else {
                        audioTrack.write(packed24, 0, out24Len)
                    }
                }
                val nowMs = System.currentTimeMillis()
                if (nowMs - lastUiMs >= 150L) {
                    lastUiMs = nowMs
                    TelemetryStore.publishTxNowPlaying(snap.copy(positionMs = reader.positionMs(), isPlaying = playing))
                }
            }
        } finally {
            reader.close()
            try { audioTrack.stop(); audioTrack.release() } catch (_: Throwable) {}
            if (Build.VERSION.SDK_INT >= 34 && bpDev != null) {
                AudioHalHelper.clearBitPerfect(am, bpDev)
            }
        }
    }

    private fun playStandalonePcmOrDecimatedDsd(
        ctx: Context,
        am: AudioManager,
        dsp: ReceiverDspEngine,
        track: LocalTrack,
        outRate: Int,
        targetDev: AudioDeviceInfo?
    ) {
        val burstFrames = maxOf(1, outRate / 100)
        val minBytes = AudioTrack.getMinBufferSize(outRate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_FLOAT)
            .coerceAtLeast(burstFrames * 8 * 4)

        val focusReq = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .build()
        val gotFocus = runCatching { am.requestAudioFocus(focusReq) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED }.getOrDefault(false)

        if (Bus.rxUacEngineMode != UsbEngineMode.AndroidHal && targetDev != null && AudioHalHelper.isUsbOutputDevice(targetDev)) {
            runCatching { UsbUacDriver.setClockSampleRate(ctx, outRate) }
        }

        val audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(outRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBytes * 2, burstFrames * 8 * 12))
            .build()

        if (targetDev != null) runCatching { audioTrack.preferredDevice = targetDev }
        VolumeSafetyManager.syncRouteAndApplySafety(ctx, targetDev, isPlugEvent = false)
        AudioHalHelper.publishActiveOutput(targetDev, false, ctx)

        val artPair = extractArtworkWebp(ctx, track.uriString)
        val snap = NowPlayingSnapshot(
            title = track.title,
            artist = track.artist,
            album = track.album,
            sourceLabel = "This Device · ${track.formatTag}",
            durationMs = track.durationMs,
            positionMs = 0L,
            isPlaying = playing,
            artHash = artPair?.first.orEmpty(),
            artBitmap = artPair?.second?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
        )
        TelemetryStore.publishTxNowPlaying(snap)
        onPlaybackStateRefresh?.invoke(ctx)

        val rgCoeff = (1.0 - Math.exp(-1.0 / (0.020 * outRate.coerceAtLeast(8000)))).toFloat()
        var curRgMult = computeReplayGainStateForTrack(currentIndex, track).third
        val tier = if (!track.isDsd && track.sampleRateHz == outRate && !ReceiverDspEngine.isAnyDspActive()) {
            BitPerfectTier.DIRECT_HAL
        } else BitPerfectTier.NON_BIT_PERFECT
        val reason = if (track.isDsd) "DSD${track.sampleRateHz / 44100} decimated -> ${formatRateKHz(outRate)} local DAC"
        else "Local Playback (${formatRateKHz(outRate)} Float${if (ReceiverDspEngine.isAnyDspActive()) " + DSP" else ""})"

        var extractor: MediaExtractor? = null
        var codec: MediaCodec? = null
        var dsdReader: DsdStreamReader? = null

        try {
            audioTrack.play()
            var lastWaveNs = 0L
            var lastGuardMs = 0L
            var curPosMs = 0L

            fun emitFloatChunk(floats: FloatArray) {
                val nowMs = System.currentTimeMillis()
                if (nowMs - lastGuardMs >= 250L) {
                    lastGuardMs = nowMs
                    VolumeSafetyManager.enforceLockAndCap(ctx, targetDev)
                }
                val rgMult = computeReplayGainStateForTrack(currentIndex, track).third
                var fi = 0
                while (fi + 1 < floats.size) {
                    curRgMult += rgCoeff * (rgMult - curRgMult)
                    floats[fi] = (floats[fi] * curRgMult).coerceIn(-1f, 0.999999f)
                    floats[fi + 1] = (floats[fi + 1] * curRgMult).coerceIn(-1f, 0.999999f)
                    fi += 2
                }
                dsp.processStereoFloat(floats, floats.size, outRate)
                runCatching { audioTrack.setVolume(perceptualVolumeGain(Bus.rxSoftwareVolumePct)) }
                audioTrack.write(floats, 0, floats.size, AudioTrack.WRITE_BLOCKING)
                val nowNs = System.nanoTime()
                if (nowNs - lastWaveNs >= 50_000_000L) {
                    lastWaveNs = nowNs
                    TelemetryStore.publishTxNowPlaying(snap.copy(positionMs = curPosMs, isPlaying = playing))
                    TelemetryStore.updateTx(
                        level = AudioSamples.peakFloat(floats),
                        kbps = (outRate * 64) / 1000,
                        info = "${track.formatTag} · This Device",
                        waveform = AudioSamples.waveformFloat(floats),
                        bitPerfectTier = tier,
                        bitPerfectReason = reason
                    )
                }
            }

            if (track.isDsd) {
                val uri = Uri.parse(track.uriString)
                val dsdInfo = tryReadDsdInfo(ctx, uri) ?: return
                dsdReader = DsdStreamReader(ctx, uri, dsdInfo)
                val decRate = minOf(outRate, 176400)
                val decimator = DsdToPcmDecimator(dsdInfo.sampleRateDsd, decRate)
                val dsdBytesPerCh = burstFrames * decimator.dsdBytesPerOutFrame
                val left = ByteArray(dsdBytesPerCh)
                val right = ByteArray(dsdBytesPerCh)
                val outFloats = FloatArray(burstFrames * 2 + 16)
                while (!standaloneStopFlag.get() && trackJumpIndex.get() < 0) {
                    val seekTarget = pendingSeekMs.getAndSet(-1L)
                    if (seekTarget >= 0L) {
                        dsdReader.seekToMs(seekTarget)
                        decimator.reset()
                        audioTrack.pause(); audioTrack.flush(); audioTrack.play()
                    }
                    if (!playing) { Thread.sleep(20); continue }
                    val readCh = dsdReader.readStereoMsb(left, right, dsdBytesPerCh)
                    if (readCh <= 0) break
                    curPosMs = dsdReader.positionMs()
                    val count = decimator.processStereo(left, right, readCh, outFloats)
                    if (count > 0) {
                        val ready = if (decRate != outRate) AudioSamples.resampleStereo(outFloats.copyOf(count), decRate, outRate) else outFloats.copyOf(count)
                        emitFloatChunk(ready)
                    }
                }
            } else {
                val ex = MediaExtractor().apply { setDataSource(ctx, Uri.parse(track.uriString), null) }
                extractor = ex
                var idx = -1
                var fmt: MediaFormat? = null
                for (i in 0 until ex.trackCount) {
                    val f = ex.getTrackFormat(i)
                    if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) { idx = i; fmt = f; break }
                }
                if (idx < 0 || fmt == null) return
                ex.selectTrack(idx)
                val mime = fmt.getString(MediaFormat.KEY_MIME)!!
                var srcRate = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else track.sampleRateHz
                var srcCh = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 2) else track.channelCount
                var srcEnc = if (Build.VERSION.SDK_INT >= 24 && fmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) fmt.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
                val isRaw = mime == MediaFormat.MIMETYPE_AUDIO_RAW
                if (!isRaw) {
                    if (Build.VERSION.SDK_INT >= 31) fmt.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_FLOAT)
                    codec = MediaCodec.createDecoderByType(mime).apply { configure(fmt, null, null, 0); start() }
                }
                val rawBuf = ByteBuffer.allocate(65536)
                val info = MediaCodec.BufferInfo()
                var inEof = false
                var outEof = false
                while (!standaloneStopFlag.get() && trackJumpIndex.get() < 0 && !outEof) {
                    val seekTarget = pendingSeekMs.getAndSet(-1L)
                    if (seekTarget >= 0L) {
                        ex.seekTo(seekTarget * 1000L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                        codec?.flush()
                        inEof = false; outEof = false
                        curPosMs = seekTarget
                        audioTrack.pause(); audioTrack.flush(); audioTrack.play()
                    }
                    if (!playing) { Thread.sleep(20); continue }
                    if (isRaw) {
                        rawBuf.clear()
                        val r = ex.readSampleData(rawBuf, 0)
                        if (r <= 0) { outEof = true; break }
                        curPosMs = (ex.sampleTime / 1000L).coerceAtLeast(0L)
                        val chunk = ByteArray(r); rawBuf.get(chunk); ex.advance()
                        val floats = AudioSamples.resampleStereo(decodeBytesToStereoFloat(chunk, r, srcCh, srcEnc), srcRate, outRate)
                        emitFloatChunk(floats)
                    } else {
                        val dec = codec!!
                        if (!inEof) {
                            val inIdx = dec.dequeueInputBuffer(2000)
                            if (inIdx >= 0) {
                                val ib = dec.getInputBuffer(inIdx)!!; ib.clear()
                                val sz = ex.readSampleData(ib, 0)
                                if (sz < 0) {
                                    dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    inEof = true
                                } else {
                                    dec.queueInputBuffer(inIdx, 0, sz, ex.sampleTime, 0)
                                    ex.advance()
                                }
                            }
                        }
                        val outIdx = dec.dequeueOutputBuffer(info, 4000)
                        when {
                            outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                val of = dec.outputFormat
                                if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) srcRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                                if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) srcCh = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 2)
                                if (Build.VERSION.SDK_INT >= 24 && of.containsKey(MediaFormat.KEY_PCM_ENCODING)) srcEnc = of.getInteger(MediaFormat.KEY_PCM_ENCODING)
                            }
                            outIdx >= 0 -> {
                                val ob = dec.getOutputBuffer(outIdx)
                                if (ob != null && info.size > 0) {
                                    ob.position(info.offset); ob.limit(info.offset + info.size)
                                    val pcm = ByteArray(info.size); ob.get(pcm)
                                    curPosMs = (info.presentationTimeUs / 1000L).coerceAtLeast(0L)
                                    val floats = AudioSamples.resampleStereo(decodeBytesToStereoFloat(pcm, pcm.size, srcCh, srcEnc), srcRate, outRate)
                                    emitFloatChunk(floats)
                                }
                                dec.releaseOutputBuffer(outIdx, false)
                                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outEof = true
                            }
                        }
                    }
                }
            }
        } finally {
            dsdReader?.close()
            try { codec?.stop() } catch (_: Throwable) {}
            try { codec?.release() } catch (_: Throwable) {}
            try { extractor?.release() } catch (_: Throwable) {}
            try { audioTrack.stop(); audioTrack.release() } catch (_: Throwable) {}
            if (gotFocus) runCatching { am.abandonAudioFocusRequest(focusReq) }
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
