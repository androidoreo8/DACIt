package dev.dapdac

import android.content.Context
import android.media.AudioManager
import android.media.audiofx.DynamicsProcessing
import kotlin.concurrent.thread

class SenderMuteController(private val ctx: Context) {
    private var prevVol = -1
    private var mutedByUs = false
    private var muteEffect: DynamicsProcessing? = null
    private var effectSession = 0
    private var lastKnownSessionId = 0
    private var lastKnownPkg = ""
    @Volatile private var poller: Thread? = null
    @Volatile private var lastMuteEnabled = false
    @Volatile private var lastMuteMode = MuteMode.SessionAndMinVol

    fun start(isRunning: () -> Boolean) {
        lastMuteEnabled = Bus.mute
        lastMuteMode = Bus.muteMode
        if (Bus.mute) {
            applyCurrentMuteMode()
            try { MediaControlListener.muteCurrentSession(ctx, this) } catch (_: Throwable) {}
        }
        if (poller != null) return
        poller = thread(name = "mute-poller") {
            while (isRunning()) {
                try {
                    val curMute = Bus.mute
                    val curMode = Bus.muteMode
                    if (curMute) {
                        if (!lastMuteEnabled || (lastMuteMode != MuteMode.SessionOnly && curMode == MuteMode.SessionOnly)) {
                            if (curMode == MuteMode.SessionOnly) restoreVolume()
                            if (lastKnownSessionId != 0 && muteEffect == null) {
                                attachSessionEffect(lastKnownSessionId, lastKnownPkg)
                            } else {
                                try { MediaControlListener.muteCurrentSession(ctx, this) } catch (_: Throwable) {}
                            }
                        }
                        applyCurrentMuteMode()
                    } else if (lastMuteEnabled) {
                        restoreVolume()
                        releaseEffect()
                    }
                    lastMuteEnabled = curMute
                    lastMuteMode = curMode
                } catch (_: InterruptedException) {
                    return@thread
                } catch (_: Throwable) {}
                try { Thread.sleep(100) } catch (_: InterruptedException) { return@thread }
            }
        }
    }

    fun applyCurrentMuteMode() {
        if (!Bus.mute) return
        val mode = Bus.muteMode
        if (mode == MuteMode.SessionOnly) return
        try {
            val am = ctx.getSystemService(AudioManager::class.java)
            val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            if (!mutedByUs) {
                prevVol = cur
                mutedByUs = true
            }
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
        lastKnownSessionId = sessionId
        lastKnownPkg = pkg
        if (!Bus.mute) return
        if (effectSession == sessionId && muteEffect != null) return
        try {
            releaseEffect()
            val cfg = DynamicsProcessing.Config.Builder(
                DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                2, true, 0, true, 0, true, 0, true
            ).setInputGainAllChannelsTo(-200f).build()
            val dp = DynamicsProcessing(0, sessionId, cfg)
            dp.enabled = true
            muteEffect = dp
            effectSession = sessionId
        } catch (_: Throwable) {
            releaseEffect()
        }
    }

    fun releaseEffect() {
        try { muteEffect?.release() } catch (_: Throwable) {}
        muteEffect = null
        effectSession = 0
    }

    fun restoreVolume() {
        if (mutedByUs && prevVol >= 0) {
            try {
                ctx.getSystemService(AudioManager::class.java)
                    .setStreamVolume(AudioManager.STREAM_MUSIC, prevVol, 0)
            } catch (_: Throwable) {}
        }
        mutedByUs = false
    }

    fun stop() {
        try { poller?.interrupt() } catch (_: Throwable) {}
        poller = null
        releaseEffect()
        restoreVolume()
    }
}
