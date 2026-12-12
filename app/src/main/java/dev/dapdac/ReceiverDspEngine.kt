package dev.dapdac

import android.content.Context
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.tanh

object ReceiverDspConstants {
    val GEQ_32_BANDS_HZ = floatArrayOf(
        16f, 20f, 25f, 31.5f, 40f, 50f, 63f, 80f,
        100f, 125f, 160f, 200f, 250f, 315f, 400f, 500f,
        630f, 800f, 1000f, 1250f, 1600f, 2000f, 2500f, 3150f,
        4000f, 5000f, 6300f, 8000f, 10000f, 12500f, 16000f, 20000f
    )

    fun formatBandLabel(hz: Float): String = when {
        hz >= 1000f && hz % 1000f == 0f -> "${(hz / 1000f).toInt()}k"
        hz >= 1000f -> "${hz / 1000f}k"
        hz % 1f == 0f -> "${hz.toInt()}"
        else -> "$hz"
    }
}

class ReceiverDspEngine {
    private class StereoBiquadState(val c: BiquadCoeffs) {
        var lX1 = 0.0; var lX2 = 0.0; var lY1 = 0.0; var lY2 = 0.0
        var rX1 = 0.0; var rX2 = 0.0; var rY1 = 0.0; var rY2 = 0.0
    }

    private var cachedVersion = -1
    private var cachedRate = 0
    private var cachedBiquads: List<BiquadCoeffs> = emptyList()
    private var stages: List<StereoBiquadState> = emptyList()
    private var preampGain = 1.0f
    private var crossfeedMix = 0.0f
    private var crossfeedLpCoeff = 0.1f
    private var crossLpL = 0.0
    private var crossLpR = 0.0
    private var curLGain = 1.0
    private var curRGain = 1.0
    private var gainInitialized = false

    companion object {
        fun isAnyDspActive(): Boolean {
            if (Bus.rxDspBypassTemp) return false
            if (Bus.rxMono || abs(Bus.rxBalance) > 0.02f) return true
            if (Bus.rxCrossfeedPct >= 0.5f) return true
            if (!Bus.rxDspEnabled) return false
            if (abs(Bus.rxPreampDb) > 0.05f) return true
            return when (Bus.rxEqMode) {
                EqMode.GEQ_32 -> Bus.rxGeqBandsDb.any { abs(it) > 0.05f }
                EqMode.PEQ -> Bus.rxPeqFilters.any { it.enabled && abs(it.gainDb) > 0.05f }
            }
        }

        fun currentEffectiveBiquads(sampleRate: Int = 48000): List<BiquadCoeffs> {
            if (Bus.rxDspBypassTemp || !Bus.rxDspEnabled) return emptyList()
            val out = ArrayList<BiquadCoeffs>()
            when (Bus.rxEqMode) {
                EqMode.GEQ_32 -> {
                    for (i in 0 until 32) {
                        val gain = Bus.rxGeqBandsDb.getOrElse(i) { 0f }
                        if (abs(gain) >= 0.05f) {
                            SquigLinkParser.designBiquad(
                                type = "PK",
                                fcHz = ReceiverDspConstants.GEQ_32_BANDS_HZ[i],
                                gainDb = gain,
                                q = 4.31f,
                                sampleRate = sampleRate
                            )?.let(out::add)
                        }
                    }
                }
                EqMode.PEQ -> {
                    for (f in Bus.rxPeqFilters.toList()) {
                        if (f.enabled && abs(f.gainDb) >= 0.05f) {
                            SquigLinkParser.designBiquad(f.type, f.fcHz, f.gainDb, f.q, sampleRate)?.let(out::add)
                        }
                    }
                }
            }
            return out
        }

        fun effectivePreampDb(sampleRate: Int = 48000): Float {
            if (Bus.rxDspBypassTemp || !Bus.rxDspEnabled) return 0f
            var pre = Bus.rxPreampDb
            if (Bus.rxAutoHeadroom) {
                val bqs = currentEffectiveBiquads(sampleRate)
                if (bqs.isNotEmpty()) {
                    val grid = FloatArray(24) { idx -> (20.0 * 1000.0.pow(idx / 23.0)).toFloat() }
                    val curve = SquigLinkParser.evaluateCompositeCurveDb(grid, sampleRate, pre, bqs)
                    val maxBoost = curve.maxOrNull() ?: pre
                    if (maxBoost > 0f) {
                        pre -= maxBoost
                    }
                }
            }
            return pre.coerceIn(-24f, 6f)
        }
    }

