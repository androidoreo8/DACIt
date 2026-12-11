package dev.dapdac

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

data class ParsedSquigPeq(
    val preampDb: Float,
    val filters: List<PeqFilterSpec>
)

data class BiquadCoeffs(
    val b0: Double,
    val b1: Double,
    val b2: Double,
    val a1: Double,
    val a2: Double
) {
    fun magnitudeDbAt(freqHz: Double, sampleRate: Int): Double {
        val w = 2.0 * PI * freqHz / sampleRate.toDouble()
        val cosW = cos(w)
        val sinW = sin(w)
        val cos2W = cos(2.0 * w)
        val sin2W = sin(2.0 * w)
        val numRe = b0 + b1 * cosW + b2 * cos2W
        val numIm = -(b1 * sinW + b2 * sin2W)
        val denRe = 1.0 + a1 * cosW + a2 * cos2W
        val denIm = -(a1 * sinW + a2 * sin2W)
        val numMagSq = numRe * numRe + numIm * numIm
        val denMagSq = (denRe * denRe + denIm * denIm).coerceAtLeast(1e-24)
        return 10.0 * log10((numMagSq / denMagSq).coerceAtLeast(1e-12))
    }
}

object SquigLinkParser {
    private val preampRegex = Regex("""(?i)preamp\s*:\s*([+-]?\d+(?:[.,]\d+)?)\s*(?:db)?""")
    private val filterHeaderRegex = Regex("""(?i)^filter(?:\s+\d+)?\s*:\s*(on|off)\s+([a-z0-9_]+)\s+(.+)$""")
    private val fcRegex = Regex("""(?i)fc\s+(\d+(?:[.,]\d+)?)\s*(?:hz)?""")
    private val gainRegex = Regex("""(?i)gain\s+([+-]?\d+(?:[.,]\d+)?)\s*(?:db)?""")
    private val qRegex = Regex("""(?i)\bq\s+(\d+(?:[.,]\d+)?)""")

    fun parse(raw: String): ParsedSquigPeq? {
        if (raw.isBlank()) return null
        var preamp = 0f
        var foundAnything = false
        val filters = ArrayList<PeqFilterSpec>()

        for (rawLine in raw.lineSequence()) {
            val line = rawLine.substringBefore("#").trim()
            if (line.isBlank()) continue

            val preMatch = preampRegex.find(line)
            if (preMatch != null) {
                preamp = preMatch.groupValues[1].replace(',', '.').toFloatOrNull()?.coerceIn(-18f, 6f) ?: 0f
                foundAnything = true
                continue
            }

            val fMatch = filterHeaderRegex.find(line) ?: continue
            val isOn = fMatch.groupValues[1].equals("ON", ignoreCase = true)
            val rawType = fMatch.groupValues[2].uppercase()
            val normType = when {
                rawType.startsWith("LS") -> "LSC"
                rawType.startsWith("HS") -> "HSC"
                rawType == "PK" || rawType == "PEQ" || rawType == "NONE" -> "PK"
                else -> "PK"
            }
            val rest = fMatch.groupValues[3]
            val fc = fcRegex.find(rest)?.groupValues?.get(1)?.replace(',', '.')?.toFloatOrNull() ?: continue
            val gain = gainRegex.find(rest)?.groupValues?.get(1)?.replace(',', '.')?.toFloatOrNull() ?: 0f
            val defaultQ = if (normType == "PK") 1.41f else 0.707f
            val q = qRegex.find(rest)?.groupValues?.get(1)?.replace(',', '.')?.toFloatOrNull() ?: defaultQ

            filters.add(
                PeqFilterSpec(
                    enabled = isOn,
                    type = normType,
                    fcHz = fc.coerceIn(10f, 22000f),
                    gainDb = gain.coerceIn(-18f, 18f),
                    q = q.coerceIn(0.1f, 12f)
                )
            )
            foundAnything = true
            if (filters.size >= 32) break
        }

        return if (foundAnything) ParsedSquigPeq(preamp, filters) else null
    }

