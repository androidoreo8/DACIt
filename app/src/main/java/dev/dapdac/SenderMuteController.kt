package dev.dapdac

import android.content.Context
import android.media.AudioManager
import android.media.audiofx.DynamicsProcessing
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

class SenderMuteController(private val ctx: Context) {
    private val stateLock = Any()
    private val muteEffects = ConcurrentHashMap<Int, DynamicsProcessing>()
    private val knownSessions = ConcurrentHashMap<Int, String>()
    @Volatile private var poller: Thread? = null
    @Volatile private var lastMuteEnabled = false
    @Volatile private var lastMuteMode = MuteMode.SessionAndMinVol
    @Volatile private var preMuteVolume: Int = -1

    fun start(isRunning: () -> Boolean) {
        synchronized(stateLock) {
            lastMuteEnabled = Bus.mute
            lastMuteMode = Bus.muteMode
            val am = runCatching { ctx.getSystemService(AudioManager::class.java) }.getOrNull()
            preMuteVolume = runCatching { am?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: -1 }.getOrDefault(-1)
            if (Bus.mute) {
                applyCurrentMuteMode()
                try { MediaControlListener.muteCurrentSession(ctx, this) } catch (_: Throwable) {}
            }
            if (poller != null) return
            poller = thread(name = "mute-poller") {
                while (isRunning() && !Thread.currentThread().isInterrupted) {
                    try {
                        val curMute = Bus.mute
                        val curMode = Bus.muteMode
                        synchronized(stateLock) {
                            if (curMute) {
                                val switchedModes = !lastMuteEnabled || lastMuteMode != curMode
                                if (switchedModes) {
                                    if (knownSessions.isNotEmpty()) {
                                        knownSessions.forEach { (sid, pkg) -> attachSessionEffect(sid, pkg) }
                                    } else {
                                        try { MediaControlListener.muteCurrentSession(ctx, this@SenderMuteController) } catch (_: Throwable) {}
                                    }
                                }
                                if (curMode == MuteMode.StrictZeroSessionOnly && muteEffects.isEmpty()) {
                                    try { MediaControlListener.muteCurrentSession(ctx, this@SenderMuteController) } catch (_: Throwable) {}
                                }
                                applyCurrentMuteMode()
                            } else if (lastMuteEnabled) {
                                // Only release per-session effects; never restore loud phone volume automatically
                                releaseEffect()
                            }
                            lastMuteEnabled = curMute
                            lastMuteMode = curMode
                        }
                    } catch (_: InterruptedException) {
                        return@thread
                    } catch (_: Throwable) {}
                    try { Thread.sleep(100) } catch (_: InterruptedException) { return@thread }
                }
            }
        }
    }

    fun applyCurrentMuteMode() {
        if (!Bus.mute) return
        val mode = Bus.muteMode
        if (mode == MuteMode.SessionOnly || mode == MuteMode.StrictZeroSessionOnly) return
        try {
            val am = ctx.getSystemService(AudioManager::class.java)
            val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            val targetMax = if (mode == MuteMode.StrictZero) 0 else 1
            if (cur > targetMax) {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, targetMax, 0)
            }
        } catch (t: Throwable) {
            logCrash(ctx, t)
        }
    }

    fun attachSessionEffect(sessionId: Int, pkg: String) {
        if (sessionId == 0) return
        knownSessions[sessionId] = pkg
        if (!Bus.mute) return
        if (muteEffects.containsKey(sessionId)) return
        try {
            val cfgBuilder = DynamicsProcessing.Config.Builder(
                DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                2, true, 0, true, 0, true, 0, true
            ).setInputGainAllChannelsTo(-200f)

            if (Bus.muteMode == MuteMode.StrictZeroSessionOnly) {
                val limiter = DynamicsProcessing.Limiter(
                    true, true, 0, 1f, 50f, 100f, -100f, 0f
                )
                cfgBuilder.setLimiterAllChannelsTo(limiter)
            }

            val dp = DynamicsProcessing(0, sessionId, cfgBuilder.build())
            dp.enabled = true
            muteEffects[sessionId] = dp
        } catch (_: Throwable) {
            muteEffects.remove(sessionId)?.let {
                try { it.release() } catch (_: Throwable) {}
            }
        }
    }

    fun releaseEffect() {
        val entries = muteEffects.values.toList()
        muteEffects.clear()
        for (dp in entries) {
            try { dp.release() } catch (_: Throwable) {}
        }
    }

    fun stop(cleanStop: Boolean = false) {
        synchronized(stateLock) {
            try { poller?.interrupt() } catch (_: Throwable) {}
            poller = null
            releaseEffect()
            knownSessions.clear()
            // Restore only if user explicitly enabled clean-stop restore AND stop was deliberate.
            if (cleanStop && Bus.txRestoreVolumeOnStop && Bus.mute && preMuteVolume >= 0) {
                runCatching {
                    val am = ctx.getSystemService(AudioManager::class.java)
                    if (!am.isVolumeFixed) {
                        am.setStreamVolume(AudioManager.STREAM_MUSIC, preMuteVolume, 0)
                    }
                }
            }
            preMuteVolume = -1
        }
    }
}
