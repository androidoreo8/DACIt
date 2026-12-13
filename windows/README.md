# DACIt.Desktop (Windows Companion for V6)

Native `.NET 8` WinForms + WASAPI + Winsock2 + WinUSB companion enabling Windows PCs to act as either a **Sender** or **Receiver** alongside DACIt Android V6. Zero external NuGet packages required.

## Supported Topologies

1. **PC -> Receiving Android (Network TCP / UDP or Bluetooth SPP)**
   - Captures Windows playback via **WASAPI Loopback** up to **384 kHz**.
   - Auto-matches the Receiver's max DAC sample rate over the control handshake (`EXT_CAPABILITIES`) or lets you override it manually (`44.1 kHz` – `384 kHz`).
   - Supports **Network TCP**, **Network UDP**, and **Bluetooth Classic SPP** (`8f4b6c10-3a9d-4d2b-9f1a-7c5e2b8a1042`).
   - Return media/volume commands from Android (`Play`, `Pause`, `Next`, `Prev`, `Vol-`, `Vol+`) control Windows media sessions natively.

2. **PC -> USB Plug of Receiving Android (Wired USB AOA / USB Tethering)**
   - **Option A (USB AOA WinUSB):** Connects directly to Android Receiver in Android Open Accessory mode (`VID_18D1`, `PID_2D00`/`2D01`, accessory strings `DapDac` / `DAC`). If Windows mounts the phone as MTP only, bind the composite ADB/USB interface to **WinUSB** using Zadig, or use Option B.
   - **Option B (Zero-Driver USB Tethering RNDIS):** Enable **USB Tethering** on the Android Receiver, then select **Topology 1 (Network TCP/UDP)** with the phone's USB Tether IP (typically `192.168.42.129` or `192.168.43.x`) or scan via mDNS / UDP discovery.

3. **PC -> USB Plug of Sender Android -> Wireless / BT Receiver**
   - Plug the PC into the **Sender** Android device via USB (AOA or USB Tethering), and enable **PC USB Bridge** source mode in the Android Sender tab.
   - Android forwards incoming PC PCM cleanly over **Network**, **Wi-Fi Direct**, **Hotspot**, or **Bluetooth SPP** to your downstream Android Receiver / USB DAC.

4. **Sender Android -> Receiving PC (Network TCP / UDP or Bluetooth SPP)**
   - Run **Start PC Receiver** in `DACIt.Desktop`.
   - Windows listens on TCP `7345` + UDP `7345` + CMD `7347` + mDNS `_dacit._tcp.local.` + UDP `7346` + Bluetooth RFCOMM SPP.
   - Renders to any Windows audio output in **WASAPI Shared** or **WASAPI Exclusive (24/16-bit)** mode.

5. **Sender Android -> USB Plug of PC (OBS Studio / Mixer Mode)**
   - Connect the Android Sender to the PC over USB and enable **USB Tethering** (plugs Android directly into Windows over RNDIS with near-zero RF congestion).
   - Click **OBS / USB Tether Mixer Preset** on Windows to auto-select a virtual audio cable (`VB-Cable` / `VoiceMeeter` / `OBS` output) and listen at low buffering.
   - On Android Sender, tap the **`OBS / PC USB Mixer`** preset or scan for the `[Win]` mDNS endpoint and stream lossless PCM straight into your OBS Audio Input Capture source.

## Building on Windows

```powershell
dotnet build windows\DACIt.Desktop\DACIt.Desktop.csproj -c Release
```

Or publish a single self-contained / framework-dependent executable:

```powershell
dotnet publish windows\DACIt.Desktop\DACIt.Desktop.csproj -c Release -r win-x64 -p:PublishSingleFile=true
```