    fun exportText(preampDb: Float, filters: List<PeqFilterSpec>): String = buildString {
        appendLine("Preamp: ${"%.1f".format(java.util.Locale.US, preampDb)} dB")
        filters.forEachIndexed { idx, f ->
            val state = if (f.enabled) "ON" else "OFF"
            appendLine(
                "Filter ${idx + 1}: $state ${f.type} Fc ${f.fcHz.toInt()} Hz Gain ${
                    "%.1f".format(java.util.Locale.US, f.gainDb)
                } dB Q ${"%.3f".format(java.util.Locale.US, f.q)}"
            )
        }
    }

    fun designBiquad(type: String, fcHz: Float, gainDb: Float, q: Float, sampleRate: Int): BiquadCoeffs? {
        val nyquist = sampleRate * 0.49
        val fc = fcHz.toDouble().coerceIn(10.0, nyquist)
        if (kotlin.math.abs(gainDb) < 0.01f) return null
        val a = 10.0.pow(gainDb / 40.0)
        val w0 = 2.0 * PI * fc / sampleRate.toDouble()
        val cosW0 = cos(w0)
        val sinW0 = sin(w0)
        val qClamped = q.toDouble().coerceIn(0.1, 16.0)
        val alpha = sinW0 / (2.0 * qClamped)

        var b0 = 1.0
        var b1 = 0.0
        var b2 = 0.0
        var a0 = 1.0
        var a1 = 0.0
        var a2 = 0.0

        when (type) {
            "LSC" -> {
                val twoSqrtAAlpha = 2.0 * sqrt(a) * sinW0 / (2.0 * qClamped)
                b0 = a * ((a + 1.0) - (a - 1.0) * cosW0 + twoSqrtAAlpha)
                b1 = 2.0 * a * ((a - 1.0) - (a + 1.0) * cosW0)
                b2 = a * ((a + 1.0) - (a - 1.0) * cosW0 - twoSqrtAAlpha)
                a0 = (a + 1.0) + (a - 1.0) * cosW0 + twoSqrtAAlpha
                a1 = -2.0 * ((a - 1.0) + (a + 1.0) * cosW0)
                a2 = (a + 1.0) + (a - 1.0) * cosW0 - twoSqrtAAlpha
            }
            "HSC" -> {
                val twoSqrtAAlpha = 2.0 * sqrt(a) * sinW0 / (2.0 * qClamped)
                b0 = a * ((a + 1.0) + (a - 1.0) * cosW0 + twoSqrtAAlpha)
                b1 = -2.0 * a * ((a - 1.0) + (a + 1.0) * cosW0)
                b2 = a * ((a + 1.0) + (a - 1.0) * cosW0 - twoSqrtAAlpha)
                a0 = (a + 1.0) - (a - 1.0) * cosW0 + twoSqrtAAlpha
                a1 = 2.0 * ((a - 1.0) - (a + 1.0) * cosW0)
                a2 = (a + 1.0) - (a - 1.0) * cosW0 - twoSqrtAAlpha
            }
            else -> { // PK peaking
                b0 = 1.0 + alpha * a
                b1 = -2.0 * cosW0
                b2 = 1.0 - alpha * a
                a0 = 1.0 + alpha / a
                a1 = -2.0 * cosW0
                a2 = 1.0 - alpha / a
            }
        }
        return BiquadCoeffs(b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0)
    }

    fun evaluateCompositeCurveDb(
        freqsHz: FloatArray,
        sampleRate: Int,
        preampDb: Float,
        biquads: List<BiquadCoeffs>
    ): FloatArray {
        val out = FloatArray(freqsHz.size)
        for (i in freqsHz.indices) {
            var sum = preampDb.toDouble()
            val f = freqsHz[i].toDouble()
            for (bq in biquads) {
                sum += bq.magnitudeDbAt(f, sampleRate)
            }
            out[i] = sum.toFloat().coerceIn(-24f, 24f)
        }
        return out
    }
}
