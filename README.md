# DACIt

Turn an Android DAP (digital audio player) or another Android device into a USB and wireless DAC replacement for another Android device.

- The **DAP** or **receiving device** runs the *Receiver*. Its DAC/AMP plays the audio.
- The **source device** runs the *Sender*. It captures audio via screen casting/recording permission and streams it to the DAP.

Works over USB cable, shared Wi-Fi network, USB tethering, Wi-Fi Direct (untested), or a receiver-hosted hotspot.

## Transports

| Transport | Cable? | Router? | Notes |
|---|---|---|---|
| **USB cable** | Yes (data cable) | No | Lowest latency. Android Open Accessory (AOA). Source device must act as USB host (OTG). |
| **Network** | No | Yes (same Wi-Fi or USB tethering) | Plain TCP. Discovery via UDP broadcast + gateway unicast. |
| **Wi-Fi Direct** | No | No | Peer-to-peer Wi-Fi. Android 15+ requires the `WifiNetworkSpecifier` bind included in this app. |
| **Hotspot** | No | No | Receiver hosts a local-only hotspot. Sender joins it and enters the DAP's IP. A Wi-Fi QR code is shown for easy joining. |

## Setup

1. Install the APK on **both** devices.
2. Open the app. The receiving device uses the **Receiver (DAP)** tab. The source device uses the **Sender** tab.

### USB cable

1. DAP: **Start receiver**.
2. Source device: plug in a data cable, pick the DAP from the USB list, **Start streaming**.
3. Accept the USB and screen-capture prompts on both devices.

### Network (Wi-Fi or USB tethering)

1. DAP: enable **USB tethering** or join the same Wi-Fi as the source device.
2. DAP: **Start receiver**.
3. Source device: **Network** tab → **Scan for receivers** → pick the DAP → **Start streaming**.

### Hotspot

1. DAP: **Start hotspot**. The **Hotspot info** card shows IP, SSID, and password.
2. Source device: **Hotspot** tab.
   - Option A: tap **Show QR** on the DAP, point the device's **system camera** at it, accept "Join network".
   - Option B: type SSID and password manually.
3. Source device: enter the DAP's IP in the **DAP hotspot IP** field, then **Start streaming**.

### Wi-Fi Direct

1. DAP: **Listen (Direct)**.
2. Source device: **Direct** tab → **Start streaming**.

## Known limitations

- **Muting the device also mutes the DAC.** Android's `AudioPlaybackCapture` captures post-volume audio, so volume 0 = silence everywhere. Keep the device at level 1 minimum. An optional Shizuku mode is planned to lift this.
- **USB cable mode needs a data cable.** Charge-only cables fail the AOA handshake.
- **Wi-Fi Direct may not work on all Android 15+ devices**, depending on the OEM's Wi-Fi stack.
- **DRM / capture-opt-out apps** produce silence. Android enforces this; not bypassable.
- **Hotspot credentials can't be customized** on Android 12 and below (system generates them), and the custom-credential API is restricted to system apps on Android 13+.

## Build

CI builds a debug APK on every push and uploads `DACIt<version>.apk.zip` as an artifact. To build locally, run `gradle assembleDebug` from the project root. The APK lands at `app/build/outputs/apk/debug/app-debug.apk`.

## Roadmap

- [x] USB cable (AOA) streaming
- [x] Network streaming with discovery
- [x] Auto-reconnect
- [x] Wi-Fi Direct
- [x] Local-only hotspot + Wi-Fi QR
- [x] Toggle buttons with visible state
- [x] Underrun counter in receiver status
- [ ] Media controls to Sender

Claude wholly created the 0.1 and 0.2 versions. Deepseek modified, built, and updated on top of version 0.2 for versions 0.3 and 0.4. I do not take credit for programming or writing any code. I am not a programmer, coding student, or anything similar.
Forks are very much welcome! Suggestions, complaints, and feedback will not be taken too seriously or urgently, sorry.
If you want to completely copy the source code or assets from this repo, I will not be stopping you, and will not be asking for any kind of credit at all. If anything, feel free! I'd love to see your own implementations and integrations!
