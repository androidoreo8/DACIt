# Dazzit

An audiophile Android music player with a bit-perfect promise: **the app only says "Bit-Perfect" when it can prove it.**

- Bit-perfect local playback of lossless files (FLAC, WAV, ALAC) to USB DACs
- YouTube Music as a clearly labeled lossy source
- Player-to-player bit-perfect streaming between two Dazzit devices
- Parametric EQ with AutoEq / Equalizer APO preset import (engine written, not yet wired to audio)
- Three selectable library themes (Flick-style, Watch-style grid, JRiver-style D-pad)

Audio engine in **Rust**, Android shell in **Kotlin**, joined by **UniFFI**.

> **Status: early.** Phase P0 (toolchain proof). No audio plays yet. See [STATUS.md](STATUS.md).

## Where to read
| File | Purpose |
|---|---|
| [BRIEF.md](BRIEF.md) | The full design and roadmap |
| [STATUS.md](STATUS.md) | What works, what is unverified, what is next |
| [docs/SETUP.md](docs/SETUP.md) | Step-by-step setup for beginners |
| [AGENTS.md](AGENTS.md) | Rules for AI assistants working on this repo |

## Quick check (no phone needed)
```
bash scripts/check.sh
```

## License
MIT (placeholder, see BRIEF.md section 12).
