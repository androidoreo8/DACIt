# Windows source: streams system audio (WASAPI loopback) to the DAP.
# pip install soundcard numpy ;  python windows_sender.py 192.168.42.129
import socket, struct, sys
import numpy as np, soundcard as sc

RATE = 48000
s = socket.create_connection((sys.argv[1], 7345))
s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
s.sendall(struct.pack(">iii", 0x44414331, RATE, 2))
mic = sc.get_microphone(sc.default_speaker().name, include_loopback=True)
with mic.recorder(samplerate=RATE, channels=2, blocksize=1024) as r:
    while True:
        d = r.record(numframes=1024)
        s.sendall((np.clip(d, -1, 1) * 32767).astype("<i2").tobytes())
