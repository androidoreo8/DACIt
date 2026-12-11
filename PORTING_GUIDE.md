# Porting DACIt Core Into Your Standalone Music Player

DACIt's streaming, discovery, metadata bridge, and audiophile DSP subsystems are intentionally decoupled from Jetpack Compose UI screens so you (or an AI assistant) can drop this codebase directly into a dedicated music player project.

## Clean Subsystem Boundaries

1. **Audio Source Contract (`DacItEngine.kt`)**
   - Implement `PcmAudioSource` inside your player's audio decoder/pipeline (`sampleRateHz`, `channelCount`, `bitDepth`, `readNextPcmChunk`, `seekToMs`).
   - Register it via `DacItEngine.attachExternalPcmSource(yourSource)` and start `SenderService` in `StreamSourceMode.LocalPlayer` mode — **no `MediaProjection` or `AudioPlaybackCapture` permission is required** when feeding decoded PCM directly.
   - Push track metadata updates via `DacItEngine.updateNowPlaying(...)` and WebP album covers via `TelemetryStore.encodeArtworkWebp(bitmap)`.

2. **Wire Transports (`SenderFanout.kt`, `UsbLink.kt`, `BluetoothSppHelper.kt`, `UdpTransport.kt`, `Discovery.kt`)**
   - Transport-agnostic framing (`MAGIC` TCP, `MAGIC_FRAMED` USB AOA / Bluetooth SPP, `MAGIC_UDP` sequenced UDP) handles multi-receiver fanout and per-target sync delay trimming (`Bus.targetDelays`).
   - `ControlEnvelope.kt` encapsulates `0xF0` extension frames (track metadata, WebP cover art, scrub seek timestamps, and RTT ping/pong calibration) cleanly alongside 1-byte media control opcodes (`0x01–0x9C`).

3. **Receiver Playback & Audiophile DSP (`ReceiverMixer.kt`, `ReceiverDspEngine.kt`, `SquigLinkParser.kt`, `AudioHalHelper.kt`)**
   - `ReceiverDspEngine` runs a double-precision biquad cascade supporting switchable **32-Band 1/3-Octave GEQ** and **Squig.link / EqualizerAPO `.txt` PEQ** (`PK`, `LSC`, `HSC`), Bauer headphone crossfeed, and preamp headroom limiting.
   - When DSP is disabled/flat on single-source PCM, `ReceiverMixer` automatically bypasses the float pipeline to Android 14+ `BIT_PERFECT` USB HAL (`AudioHalHelper`).

4. **Isolated Live Telemetry (`TelemetryStore.kt`)**
   - VU peaks, FFT/waveform bars, kbps, and Now Playing progress emit over `StateFlow` snapshots (`TelemetryStore.rxTelemetry`, `TelemetryStore.txTelemetry`, `TelemetryStore.rxNowPlaying`, `TelemetryStore.txNowPlaying`), keeping UI redraws fast and isolated from player logic.
