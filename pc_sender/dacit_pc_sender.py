#!/usr/bin/env python3
"""
DACIt PC Sender — Stream desktop/system audio from Windows, macOS, or Linux
to DACIt Receiver on your receiving device over Wi-Fi, Hotspot, UDP, or USB (via adb forward).

Dependencies (install one or both audio backends + numpy):
    pip install numpy soundcard
    # Optional fallback backend (macOS BlackHole / Linux PipeWire / ASIO):
    pip install numpy sounddevice
"""

from __future__ import annotations

import argparse
import os
import random
import socket
import struct
import sys
import time
from typing import Iterable, List, Optional, Tuple

try:
    import numpy as np
except ImportError:
    print("Error: numpy is required. Install with: pip install numpy", file=sys.stderr)
    sys.exit(1)

PORT = 7345
DISCO_PORT = 7346
MAGIC_TCP = 0x44414331
MAGIC_UDP = 0x44414333

ENC_PCM_16 = 1
ENC_PCM_24 = 2
ENC_PCM_FLOAT = 3

UDP_MAX_PCM_PAYLOAD = 1344


def discover_receivers(timeout: float = 1.5) -> List[Tuple[str, str]]:
    """Broadcast 'DAPDAC?' on DISCO_PORT (7346) and collect responding Receivers."""
    found = {}
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
    sock.settimeout(0.25)
    try:
        sock.bind(("", 0))
        deadline = time.monotonic() + timeout
        probe = b"DAPDAC?"
        targets = {"255.255.255.255"}
        try:
            hostname = socket.gethostname()
            for info in socket.getaddrinfo(hostname, None, socket.AF_INET):
                ip = info[4][0]
                parts = ip.split(".")
                if len(parts) == 4 and parts[0] != "127":
                    targets.add(f"{parts[0]}.{parts[1]}.{parts[2]}.255")
        except OSError:
            pass

        last_send = 0.0
        while time.monotonic() < deadline:
            now = time.monotonic()
            if now - last_send >= 0.45:
                for t in targets:
                    try:
                        sock.sendto(probe, (t, DISCO_PORT))
                    except OSError:
                        pass
                last_send = now
            try:
                data, addr = sock.recvfrom(256)
                if data.startswith(b"DAPDAC!"):
                    model = data[7:].decode("utf-8", errors="replace").strip() or addr[0]
                    found[addr[0]] = model
            except socket.timeout:
                continue
    finally:
        sock.close()
    return sorted(((model, ip) for ip, model in found.items()), key=lambda x: x[0].lower())


def encode_pcm_frames(frames: np.ndarray, bits: str) -> bytes:
    """Convert float32 stereo frames shaped (N, 2) in [-1, 1] to DACIt wire PCM bytes."""
    if frames.ndim == 1:
        frames = np.column_stack((frames, frames))
    elif frames.shape[1] == 1:
        frames = np.repeat(frames, 2, axis=1)
    elif frames.shape[1] > 2:
        frames = frames[:, :2]

    clipped = np.clip(frames, -1.0, 0.999999)
    if bits == "32f":
        return clipped.astype("<f4", copy=False).tobytes()
    if bits == "24":
        scaled = (clipped * 8388607.0).astype("<i4")
        raw32 = scaled.reshape(-1).view(np.uint8).reshape(-1, 4)
        return raw32[:, :3].tobytes()
    # Default 16-bit LE
    return (clipped * 32767.0).astype("<i2").tobytes()


class TcpPcmSink:
    def __init__(self, host: str, port: int, rate: int, enc: int) -> None:
        self.sock = socket.create_connection((host, port), timeout=5.0)
        self.sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        self.sock.settimeout(None)
        hdr = struct.pack(">IIII", MAGIC_TCP, rate, 2, enc)
        self.sock.sendall(hdr)

    def send_pcm(self, payload: bytes) -> None:
        self.sock.sendall(payload)

    def close(self) -> None:
        try:
            self.sock.close()
        except OSError:
            pass


