package dev.dapdac

import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

const val CMD_EXT_PREFIX = 0xF0
const val EXT_META = 0x01
const val EXT_ART = 0x02
const val EXT_SEEK_POS = 0x03
const val EXT_PING = 0x04
const val EXT_PONG = 0x05
const val EXT_SIGNAL_PATH = 0x06
const val EXT_CAPABILITIES = 0x07
const val EXT_RATE_NEGOTIATE = 0x08
const val EXT_CLOCK_SYNC = 0x09
const val EXT_CODEC_CONFIG = 0x0A

data class CodecConfigPayload(
    val encodingCode: Int,
    val sampleRateHz: Int,
    val channels: Int,
    val csd0: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CodecConfigPayload) return false
        return encodingCode == other.encodingCode &&
            sampleRateHz == other.sampleRateHz &&
            channels == other.channels &&
            csd0.contentEquals(other.csd0)
    }

    override fun hashCode(): Int {
        var result = encodingCode
        result = 31 * result + sampleRateHz
        result = 31 * result + channels
        result = 31 * result + csd0.contentHashCode()
        return result
    }
}

data class ParsedMetaPayload(
    val title: String,
    val artist: String,
    val album: String,
    val sourceLabel: String,
    val durationMs: Long,
    val positionMs: Long,
    val isPlaying: Boolean,
    val artHash: String
)

data class SignalPathPayload(
    val bitPerfectTx: Boolean = false,
    val sourceKind: String = "SystemAudio",
    val rateHz: Int = 48000,
    val bitDepth: Int = 16,
    val reason: String = ""
)

data class CapabilitiesPayload(
    val os: String = "Android",
    val maxRateHz: Int = 192000,
    val supportedRates: List<Int> = listOf(44100, 48000, 88200, 96000, 176400, 192000),
    val supportsBitPerfect: Boolean = false,
    val supportsUacControl: Boolean = false,
    val supportsDop: Boolean = false,
    val activeOutLabel: String = ""
)

data class RateNegotiatePayload(
    val requestedRateHz: Int,
    val requestedBitDepth: Int,
    val preferDoP: Boolean = false,
    val grantedRateHz: Int = requestedRateHz,
    val reason: String = ""
)

data class ClockSyncPayload(
    val senderClockNs: Long,
    val targetDriftPpm: Float = 0f,
    val nominalRateHz: Int = 48000
)

object ControlEnvelope {
    private const val MAX_EXT_PAYLOAD = 262_144

    fun buildFrame(extType: Int, payload: ByteArray): ByteArray {
        val len = payload.size.coerceAtMost(MAX_EXT_PAYLOAD)
        val out = ByteArray(6 + len)
        out[0] = CMD_EXT_PREFIX.toByte()
        out[1] = (extType and 0xFF).toByte()
        out[2] = (len ushr 24).toByte()
        out[3] = (len ushr 16).toByte()
        out[4] = (len ushr 8).toByte()
        out[5] = len.toByte()
        System.arraycopy(payload, 0, out, 6, len)
        return out
    }

    fun encodeMeta(
        title: String,
        artist: String,
        album: String,
        sourceLabel: String,
        durationMs: Long,
        positionMs: Long,
        isPlaying: Boolean,
        artHash: String
    ): ByteArray {
        val json = JSONObject().apply {
            put("t", title)
            put("ar", artist)
            put("al", album)
            put("src", sourceLabel)
            put("dur", durationMs)
            put("pos", positionMs)
            put("p", isPlaying)
            put("ah", artHash)
        }.toString().toByteArray(Charsets.UTF_8)
        return buildFrame(EXT_META, json)
    }

    fun decodeMeta(payload: ByteArray): ParsedMetaPayload? = runCatching {
        val obj = JSONObject(String(payload, Charsets.UTF_8))
        ParsedMetaPayload(
            title = obj.optString("t", ""),
            artist = obj.optString("ar", ""),
            album = obj.optString("al", ""),
            sourceLabel = obj.optString("src", ""),
            durationMs = obj.optLong("dur", 0L),
            positionMs = obj.optLong("pos", 0L),
            isPlaying = obj.optBoolean("p", false),
            artHash = obj.optString("ah", "")
        )
    }.getOrNull()

    fun encodeArt(artHash: String, webpBytes: ByteArray): ByteArray {
        val hashBytes = artHash.toByteArray(Charsets.UTF_8)
        val payload = ByteArray(2 + hashBytes.size + webpBytes.size)
        payload[0] = ((hashBytes.size ushr 8) and 0xFF).toByte()
        payload[1] = (hashBytes.size and 0xFF).toByte()
        System.arraycopy(hashBytes, 0, payload, 2, hashBytes.size)
        System.arraycopy(webpBytes, 0, payload, 2 + hashBytes.size, webpBytes.size)
        return buildFrame(EXT_ART, payload)
    }

