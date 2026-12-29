![Fully AI-generated](https://img.shields.io/badge/Fully%20AI--generated-Claude%20Sonnet%205.5%20%2B%20DeepSeek%204.1%20Flash%20%2B%20Google%20Gemini%20Hydrogen%204-blueviolet)

# DACIt (Version 6)

Turn an Android phone, tablet, dedicated audio player, or Windows PC into a USB and wireless DAC replacement — or play local lossless libraries (including DSD64) bit-perfectly to a Receiver or locally on your device.

- The **receiving device** runs the *Receiver*. Its DAC/AMP (or attached USB DAC dongle via Android audio routing or custom userspace UAC1/UAC2 driver) plays audio up to the DAC's hardware limit (192 kHz / 384 kHz / 768 kHz) with optional 32-band GEQ / Squig.link PEQ, Bauer crossfeed, and volume-spike protection.
- The **source device** runs the *Sender* (System Audio capture or USB PC Bridge) or the built-in **Local Player** (direct `MediaExtractor`/`MediaCodec` + `.dsf`/`.dff` DoP64 / decimator pipeline with per-track sample-rate matching, Album/Track/Smart ReplayGain, and indexed SAF Library Browser).
- **Windows Companion (`DACIt.Desktop`)**: Supports all 5 PC-to-Android and Android-to-PC audio topologies including WASAPI Loopback, Shared/Exclusive Render, USB AOA / USB Tethering, Bluetooth SPP, and an **OBS Studio / Virtual Cable USB Mixer** preset.

Works over USB cable, shared Wi-Fi network, USB tethering, Wi-Fi Direct, Bluetooth SPP, mDNS (`_dacit._tcp.`), or a receiver-hosted hotspot.

## Transports

| Transport | Cable? | Router? | Notes |
|---|---|---|---|
| **USB cable** | Yes (data cable) | No | Lowest latency. Android Open Accessory (AOA). Source device must act as USB host (OTG). |
| **Network** | No | Yes (same Wi-Fi or USB tethering) | Plain TCP or UDP. Discovery via mDNS (`_dacit._tcp.`) + UDP broadcast + gateway unicast. |
| **Wi-Fi Direct** | No | No | Peer-to-peer Wi-Fi (`DIRECT` dedicated mode). Android 15+ requires the `WifiNetworkSpecifier` bind included in this app. |
| **Hotspot** | No | No | Receiver hosts a local-only hotspot. Sender joins it and enters the Receiver's IP. A Wi-Fi QR code is shown for easy joining. |
| **Bluetooth SPP** | No | No | Streams compressed Opus/AAC (or PCM on PC bridge) over Bluetooth Classic RFCOMM. |
| **Windows Companion** | Optional | Optional | `.NET 8` desktop host/receiver for WASAPI Loopback, USB AOA/Tether, BT SPP, and OBS Studio / Virtual Cable routing. |

## Setup

1. Install the APK on **both** devices.
2. Open the app. The receiving device uses the **Receiver** tab. The source device uses the **Sender** tab for system audio or the **Player** tab for bit-perfect local files. DSP, USB DAC routing, volume protection, and backup settings live in the **Settings** tab.

### USB cable

1. Receiver: **Start receiver**.
2. Source device: plug in a data cable, pick the Receiver from the USB list, **Start streaming**.
3. Accept the USB and screen-capture prompts on both devices.

### Network (Wi-Fi or USB tethering)

1. Receiver: enable **USB tethering** or join the same Wi-Fi as the source device.
2. Receiver: **Start receiver**.
3. Source device: **Network** chip → **Scan for Receivers** → pick the Receiver → **Start streaming**.

### Hotspot

1. Receiver: **Start hotspot**. The **Hotspot info** card shows IP, SSID, and password.
2. Source device: **Hotspot** chip.
   - Option A: tap **Show QR** on the Receiver, point the device's **system camera** at it, accept "Join network".
   - Option B: type SSID and password manually.
3. Source device: enter the Receiver's IP in the **Receiver hotspot IP** field, then **Start streaming**.

### Wi-Fi Direct

1. Receiver: toggle **Listen (Wi-Fi Direct P2P)** or **Start receiver**.
2. Source device: **Direct** chip → **Connect Wi-Fi Direct P2P** or pick discovered peer → **Start streaming**.

### Windows Support (`DACIt.Desktop`)

Run `DACIt.Desktop` on Windows 10/11 (`.NET 8`) for five routing topologies:
1. **PC -> Android Receiver** over Network (TCP/UDP) or Bluetooth SPP (auto-matches Receiver's max DAC sample rate).
2. **PC -> Android Receiver USB** via WinUSB AOA or Android USB Tethering (RNDIS).
3. **PC -> Android Sender USB Bridge -> Wireless/BT Receiver**: Enable **PC USB Bridge** source mode in the Android Sender tab.
4. **Android Sender -> PC Receiver** over Network (TCP/UDP) or Bluetooth SPP to WASAPI Shared or Exclusive output.
5. **Android Sender -> PC USB (OBS Studio / Mixer)**: Enable USB Tethering + click **OBS / USB Tether Mixer Preset** on PC to route straight into VB-Cable / OBS Studio. See [`windows/README.md`](windows/README.md).

## Media controls

The Receiver's **Media controls** card has transport buttons (⏮ ▶ ⏸ ⏭) and volume buttons (🔊− 🔊+). Tap Prev/Next to skip tracks, or hold Prev/Next (on screen or physical Receiver hardware keys) to seek forward/backward.

- **Transport buttons** require **Notification Access** on the source phone. They control whatever media app is playing (Spotify, Poweramp, YouTube Music, Tidal, Qobuz, Apple Music, ReChord, etc.) via the notification listener. Media controls work over every transport (USB uses the cable's return endpoint).
- **Volume buttons** adjust the source phone's media volume directly. This works over any transport.
- The Receiver's **physical media buttons** are wired via `MediaSession` both in the foreground and in the background when enabled in Settings.

### Enabling Notification Access

On first launch, DACIt shows a notification access dialog. Because the app was sideloaded (not installed from Google Play), Android 13+ requires you to allow restricted settings first:

1. Tap **Open app info** in the dialog.
2. Tap the three-dot menu (⋮) in the top-right and choose **Allow restricted settings**.
3. Come back, tap **Open notification access**, and enable DACIt.

## Known limitations

- **Android 15 first launch may exit after granting permissions.** The app works on the second launch. This is a known Android 15 quirk with sideloaded apps requesting multiple permissions at once.
- **Muting the phone also mutes the DAC.** Android's `AudioPlaybackCapture` captures post-volume audio, so volume 0 = silence everywhere. DACIt tries to mute the source app's session directly (via `DynamicsProcessing`), which works for apps that broadcast their session ID — Spotify, Poweramp, YouTube Music, TikTok, and most media apps. Apps that don't broadcast won't be muted. Keep the phone at level 1 minimum as a fallback, or use **Strict zero (Session)** to hard-silence active sessions without touching system or notification volumes.
- **USB cable mode needs a data cable.** Charge-only cables fail the AOA handshake.
- **Wi-Fi Direct may not work on all Android 15+ devices**, depending on the OEM's Wi-Fi stack.
- **DRM / capture-opt-out apps** produce silence. Android enforces this; not bypassable.
- **Hotspot credentials can't be customized** on Android 12 and below (system generates them), and the custom-credential API is restricted to system apps on Android 13+.
- **Notification Access is required for media controls.** Without it, the transport buttons do nothing. Volume still works.

## Build

CI runs automated JUnit 4 + Robolectric unit tests, builds the Android APK (`DACItV6.apk.zip`), and publishes the Windows companion (`DACItV6-Windows-x64`) via GitHub Actions. To build locally, run `./gradlew :app:testDebugUnitTest :app:assembleDebug` from the project root.

## Roadmap

- [x] USB cable (AOA) streaming
- [x] Network streaming with discovery
- [x] Auto-reconnect
- [x] Wi-Fi Direct
- [x] Local-only hotspot + Wi-Fi QR
- [x] Toggle buttons with visible state
- [x] Adaptive jitter buffer + live buffer ms & underrun telemetry
- [x] DynamicsProcessing mute (broadcast-based) with safe disconnect behavior
- [x] Notification Listener media controls
- [x] Sender-side volume controls
- [x] Physical media button support (foreground + background + long-press seek)
- [x] Receiver USB DAC dongle auto-routing, `BIT_PERFECT` (Android 14+), and Vendor SRC-Bypass HAL (Android 10–13+)
- [x] Dedicated Settings tab & per-transport connection status badges
- [x] Bit-Perfect Local Player (gapless pre-buffering, per-track sample-rate switching with fixed fallback, ReplayGain)
- [x] Receiver 32-Band GEQ, Squig.link PEQ, Crossfeed, A/B bypass & L/R channel check
- [x] Volume protection (spike lock/cap, software trim, togglable plug-in HW/SW default volume)
- [x] Sleep timer, idle auto-stop, and JSON settings/EQ export & import
- [x] V6: High-rate >96 kHz streaming up to Receiver DAC max (768 kHz) + Sender sample-rate matching
- [x] V6: Custom Userspace USB UAC1/UAC2 driver + mDNS (`_dacit._tcp.`) discovery
- [x] V6: DSD64 DoP / Decimator pipeline (<192 kHz fallback), Album/Track/Smart ReplayGain, Library Browser & M3U/CUE import
- [x] V6: Home screen widget, Quick Settings tile, dedicated `DIRECT` Wi-Fi P2P transport, and opt-in stop volume restore
- [x] V6: Windows Companion (`DACIt.Desktop`) supporting all 5 topologies + OBS USB Mixer mode + automated unit test suite

This app is fully AI-generated. Claude Sonnet 5.5 wholly created the 0.1 and 0.2 versions. DeepSeek 4.1 Flash modified, built, and updated on top of version 0.2 for versions 0.3 and 0.4. Google Gemini Hydrogen 4 built Version 5 (final release build before bug reports and suggestions). I do not take credit for programming or writing any code. I am not a programmer, coding student, or anything similar.
Forks are very much welcome! Suggestions, complaints, and feedback will not be taken too seriously or urgently, sorry.
If you want to completely copy the source code or assets from this repo, I will not be stopping you, and will not be asking for any kind of credit at all. If anything, feel free! I'd love to see your own implementations and integrations!

## License (Source-Available)

**DACIt** is **source-available** under the [PolyForm Noncommercial License 1.0.0](LICENSE) — **not** OSI-approved open source. Noncommercial use, modification, redistribution, and public or private forks are permitted with required notices. Genuine voluntary donations with no paid or exclusive benefits are permitted; commercial use requires prior written permission. See [COMMERCIAL_LICENSE.md](COMMERCIAL_LICENSE.md) for details.