    private fun syncConfig(sampleRate: Int) {
        val ver = Bus.rxDspVersion
        if (ver == cachedVersion && sampleRate == cachedRate) return
        val rateChanged = sampleRate != cachedRate
        cachedVersion = ver
        cachedRate = sampleRate
        val bqs = currentEffectiveBiquads(sampleRate)
        if (rateChanged || bqs != cachedBiquads) {
            cachedBiquads = bqs
            stages = bqs.map { StereoBiquadState(it) }
        }
        val preDb = effectivePreampDb(sampleRate)
        preampGain = 10.0.pow(preDb / 20.0).toFloat()
        crossfeedMix = (Bus.rxCrossfeedPct / 100f).coerceIn(0f, 1f) * 0.38f
        val cutHz = 700.0
        crossfeedLpCoeff = (1.0 - exp(-2.0 * PI * cutHz / sampleRate.toDouble())).toFloat()
        if (rateChanged || crossfeedMix <= 0.001f) {
            crossLpL = 0.0
            crossLpR = 0.0
        }
    }

    fun processStereoFloat(interleaved: FloatArray, floatCount: Int, sampleRate: Int) {
        syncConfig(sampleRate)
        val mono = Bus.rxMono
        val bal = Bus.rxBalance.coerceIn(-1f, 1f)
        val targetLGain = ((if (bal > 0f) 1f - bal else 1f) * preampGain).toDouble()
        val targetRGain = ((if (bal < 0f) 1f + bal else 1f) * preampGain).toDouble()
        if (!gainInitialized) {
            curLGain = targetLGain
            curRGain = targetRGain
            gainInitialized = true
        }
        val gainSmoothCoeff = 1.0 - exp(-1.0 / (0.018 * sampleRate.coerceAtLeast(8000)))
        val hasStages = stages.isNotEmpty()
        val hasCross = crossfeedMix > 0.001f

        var i = 0
        while (i + 1 < floatCount) {
            curLGain += gainSmoothCoeff * (targetLGain - curLGain)
            curRGain += gainSmoothCoeff * (targetRGain - curRGain)

            var l = interleaved[i].toDouble()
            var r = interleaved[i + 1].toDouble()

            if (hasStages) {
                for (st in stages) {
                    val c = st.c
                    val yl = c.b0 * l + c.b1 * st.lX1 + c.b2 * st.lX2 - c.a1 * st.lY1 - c.a2 * st.lY2
                    st.lX2 = st.lX1; st.lX1 = l; st.lY2 = st.lY1; st.lY1 = yl
                    l = yl

                    val yr = c.b0 * r + c.b1 * st.rX1 + c.b2 * st.rX2 - c.a1 * st.rY1 - c.a2 * st.rY2
                    st.rX2 = st.rX1; st.rX1 = r; st.rY2 = st.rY1; st.rY1 = yr
                    r = yr
                }
            }

            if (hasCross) {
                crossLpL += crossfeedLpCoeff * (l - crossLpL)
                crossLpR += crossfeedLpCoeff * (r - crossLpR)
                val mix = crossfeedMix.toDouble()
                val direct = 1.0 - mix * 0.5
                val nl = l * direct + crossLpR * mix
                val nr = r * direct + crossLpL * mix
                l = nl
                r = nr
            }

            if (mono) {
                val m = (l + r) * 0.5
                l = m
                r = m
            }

            l *= curLGain
            r *= curRGain

            interleaved[i] = if (l > 0.99 || l < -0.99) tanh(l).toFloat() else l.toFloat()
            interleaved[i + 1] = if (r > 0.99 || r < -0.99) tanh(r).toFloat() else r.toFloat()
            i += 2
        }
    }
}

object DacProfileManager {
    fun currentSnapshot(): DacDspProfile = DacDspProfile(
        eqEnabled = Bus.rxDspEnabled,
        eqMode = Bus.rxEqMode,
        preampDb = Bus.rxPreampDb,
        autoHeadroom = Bus.rxAutoHeadroom,
        crossfeedPct = Bus.rxCrossfeedPct,
        geqBandsDb = Bus.rxGeqBandsDb.toList(),
        peqName = Bus.rxPeqProfileName,
        peqFilters = Bus.rxPeqFilters.toList()
    )

    fun saveForActiveDevice(ctx: Context) {
        val key = Bus.rxActiveOutputKey
        if (key.isBlank()) return
        Prefs.saveDacProfile(ctx, key, currentSnapshot())
    }

    fun onOutputDeviceActivated(ctx: Context, deviceKey: String) {
        if (!Bus.rxAutoDacProfile || deviceKey.isBlank()) return
        val saved = Prefs.loadDacProfile(ctx, deviceKey) ?: return
        Bus.rxDspEnabled = saved.eqEnabled
        Bus.rxEqMode = saved.eqMode
        Bus.rxPreampDb = saved.preampDb
        Bus.rxAutoHeadroom = saved.autoHeadroom
        Bus.rxCrossfeedPct = saved.crossfeedPct
        for (i in 0 until 32) {
            Bus.rxGeqBandsDb[i] = saved.geqBandsDb.getOrElse(i) { 0f }
        }
        Bus.rxPeqProfileName = saved.peqName
        Bus.rxPeqFilters.clear()
        Bus.rxPeqFilters.addAll(saved.peqFilters)
        Bus.rxDspVersion++
    }
}
