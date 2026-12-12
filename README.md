![Fully AI-generated](https://img.shields.io/badge/Fully%20AI--generated-Claude%20Sonnet%205.5%20%2B%20DeepSeek%204.1%20Flash%20%2B%20Google%20Gemini%20Hydrogen%204-blueviolet)

# DACIt (Version 5)

Turn an Android phone, tablet, or dedicated audio player into a USB and wireless DAC replacement for another Android device — or stream local lossless files bit-perfectly without screen-capture permissions.

- The **receiving device** runs the *Receiver*. Its DAC/AMP (or attached USB DAC dongle) plays the audio with optional 32-band GEQ / Squig.link PEQ, Bauer crossfeed, and volume-spike protection.
- The **source device** runs the *Sender* (System Audio capture) or the built-in **Local Player** (direct `MediaExtractor`/`MediaCodec` gapless PCM pipeline with per-track sample-rate switching and ReplayGain).

Works over USB cable, shared Wi-Fi network, USB tethering, Wi-Fi Direct, Bluetooth SPP, or a receiver-hosted hotspot. Release v5.0 is the final release build prior to user bug reports and suggestions.

## Transports

| Transport | Cable? | Router? | Notes |
|---|---|---|---|
| **USB cable** | Yes (data cable) | No | Lowest latency. Android Open Accessory (AOA). Source device must act as USB host (OTG). |
| **Network** | No | Yes (same Wi-Fi or USB tethering) | Plain TCP or UDP. Discovery via UDP broadcast + gateway unicast. |
| **Wi-Fi Direct** | No | No | Peer-to-peer Wi-Fi. Android 15+ requires the `WifiNetworkSpecifier` bind included in this app. |
| **Hotspot** | No | No | Receiver hosts a local-only hotspot. Sender joins it and enters the Receiver's IP. A Wi-Fi QR code is shown for easy joining. |
| **Bluetooth SPP** | No | No | Streams compressed Opus/AAC over Bluetooth Classic RFCOMM. |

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

1. Receiver: **Start receiver**.
2. Source device: **Network** chip → enter Direct IP or select discovered Receiver → **Start streaming**.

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

CI builds a debug APK on every push and uploads `DACItV5.apk.zip` as an artifact. To build locally, run `gradle assembleDebug` from the project root. The APK lands at `app/build/outputs/apk/debug/app-debug.apk`.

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

This app is fully AI-generated. Claude Sonnet 5.5 wholly created the 0.1 and 0.2 versions. DeepSeek 4.1 Flash modified, built, and updated on top of version 0.2 for versions 0.3 and 0.4. Google Gemini Hydrogen 4 built Version 5 (final release build before bug reports and suggestions). I do not take credit for programming or writing any code. I am not a programmer, coding student, or anything similar.
Forks are very much welcome! Suggestions, complaints, and feedback will not be taken too seriously or urgently, sorry.
If you want to completely copy the source code or assets from this repo, I will not be stopping you, and will not be asking for any kind of credit at all. If anything, feel free! I'd love to see your own implementations and integrations!