    fun decodeArt(payload: ByteArray): Pair<String, ByteArray>? {
        if (payload.size < 3) return null
        val hashLen = ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
        if (hashLen <= 0 || 2 + hashLen >= payload.size) return null
        val hash = String(payload, 2, hashLen, Charsets.UTF_8)
        val art = payload.copyOfRange(2 + hashLen, payload.size)
        return hash to art
    }

    fun encodeSeekPos(posMs: Long): ByteArray {
        val payload = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(posMs.coerceAtLeast(0L)).array()
        return buildFrame(EXT_SEEK_POS, payload)
    }

    fun decodeSeekPos(payload: ByteArray): Long? {
        if (payload.size < 8) return null
        return ByteBuffer.wrap(payload, 0, 8).order(ByteOrder.BIG_ENDIAN).long
    }

    fun encodePing(txNanos: Long): ByteArray {
        val payload = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(txNanos).array()
        return buildFrame(EXT_PING, payload)
    }

    fun decodePing(payload: ByteArray): Long? {
        if (payload.size < 8) return null
        return ByteBuffer.wrap(payload, 0, 8).order(ByteOrder.BIG_ENDIAN).long
    }

    fun encodePong(txNanos: Long, rxNanos: Long): ByteArray {
        val payload = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
            .putLong(txNanos)
            .putLong(rxNanos)
            .array()
        return buildFrame(EXT_PONG, payload)
    }

    fun decodePong(payload: ByteArray): Pair<Long, Long>? {
        if (payload.size < 16) return null
        val bb = ByteBuffer.wrap(payload, 0, 16).order(ByteOrder.BIG_ENDIAN)
        return bb.long to bb.long
    }

    fun encodeSignalPath(path: SignalPathPayload): ByteArray {
        val json = JSONObject().apply {
            put("bp", path.bitPerfectTx)
            put("sk", path.sourceKind)
            put("sr", path.rateHz)
            put("bd", path.bitDepth)
            put("rs", path.reason)
        }.toString().toByteArray(Charsets.UTF_8)
        return buildFrame(EXT_SIGNAL_PATH, json)
    }

    fun decodeSignalPath(payload: ByteArray): SignalPathPayload? = runCatching {
        val o = JSONObject(String(payload, Charsets.UTF_8))
        SignalPathPayload(
            bitPerfectTx = o.optBoolean("bp", false),
            sourceKind = o.optString("sk", "SystemAudio"),
            rateHz = o.optInt("sr", 48000),
            bitDepth = o.optInt("bd", 16),
            reason = o.optString("rs", "")
        )
    }.getOrNull()

    fun encodeCapabilities(cap: CapabilitiesPayload): ByteArray {
        val ratesArr = org.json.JSONArray()
        cap.supportedRates.forEach { ratesArr.put(it) }
        val json = JSONObject().apply {
            put("os", cap.os)
            put("maxSr", cap.maxRateHz)
            put("rates", ratesArr)
            put("bp", cap.supportsBitPerfect)
            put("uac", cap.supportsUacControl)
            put("dop", cap.supportsDop)
            put("out", cap.activeOutLabel)
        }.toString().toByteArray(Charsets.UTF_8)
        return buildFrame(EXT_CAPABILITIES, json)
    }

