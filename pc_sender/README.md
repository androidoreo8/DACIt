# DACIt PC Sender

Stream desktop audio from Windows, macOS, or Linux to DACIt running on your Receiver device over Wi-Fi, Hotspot, UDP, or USB (`adb forward`).

## Setup

```bash
pip install numpy soundcard
```

On macOS (where loopback requires a virtual audio device such as BlackHole) or custom routing setups on Linux/Windows, you can also install `sounddevice`:

```bash
pip install numpy sounddevice
```

## Quick Start

1. Start **Receiver** on your receiving device (over Wi-Fi or Hotspot).
2. Run the PC sender (auto-discovers your Receiver on the local network):

```bash
python dacit_pc_sender.py
```

3. Or specify options explicitly (e.g., 96 kHz, 24-bit PCM, UDP low-latency mode):

```bash
python dacit_pc_sender.py --host 192.168.1.42 --rate 96000 --bits 24 --udp
```

4. Stream 32-bit float PCM:

```bash
python dacit_pc_sender.py --rate 48000 --bits 32f
```

## Streaming Over USB Cable (ADB Tunnel)

If your PC and Receiver are connected via USB with USB debugging enabled:

```bash
adb forward tcp:7345 tcp:7345
python dacit_pc_sender.py --host 127.0.0.1 --rate 96000 --bits 24
```

## Listing Capture Devices

```bash
python dacit_pc_sender.py --list-devices
python dacit_pc_sender.py --backend sounddevice --device "BlackHole"
```
