package dev.dapdac

import kotlinx.coroutines.flow.StateFlow

/**
 * Portable audio source contract designed for external music players.
 * Any standalone player can implement [PcmAudioSource] to feed native decoded PCM
 * frames straight into DACIt's wire transports without MediaProjection or Android AudioFlinger resampling.
 */
interface PcmAudioSource {
    val sampleRateHz: Int
    val channelCount: Int
    val bitDepth: Int // 16, 24, or 32 (float PCM)

    /** Fill [outPcmBytes] up to [maxBytes]. Return bytes written, 0 on pause/wait, or -1 on end-of-stream. */
    fun readNextPcmChunk(outPcmBytes: ByteArray, maxBytes: Int): Int

    /** Optional direct seek in milliseconds when Receiver drags the Now Playing scrubber. */
    fun seekToMs(positionMs: Long): Boolean = false

    fun close() {}
}

/**
 * Clean facade for external apps or AI-assisted integrations porting DACIt's core
 * transport, discovery, and audiophile DSP subsystems.
 */
object DacItEngine {
    val rxTelemetry: StateFlow<AudioTelemetrySnapshot> get() = TelemetryStore.rxTelemetry
    val txTelemetry: StateFlow<AudioTelemetrySnapshot> get() = TelemetryStore.txTelemetry
    val rxNowPlaying: StateFlow<NowPlayingSnapshot> get() = TelemetryStore.rxNowPlaying
    val txNowPlaying: StateFlow<NowPlayingSnapshot> get() = TelemetryStore.txNowPlaying

    @Volatile var externalPcmSource: PcmAudioSource? = null

    fun attachExternalPcmSource(source: PcmAudioSource) {
        externalPcmSource = source
    }

    fun clearExternalPcmSource() {
        externalPcmSource?.close()
        externalPcmSource = null
    }

    fun updateNowPlaying(
        title: String,
        artist: String = "",
        album: String = "",
        sourceLabel: String = "Player",
        durationMs: Long = 0L,
        positionMs: Long = 0L,
        isPlaying: Boolean = true,
        artHash: String = ""
    ) {
        TelemetryStore.publishTxNowPlaying(
            NowPlayingSnapshot(
                title = title,
                artist = artist,
                album = album,
                sourceLabel = sourceLabel,
                durationMs = durationMs,
                positionMs = positionMs,
                isPlaying = isPlaying,
                artHash = artHash
            )
        )
    }

    fun importSquigLinkPeq(rawText: String, name: String = "Imported PEQ"): Boolean {
        val parsed = SquigLinkParser.parse(rawText) ?: return false
        Bus.rxPeqProfileName = name
        Bus.rxPreampDb = parsed.preampDb
        Bus.rxPeqFilters.clear()
        Bus.rxPeqFilters.addAll(parsed.filters)
        Bus.rxEqMode = EqMode.PEQ
        Bus.rxDspEnabled = true
        Bus.rxDspVersion++
        return true
    }

    fun setVolumeProtection(
        lockEnabled: Boolean = Bus.rxVolumeLockEnabled,
        capPct: Int = Bus.rxVolumeCapPct
    ) {
        Bus.rxVolumeLockEnabled = lockEnabled
        Bus.rxVolumeCapPct = capPct.coerceIn(10, 100)
    }

    fun setPlugInDefaultVolume(
        enabled: Boolean,
        defaultPct: Int = Bus.rxPlugDefaultVolPct,
        mode: VolumeControlMode = Bus.rxPlugVolMode
    ) {
        Bus.rxPlugDefaultVolEnabled = enabled
        Bus.rxPlugDefaultVolPct = defaultPct.coerceIn(1, 100)
        Bus.rxPlugVolMode = mode
    }

    fun setSoftwareVolumePct(pct: Int) {
        Bus.rxSoftwareVolumePct = pct.coerceIn(0, 100)
    }

    fun exportSettingsJson(ctx: android.content.Context): String = Prefs.exportBackupJson(ctx)

    fun importSettingsJson(ctx: android.content.Context, jsonText: String): Boolean =
        Prefs.importBackupJson(ctx, jsonText)
}