class UdpPcmSink:
    def __init__(self, host: str, port: int, rate: int, enc: int) -> None:
        self.host = host
        self.port = port
        self.rate = rate
        self.enc = enc
        self.stream_id = random.randint(-2147483648, 2147483647)
        self.seq = 0
        self.sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        bps = 4 if enc == ENC_PCM_FLOAT else (3 if enc == ENC_PCM_24 else 2)
        align = bps * 2
        self.chunk_max = (UDP_MAX_PCM_PAYLOAD // align) * align

    def send_pcm(self, payload: bytes) -> None:
        pos = 0
        total = len(payload)
        while pos < total:
            end = min(pos + self.chunk_max, total)
            hdr = struct.pack(
                ">IiiIBB",
                MAGIC_UDP,
                self.stream_id,
                self._signed_seq(),
                self.rate,
                2,
                self.enc,
            )
            self.sock.sendto(hdr + payload[pos:end], (self.host, self.port))
            self.seq = (self.seq + 1) & 0xFFFFFFFF
            pos = end

    def _signed_seq(self) -> int:
        return self.seq - 0x100000000 if self.seq >= 0x80000000 else self.seq

    def close(self) -> None:
        try:
            self.sock.close()
        except OSError:
            pass


def list_devices() -> None:
    print("=== soundcard devices ===")
    try:
        import soundcard as sc

        default_spk = sc.default_speaker()
        print(f"Default speaker: {default_spk.name}")
        for idx, mic in enumerate(sc.all_microphones(include_loopback=True)):
            tag = " [loopback]" if getattr(mic, "isloopback", False) else ""
            print(f"  [sc:{idx}] {mic.name}{tag}")
    except Exception as exc:
        print(f"  (soundcard unavailable: {exc})")

    print("\n=== sounddevice inputs ===")
    try:
        import sounddevice as sd

        for idx, dev in enumerate(sd.query_devices()):
            if dev["max_input_channels"] > 0:
                print(f"  [sd:{idx}] {dev['name']} (ch={dev['max_input_channels']}, sr={int(dev['default_samplerate'])})")
    except Exception as exc:
        print(f"  (sounddevice unavailable: {exc})")


def iter_soundcard_frames(rate: int, block_frames: int, device_sel: Optional[str]) -> Iterable[np.ndarray]:
    import soundcard as sc

    mics = sc.all_microphones(include_loopback=True)
    target = None
    if device_sel:
        q = device_sel.lower()
        target = next((m for m in mics if q in m.name.lower()), None)
    if target is None:
        spk = sc.default_speaker()
        target = sc.get_microphone(id=str(spk.id), include_loopback=True)
    print(f"Capturing via soundcard: {target.name} @ {rate} Hz", flush=True)
    with target.recorder(samplerate=rate, channels=2, blocksize=block_frames) as rec:
        while True:
            yield rec.record(numframes=block_frames)


def iter_sounddevice_frames(rate: int, block_frames: int, device_sel: Optional[str]) -> Iterable[np.ndarray]:
    import queue
    import sounddevice as sd

    dev_idx = None
    if device_sel:
        if device_sel.isdigit():
            dev_idx = int(device_sel)
        else:
            q = device_sel.lower()
            for idx, dev in enumerate(sd.query_devices()):
                if dev["max_input_channels"] > 0 and q in dev["name"].lower():
                    dev_idx = idx
                    break
    info = sd.query_devices(dev_idx, "input")
    print(f"Capturing via sounddevice: {info['name']} @ {rate} Hz", flush=True)
    q_audio: "queue.Queue[np.ndarray]" = queue.Queue(maxsize=32)

    def cb(indata, frames, time_info, status):
        try:
            q_audio.put_nowait(indata.copy())
        except queue.Full:
            pass

    with sd.InputStream(samplerate=rate, device=dev_idx, channels=2, dtype="float32", blocksize=block_frames, callback=cb):
        while True:
            yield q_audio.get()


def main() -> int:
    parser = argparse.ArgumentParser(description="Stream PC audio to DACIt Receiver.")
    parser.add_argument("--host", help="Receiver IP (or 127.0.0.1 with adb forward). Auto-discovers if omitted.")
    parser.add_argument("--port", type=int, default=PORT, help=f"Receiver port (default: {PORT})")
    parser.add_argument("--udp", action="store_true", help="Use UDP datagrams with sequence numbers instead of TCP")
    parser.add_argument("--rate", type=int, default=48000, choices=[44100, 48000, 96000], help="Sample rate Hz (default: 48000)")
    parser.add_argument("--bits", default="16", choices=["16", "24", "32f"], help="PCM format: 16, 24, or 32f float (default: 16)")
    parser.add_argument("--backend", default="auto", choices=["auto", "soundcard", "sounddevice"], help="Audio capture backend")
    parser.add_argument("--device", default=None, help="Substring or index of capture/loopback device")
    parser.add_argument("--list-devices", action="store_true", help="List available audio capture devices and exit")
    args = parser.parse_args()

    if args.list_devices:
        list_devices()
        return 0

    host = args.host
    if not host:
        print("Scanning local network for DACIt receivers…", flush=True)
        found = discover_receivers()
        if not found:
            print("No DACIt receiver found. Pass --host <IP> or run Receiver on your target device.", file=sys.stderr)
            return 1
        for i, (name, ip) in enumerate(found):
            print(f"  [{i}] {name} ({ip})")
        host = found[0][1]
        print(f"Selected receiver: {found[0][0]} ({host})", flush=True)

    enc = ENC_PCM_FLOAT if args.bits == "32f" else (ENC_PCM_24 if args.bits == "24" else ENC_PCM_16)
    proto = "UDP" if args.udp else "TCP"
    print(f"Connecting ({proto}) to {host}:{args.port} [{args.rate} Hz, {args.bits}]…", flush=True)

    sink = UdpPcmSink(host, args.port, args.rate, enc) if args.udp else TcpPcmSink(host, args.port, args.rate, enc)
    block_frames = args.rate // 100  # 10 ms chunks

    try:
        frame_iter: Optional[Iterable[np.ndarray]] = None
        if args.backend in ("auto", "soundcard"):
            try:
                import soundcard  # noqa: F401
                frame_iter = iter_soundcard_frames(args.rate, block_frames, args.device)
            except Exception as exc:
                if args.backend == "soundcard":
                    raise
                print(f"soundcard backend skipped ({exc}); trying sounddevice…", flush=True)
        if frame_iter is None:
            frame_iter = iter_sounddevice_frames(args.rate, block_frames, args.device)

        total_bytes = 0
        last_log = time.monotonic()
        for frames in frame_iter:
            payload = encode_pcm_frames(frames, args.bits)
            sink.send_pcm(payload)
            total_bytes += len(payload)
            now = time.monotonic()
            if now - last_log >= 2.0:
                kbps = int((total_bytes * 8) / ((now - last_log) * 1000.0))
                print(f"\rStreaming {proto} · {args.rate} Hz · {args.bits} · {kbps} kbps   ", end="", flush=True)
                total_bytes = 0
                last_log = now
    except KeyboardInterrupt:
        print("\nStopped.")
    finally:
        sink.close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
