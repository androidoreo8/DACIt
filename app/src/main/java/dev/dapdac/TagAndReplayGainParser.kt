package dev.dapdac

import android.content.Context
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.FileInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.util.Locale
import kotlin.math.abs
import kotlin.math.pow

data class ReplayGainTags(
    val trackGainDb: Float? = null,
    val trackPeak: Float? = null,
    val albumGainDb: Float? = null,
    val albumPeak: Float? = null,
    val albumArtist: String = "",
    val trackNumber: Int = 0,
    val discNumber: Int = 1
)

/**
 * Parses ReplayGain (Track + Album Gain/Peak, EBU R128 Q7.8) and extended tags
 * across FLAC Vorbis comments, ID3v2.3/v2.4 (MP3 / DSF), MP4/M4A freeform atoms,
 * and Ogg/Opus/WAV metadata chunks.
 */
object TagAndReplayGainParser {

    fun readTagsFromUri(ctx: Context, uri: Uri, dsdInfo: DsdStreamInfo? = null): ReplayGainTags {
        return try {
            if (dsdInfo != null && dsdInfo.id3Offset > 0L) {
                ctx.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                    FileInputStream(pfd.fileDescriptor).use { fis ->
                        val ch = fis.channel
                        if (dsdInfo.id3Offset < ch.size()) {
                            ch.position(dsdInfo.id3Offset)
                            val buf = ByteArray(minOf(262_144L, ch.size() - dsdInfo.id3Offset).toInt())
                            val n = readFully(fis, buf, buf.size)
                            if (n > 10) return parseId3v2Tags(buf.copyOf(n))
                        }
                    }
                }
            }
            ctx.contentResolver.openInputStream(uri)?.use { stream ->
                val head = ByteArray(12)
                val hn = readFully(stream, head, 12)
                if (hn < 4) return ReplayGainTags()

                if (head[0] == 'f'.code.toByte() && head[1] == 'L'.code.toByte() &&
                    head[2] == 'a'.code.toByte() && head[3] == 'C'.code.toByte()
                ) {
                    return parseFlacStream(stream, initialAfterMagic = head.copyOfRange(4, hn))
                }

                val rest = ByteArray(196_608)
                val rn = readFully(stream, rest, rest.size)
                val combined = ByteArray(hn + rn)
                System.arraycopy(head, 0, combined, 0, hn)
                if (rn > 0) System.arraycopy(rest, 0, combined, hn, rn)

                when {
                    combined.size >= 10 && combined[0] == 'I'.code.toByte() &&
                        combined[1] == 'D'.code.toByte() && combined[2] == '3'.code.toByte() ->
                        parseId3v2Tags(combined)

                    combined.size >= 12 && combined[4] == 'f'.code.toByte() &&
                        combined[5] == 't'.code.toByte() && combined[6] == 'y'.code.toByte() &&
                        combined[7] == 'p'.code.toByte() ->
                        parseMp4Atoms(combined)

                    else -> scanAsciiTags(combined)
                }
            } ?: ReplayGainTags()
        } catch (_: Throwable) {
            ReplayGainTags()
        }
    }

    fun parseFlacStream(stream: InputStream, initialAfterMagic: ByteArray = ByteArray(0)): ReplayGainTags {
        val prefixed = if (initialAfterMagic.isNotEmpty()) {
            java.io.SequenceInputStream(java.io.ByteArrayInputStream(initialAfterMagic), stream)
        } else stream
        val hdr = ByteArray(4)
        var blocks = 0
        while (blocks < 32) {
            blocks++
            if (readFully(prefixed, hdr, 4) < 4) break
            val headerByte = hdr[0].toInt() and 0xFF
            val isLast = (headerByte and 0x80) != 0
            val blockType = headerByte and 0x7F
            val len = ((hdr[1].toInt() and 0xFF) shl 16) or
                ((hdr[2].toInt() and 0xFF) shl 8) or
                (hdr[3].toInt() and 0xFF)
            if (len < 0 || len > 16_000_000) break
            if (blockType == 4 && len in 8..262_144) {
                val block = ByteArray(len)
                if (readFully(prefixed, block, len) == len) {
                    return parseVorbisComments(block)
                }
                break
            } else {
                skipFully(prefixed, len.toLong())
            }
            if (isLast) break
        }
        return ReplayGainTags()
    }

    fun parseVorbisComments(block: ByteArray): ReplayGainTags {
        if (block.size < 8) return scanAsciiTags(block)
        val bb = ByteBuffer.wrap(block).order(ByteOrder.LITTLE_ENDIAN)
        val vendorLen = bb.int
        if (vendorLen < 0 || 4L + vendorLen + 4L > block.size) return scanAsciiTags(block)
        bb.position(4 + vendorLen)
        val count = bb.int.coerceIn(0, 2048)

        var trackGain: Float? = null
        var trackPeak: Float? = null
        var albumGain: Float? = null
        var albumPeak: Float? = null
        var albumArtist = ""
        var trackNum = 0
        var discNum = 1

        repeat(count) {
            if (bb.remaining() < 4) return ReplayGainTags(trackGain, trackPeak, albumGain, albumPeak, albumArtist, trackNum, discNum)
            val cLen = bb.int
            if (cLen <= 0 || cLen > bb.remaining()) return ReplayGainTags(trackGain, trackPeak, albumGain, albumPeak, albumArtist, trackNum, discNum)
            val strBytes = ByteArray(cLen)
            bb.get(strBytes)
            val entry = String(strBytes, Charsets.UTF_8)
            val eq = entry.indexOf('=')
            if (eq > 0) {
                val key = entry.substring(0, eq).trim().uppercase(Locale.US)
                val value = entry.substring(eq + 1).trim()
                when (key) {
                    "REPLAYGAIN_TRACK_GAIN" -> parseGainDbValue(value)?.let { trackGain = it }
                    "REPLAYGAIN_TRACK_PEAK" -> parsePeakValue(value)?.let { trackPeak = it }
                    "REPLAYGAIN_ALBUM_GAIN" -> parseGainDbValue(value)?.let { albumGain = it }
                    "REPLAYGAIN_ALBUM_PEAK" -> parsePeakValue(value)?.let { albumPeak = it }
                    "R128_TRACK_GAIN" -> parseR128Q78Db(value)?.let { if (trackGain == null) trackGain = it }
                    "R128_ALBUM_GAIN" -> parseR128Q78Db(value)?.let { if (albumGain == null) albumGain = it }
                    "ALBUMARTIST", "ALBUM ARTIST" -> if (value.isNotBlank()) albumArtist = value
                    "TRACKNUMBER", "TRACK" -> parseSlashInt(value)?.let { trackNum = it }
                    "DISCNUMBER", "DISC" -> parseSlashInt(value)?.let { if (it > 0) discNum = it }
                }
            }
        }
        return ReplayGainTags(trackGain, trackPeak, albumGain, albumPeak, albumArtist, trackNum, discNum)
    }

    fun parseId3v2Tags(bytes: ByteArray): ReplayGainTags {
        if (bytes.size < 10 || bytes[0] != 'I'.code.toByte() ||
            bytes[1] != 'D'.code.toByte() || bytes[2] != '3'.code.toByte()
        ) {
            return scanAsciiTags(bytes)
        }
        val verMajor = bytes[3].toInt() and 0xFF
        val flags = bytes[5].toInt() and 0xFF
        val tagSize = syncSafeInt(bytes, 6)
        val endPos = minOf(bytes.size, 10 + tagSize)
        var pos = 10
        if ((flags and 0x40) != 0 && pos + 4 <= endPos) {
            val extLen = if (verMajor >= 4) syncSafeInt(bytes, pos) else u32Be(bytes, pos)
            pos += extLen.coerceAtLeast(4)
        }

        var trackGain: Float? = null
        var trackPeak: Float? = null
        var albumGain: Float? = null
        var albumPeak: Float? = null
        var albumArtist = ""
        var trackNum = 0
        var discNum = 1

        while (pos + 10 <= endPos) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            if (id[0] == '\u0000') break
            val frameSize = if (verMajor >= 4) syncSafeInt(bytes, pos + 4) else u32Be(bytes, pos + 4)
            val bodyStart = pos + 10
            if (frameSize <= 0 || bodyStart + frameSize > endPos) break

            when (id) {
                "TXXX" -> {
                    val parts = decodeId3Txxx(bytes, bodyStart, frameSize)
                    if (parts != null) {
                        val key = parts.first.trim().uppercase(Locale.US)
                        val v = parts.second.trim()
                        when (key) {
                            "REPLAYGAIN_TRACK_GAIN" -> parseGainDbValue(v)?.let { trackGain = it }
                            "REPLAYGAIN_TRACK_PEAK" -> parsePeakValue(v)?.let { trackPeak = it }
                            "REPLAYGAIN_ALBUM_GAIN" -> parseGainDbValue(v)?.let { albumGain = it }
                            "REPLAYGAIN_ALBUM_PEAK" -> parsePeakValue(v)?.let { albumPeak = it }
                            "R128_TRACK_GAIN" -> parseR128Q78Db(v)?.let { if (trackGain == null) trackGain = it }
                            "R128_ALBUM_GAIN" -> parseR128Q78Db(v)?.let { if (albumGain == null) albumGain = it }
                            "ALBUMARTIST", "ALBUM ARTIST" -> if (v.isNotBlank()) albumArtist = v
                        }
                    }
                }
                "TPE2" -> decodeId3Text(bytes, bodyStart, frameSize)?.takeIf { it.isNotBlank() }?.let { albumArtist = it }
                "TRCK" -> decodeId3Text(bytes, bodyStart, frameSize)?.let { parseSlashInt(it) }?.let { trackNum = it }
                "TPOS" -> decodeId3Text(bytes, bodyStart, frameSize)?.let { parseSlashInt(it) }?.let { if (it > 0) discNum = it }
            }
            pos = bodyStart + frameSize
        }
        return ReplayGainTags(trackGain, trackPeak, albumGain, albumPeak, albumArtist, trackNum, discNum)
    }

    fun parseMp4Atoms(bytes: ByteArray): ReplayGainTags {
        // Scan MP4 freeform `----` atoms for `name` + `data` and standard `trkn` / `disk` / `aART`
        var trackGain: Float? = null
        var trackPeak: Float? = null
        var albumGain: Float? = null
        var albumPeak: Float? = null
        var albumArtist = ""
        var trackNum = 0
        var discNum = 1

        var i = 0
        while (i + 8 <= bytes.size) {
            if (bytes[i + 4] == '-'.code.toByte() && bytes[i + 5] == '-'.code.toByte() &&
                bytes[i + 6] == '-'.code.toByte() && bytes[i + 7] == '-'.code.toByte()
            ) {
                val atomLen = u32Be(bytes, i)
                if (atomLen in 16..65536 && i + atomLen <= bytes.size) {
                    val atomEnd = i + atomLen
                    var sub = i + 8
                    var name = ""
                    var value = ""
                    while (sub + 8 <= atomEnd) {
                        val slen = u32Be(bytes, sub)
                        if (slen < 8 || sub + slen > atomEnd) break
                        val stype = String(bytes, sub + 4, 4, Charsets.US_ASCII)
                        if (stype == "name" && slen > 12) {
                            name = String(bytes, sub + 12, slen - 12, Charsets.UTF_8).trim()
                        } else if (stype == "data" && slen > 16) {
                            value = String(bytes, sub + 16, slen - 16, Charsets.UTF_8).trim()
                        }
                        sub += slen
                    }
                    when (name.uppercase(Locale.US)) {
                        "REPLAYGAIN_TRACK_GAIN" -> parseGainDbValue(value)?.let { trackGain = it }
                        "REPLAYGAIN_TRACK_PEAK" -> parsePeakValue(value)?.let { trackPeak = it }
                        "REPLAYGAIN_ALBUM_GAIN" -> parseGainDbValue(value)?.let { albumGain = it }
                        "REPLAYGAIN_ALBUM_PEAK" -> parsePeakValue(value)?.let { albumPeak = it }
                        "R128_TRACK_GAIN" -> parseR128Q78Db(value)?.let { if (trackGain == null) trackGain = it }
                        "R128_ALBUM_GAIN" -> parseR128Q78Db(value)?.let { if (albumGain == null) albumGain = it }
                    }
                    i += atomLen
                    continue
                }
            } else if (bytes[i + 4] == 't'.code.toByte() && bytes[i + 5] == 'r'.code.toByte() &&
                bytes[i + 6] == 'k'.code.toByte() && bytes[i + 7] == 'n'.code.toByte()
            ) {
                val atomLen = u32Be(bytes, i)
                if (atomLen in 24..64 && i + 20 <= bytes.size) {
                    val num = ((bytes[i + 18].toInt() and 0xFF) shl 8) or (bytes[i + 19].toInt() and 0xFF)
                    if (num > 0) trackNum = num
                }
            } else if (bytes[i + 4] == 'd'.code.toByte() && bytes[i + 5] == 'i'.code.toByte() &&
                bytes[i + 6] == 's'.code.toByte() && bytes[i + 7] == 'k'.code.toByte()
            ) {
                val atomLen = u32Be(bytes, i)
                if (atomLen in 22..64 && i + 20 <= bytes.size) {
                    val num = ((bytes[i + 18].toInt() and 0xFF) shl 8) or (bytes[i + 19].toInt() and 0xFF)
                    if (num > 0) discNum = num
                }
            } else if (bytes[i + 4] == 'a'.code.toByte() && bytes[i + 5] == 'A'.code.toByte() &&
                bytes[i + 6] == 'R'.code.toByte() && bytes[i + 7] == 'T'.code.toByte()
            ) {
                val atomLen = u32Be(bytes, i)
                if (atomLen in 24..512 && i + atomLen <= bytes.size) {
                    val dataLen = u32Be(bytes, i + 8)
                    if (dataLen in 17..atomLen - 8) {
                        val s = String(bytes, i + 24, dataLen - 16, Charsets.UTF_8).trim()
                        if (s.isNotBlank()) albumArtist = s
                    }
                }
            }
            i++
        }

        if (trackGain == null && albumGain == null) {
            val fallback = scanAsciiTags(bytes)
            trackGain = fallback.trackGainDb
            trackPeak = fallback.trackPeak
            albumGain = fallback.albumGainDb
            albumPeak = fallback.albumPeak
        }
        return ReplayGainTags(trackGain, trackPeak, albumGain, albumPeak, albumArtist, trackNum, discNum)
    }

    fun scanAsciiTags(bytes: ByteArray): ReplayGainTags {
        val text = String(bytes, 0, bytes.size, Charsets.ISO_8859_1)
        val tgRegex = Regex("""REPLAYGAIN_TRACK_GAIN[\u0000=:\s]+([+\-]?\d+(?:\.\d+)?)\s*(?:dB)?""", RegexOption.IGNORE_CASE)
        val tpRegex = Regex("""REPLAYGAIN_TRACK_PEAK[\u0000=:\s]+(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
        val agRegex = Regex("""REPLAYGAIN_ALBUM_GAIN[\u0000=:\s]+([+\-]?\d+(?:\.\d+)?)\s*(?:dB)?""", RegexOption.IGNORE_CASE)
        val apRegex = Regex("""REPLAYGAIN_ALBUM_PEAK[\u0000=:\s]+(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
        val r128TgRegex = Regex("""R128_TRACK_GAIN[\u0000=:\s]+([+\-]?\d+)""", RegexOption.IGNORE_CASE)
        val r128AgRegex = Regex("""R128_ALBUM_GAIN[\u0000=:\s]+([+\-]?\d+)""", RegexOption.IGNORE_CASE)

        val tg = tgRegex.find(text)?.groupValues?.getOrNull(1)?.let(::parseGainDbValue)
            ?: r128TgRegex.find(text)?.groupValues?.getOrNull(1)?.let(::parseR128Q78Db)
        val tp = tpRegex.find(text)?.groupValues?.getOrNull(1)?.let(::parsePeakValue)
        val ag = agRegex.find(text)?.groupValues?.getOrNull(1)?.let(::parseGainDbValue)
            ?: r128AgRegex.find(text)?.groupValues?.getOrNull(1)?.let(::parseR128Q78Db)
        val ap = apRegex.find(text)?.groupValues?.getOrNull(1)?.let(::parsePeakValue)
        return ReplayGainTags(tg, tp, ag, ap)
    }

    fun resolveReplayGainDbAndPeak(
        mode: ReplayGainMode,
        trackGainDb: Float?,
        trackPeak: Float?,
        albumGainDb: Float?,
        albumPeak: Float?,
        isAlbumSequence: Boolean
    ): Pair<Float?, Float?> = when (mode) {
        ReplayGainMode.Off -> null to null
        ReplayGainMode.Track -> (trackGainDb ?: albumGainDb) to (trackPeak ?: albumPeak)
        ReplayGainMode.Album -> (albumGainDb ?: trackGainDb) to (albumPeak ?: trackPeak)
        ReplayGainMode.Smart -> if (isAlbumSequence && albumGainDb != null) {
            albumGainDb to (albumPeak ?: trackPeak)
        } else {
            (trackGainDb ?: albumGainDb) to (trackPeak ?: albumPeak)
        }
    }

    fun computeLinearMultiplier(
        gainDb: Float?,
        peak: Float?,
        preampDb: Float,
        preventClipping: Boolean = true
    ): Float {
        if (gainDb == null) return 1f
        val totalDb = gainDb + preampDb
        var target = if (abs(totalDb) > 0.05f) 10.0.pow(totalDb / 20.0).toFloat() else 1f
        if (preventClipping && peak != null && peak > 0f && target * peak > 0.99f) {
            target = 0.99f / peak
        }
        return target
    }

    private fun decodeId3Txxx(bytes: ByteArray, start: Int, len: Int): Pair<String, String>? {
        if (len < 2 || start + len > bytes.size) return null
        val enc = bytes[start].toInt() and 0xFF
        val data = bytes.copyOfRange(start + 1, start + len)
        return when (enc) {
            0 -> splitNullTerminatedSingleByte(data, Charsets.ISO_8859_1)
            1 -> splitNullTerminatedUtf16(data, defaultBigEndian = false)
            2 -> splitNullTerminatedUtf16(data, defaultBigEndian = true)
            else -> splitNullTerminatedSingleByte(data, Charsets.UTF_8)
        }
    }

    private fun decodeId3Text(bytes: ByteArray, start: Int, len: Int): String? {
        if (len < 2 || start + len > bytes.size) return null
        val enc = bytes[start].toInt() and 0xFF
        val data = bytes.copyOfRange(start + 1, start + len)
        return when (enc) {
            0 -> String(data, Charsets.ISO_8859_1)
            1 -> decodeUtf16WithBom(data, 0, data.size, defaultBigEndian = false)
            2 -> String(data, Charsets.UTF_16BE)
            else -> String(data, Charsets.UTF_8)
        }.trimEnd('\u0000').trim()
    }

    private fun splitNullTerminatedSingleByte(data: ByteArray, charset: Charset): Pair<String, String>? {
        val nul = data.indexOf(0.toByte())
        if (nul < 0) return null
        val desc = String(data, 0, nul, charset)
        val valStart = (nul + 1).coerceAtMost(data.size)
        val value = String(data, valStart, data.size - valStart, charset).trimEnd('\u0000')
        return desc to value
    }

    private fun splitNullTerminatedUtf16(data: ByteArray, defaultBigEndian: Boolean): Pair<String, String>? {
        var i = 0
        var sep = -1
        while (i + 1 < data.size) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0) {
                sep = i
                break
            }
            i += 2
        }
        if (sep < 0) return null
        val desc = decodeUtf16WithBom(data, 0, sep, defaultBigEndian)
        val valStart = (sep + 2).coerceAtMost(data.size)
        val value = decodeUtf16WithBom(data, valStart, data.size - valStart, defaultBigEndian)
            .trimEnd('\u0000')
        return desc to value
    }

    private fun decodeUtf16WithBom(data: ByteArray, off: Int, len: Int, defaultBigEndian: Boolean): String {
        if (len <= 0) return ""
        return if (len >= 2 && data[off] == 0xFF.toByte() && data[off + 1] == 0xFE.toByte()) {
            String(data, off + 2, len - 2, Charsets.UTF_16LE)
        } else if (len >= 2 && data[off] == 0xFE.toByte() && data[off + 1] == 0xFF.toByte()) {
            String(data, off + 2, len - 2, Charsets.UTF_16BE)
        } else {
            String(data, off, len, if (defaultBigEndian) Charsets.UTF_16BE else Charsets.UTF_16LE)
        }
    }

    fun parseGainDbValue(raw: String): Float? {
        val cleaned = raw.replace("dB", "", ignoreCase = true).replace("+", "").trim()
        return cleaned.toFloatOrNull()?.coerceIn(-24f, 24f)
    }

    fun parsePeakValue(raw: String): Float? =
        raw.trim().toFloatOrNull()?.takeIf { it > 0f && it <= 4f }

    fun parseR128Q78Db(raw: String): Float? {
        val q78 = raw.trim().toIntOrNull() ?: return null
        // RFC 7845: R128_*_GAIN is relative to -23 LUFS; ReplayGain2 standard is -18 LUFS (+5.0 dB)
        return ((q78 / 256.0f) + 5.0f).coerceIn(-24f, 24f)
    }

    private fun parseSlashInt(raw: String): Int? =
        raw.trim().substringBefore('/').toIntOrNull()?.coerceAtLeast(0)

    private fun syncSafeInt(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0x7F) shl 21) or
            ((b[off + 1].toInt() and 0x7F) shl 14) or
            ((b[off + 2].toInt() and 0x7F) shl 7) or
            (b[off + 3].toInt() and 0x7F)

    private fun u32Be(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 24) or
            ((b[off + 1].toInt() and 0xFF) shl 16) or
            ((b[off + 2].toInt() and 0xFF) shl 8) or
            (b[off + 3].toInt() and 0xFF)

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
}