    fun decodeCapabilities(payload: ByteArray): CapabilitiesPayload? = runCatching {
        val o = JSONObject(String(payload, Charsets.UTF_8))
        val arr = o.optJSONArray("rates")
        val rates = buildList {
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val v = arr.optInt(i, 0)
                    if (v in 8000..768000) add(v)
                }
            }
        }.ifEmpty { listOf(44100, 48000, 88200, 96000, 176400, 192000) }
        CapabilitiesPayload(
            os = o.optString("os", "Android"),
            maxRateHz = o.optInt("maxSr", rates.maxOrNull() ?: 192000).coerceIn(8000, 768000),
            supportedRates = rates.distinct().sorted(),
            supportsBitPerfect = o.optBoolean("bp", false),
            supportsUacControl = o.optBoolean("uac", false),
            supportsDop = o.optBoolean("dop", false),
            activeOutLabel = o.optString("out", "")
        )
    }.getOrNull()

    fun encodeRateNegotiate(req: RateNegotiatePayload): ByteArray {
        val json = JSONObject().apply {
            put("reqSr", req.requestedRateHz)
            put("reqBd", req.requestedBitDepth)
            put("dop", req.preferDoP)
            put("grSr", req.grantedRateHz)
            put("rs", req.reason)
        }.toString().toByteArray(Charsets.UTF_8)
        return buildFrame(EXT_RATE_NEGOTIATE, json)
    }

    fun decodeRateNegotiate(payload: ByteArray): RateNegotiatePayload? = runCatching {
        val o = JSONObject(String(payload, Charsets.UTF_8))
        RateNegotiatePayload(
            requestedRateHz = o.optInt("reqSr", 48000).coerceIn(8000, 768000),
            requestedBitDepth = o.optInt("reqBd", 16).coerceIn(16, 32),
            preferDoP = o.optBoolean("dop", false),
            grantedRateHz = o.optInt("grSr", o.optInt("reqSr", 48000)).coerceIn(8000, 768000),
            reason = o.optString("rs", "")
        )
    }.getOrNull()

    fun encodeClockSync(sync: ClockSyncPayload): ByteArray {
        val json = JSONObject().apply {
            put("ns", sync.senderClockNs)
            put("ppm", sync.targetDriftPpm.toDouble())
            put("sr", sync.nominalRateHz)
        }.toString().toByteArray(Charsets.UTF_8)
        return buildFrame(EXT_CLOCK_SYNC, json)
    }

    fun decodeClockSync(payload: ByteArray): ClockSyncPayload? = runCatching {
        val o = JSONObject(String(payload, Charsets.UTF_8))
        ClockSyncPayload(
            senderClockNs = o.optLong("ns", 0L),
            targetDriftPpm = o.optDouble("ppm", 0.0).toFloat(),
            nominalRateHz = o.optInt("sr", 48000)
        )
    }.getOrNull()

    fun encodeCodecConfig(cfg: CodecConfigPayload): ByteArray {
        val payload = ByteArray(10 + cfg.csd0.size)
        val bb = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        bb.put(cfg.encodingCode.toByte())
        bb.put(cfg.channels.toByte())
        bb.putInt(cfg.sampleRateHz)
        bb.putInt(cfg.csd0.size)
        bb.put(cfg.csd0)
        return buildFrame(EXT_CODEC_CONFIG, payload)
    }

    fun decodeCodecConfig(payload: ByteArray): CodecConfigPayload? {
        if (payload.size < 10) return null
        val bb = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        val enc = bb.get().toInt() and 0xFF
        val ch = (bb.get().toInt() and 0xFF).coerceIn(1, 2)
        val sr = bb.int.coerceIn(8000, 768000)
        val csdLen = bb.int
        if (csdLen < 0 || 10 + csdLen > payload.size) return null
        val csd = payload.copyOfRange(10, 10 + csdLen)
        return CodecConfigPayload(enc, sr, ch, csd)
    }
}

/**
 * Stateful parser that interleaves single-byte DACIt commands (0x01..0xEF)
 * with length-prefixed 0xF0 extension envelopes without breaking legacy streams.
 */
class ControlStreamParser(
    private val onSingleByte: (Int) -> Unit,
    private val onExtFrame: (type: Int, payload: ByteArray) -> Unit
) {
    private var state = 0 // 0=idle, 1=type, 2..5=len bytes, 6=payload
    private var extType = 0
    private var extLen = 0
    private var payloadBuf = ByteArray(0)
    private var payloadPos = 0

    fun feed(byteVal: Int) {
        val b = byteVal and 0xFF
        when (state) {
            0 -> {
                if (b == CMD_EXT_PREFIX) {
                    state = 1
                } else {
                    onSingleByte(b)
                }
            }
            1 -> {
                extType = b
                extLen = 0
                state = 2
            }
            2, 3, 4 -> {
                extLen = (extLen shl 8) or b
                state++
            }
            5 -> {
                extLen = (extLen shl 8) or b
                if (extLen < 0 || extLen > 262_144) {
                    state = 0
                } else if (extLen == 0) {
                    state = 0
                    onExtFrame(extType, ByteArray(0))
                } else {
                    payloadBuf = ByteArray(extLen)
                    payloadPos = 0
                    state = 6
                }
            }
            6 -> {
                payloadBuf[payloadPos++] = b.toByte()
                if (payloadPos >= extLen) {
                    val doneType = extType
                    val donePayload = payloadBuf
                    payloadBuf = ByteArray(0)
                    state = 0
                    onExtFrame(doneType, donePayload)
                }
            }
        }
    }

    fun feedBytes(bytes: ByteArray, off: Int = 0, len: Int = bytes.size) {
        val end = minOf(bytes.size, off + len)
        for (i in off until end) {
            feed(bytes[i].toInt())
        }
    }
}
