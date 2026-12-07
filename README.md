# DACIt

Turn an Android DAP (digital audio player) into a wireless USB-DAC replacement for another Android phone.

The **DAP** runs the *Receiver*. The **source phone** runs the *Sender*. Audio captured from the source is streamed to the DAP and played through its DAC.

## Transports

| Transport | Cable? | Router? | Notes |
|---|---|---|---|
| **USB cable** | Yes (data cable) | No | Best latency. Uses Android Open Accessory (AOA). Source phone must act as USB host (OTG). |
| **Network** | No | Yes (same Wi-Fi) or USB tethering | Uses TCP. Discovery via UDP broadcast + gateway unicast. |
| **Wi-Fi Direct** | No | No | Peer-to-peer Wi-Fi. Android 15+ needs the `WifiNetworkSpecifier` fix included here. |
| **Hotspot** | No | No | DAP creates a local-only hotspot. Sender joins it manually. |

## Setup

1. Install the app on **both** devices (DAP + source phone).
2. On the **DAP**: open the app → **Receiver (DAP)** tab → pick your transport:
   - *USB cable*: just tap **Start receiver**.
   - *Network*: enable USB tethering or join the same Wi-Fi, then **Start receiver**.
   - *Wi-Fi Direct*: tap **Listen (Direct)**.
   - *Hotspot*: tap **Start hotspot**, then **Copy hotspot info**.
3. On the **source phone**: open the app → **Sender** tab → pick the same transport:
   - *USB cable*: pick the DAP from the list → **Start streaming** → accept the prompts.
   - *Network*: tap **Scan for receivers** → pick the DAP → **Start streaming**.
   - *Wi-Fi Direct*: tap **Start streaming** (the sender discovers the DAP automatically).
   - *Hotspot*: join the DAP's hotspot from system Wi-Fi settings, paste the IP into the field, then **Start streaming**.

## Known limitations

-
