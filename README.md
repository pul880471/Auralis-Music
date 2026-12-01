# Auralis (`dev.pul.hiresplayer`)

Native Android **Hi-Res FLAC-Only** Music Player (`minSdk = 33`, `targetSdk = 35`, Universal 3-ABI: `arm64-v8a`, `armeabi-v7a`, `x86_64`) crafted in **Samsung Music One UI OLED Dark** style (`#000000` true OLED background, `#17171A` elevated 24dp/28dp cards, floating album-art-tinted mini-player pill, Samsung One UI Live Media Pill via AndroidX Media3).

Powered by a hybrid **Kotlin (Jetpack Compose + Media3)** + **C++17 (JNI + Direct USB UAC1/UAC2 Isochronous Bypass + Google Oboe/AAudio)** + **Rust (`claxon` FLAC + `rtrb` lock-free SPSC ring buffer + DSP/Resampler + FiiO JA11 HID)** engine.

## Features (v1.3.0)
- **Strict FLAC-Only & Multi-Directory Access (SAF + Local)**:
  - Recursive Android Storage Access Framework (`ACTION_OPEN_DOCUMENT_TREE` / `DocumentFile`) across internal storage, SD card, and USB OTG.
  - Dual-gate validation: case-insensitive `.flac` extension **plus** 4-byte `fLaC` magic header + `STREAMINFO` check (strictly rejects `.mp3`, `.m4a`, `.aac`, `.ogg`, `.opus`, `.wav`, `.wma`, and renamed non-FLAC files).
- **Universal Direct USB Audio Bypass (No AudioFlinger Resampling)**:
  - Direct Linux `usbdevfs` UAC1/UAC2 isochronous streaming operating on Android's `UsbDeviceConnection.fileDescriptor`.
  - Works with **all USB Audio Class DACs**: KT02H20, FiiO JA11 / JCally JM12, CX31993, Realtek ALC5686/4050, Cirrus CS43131, ESS ES9281 / Savitech, Apple USB-C, and generic UAC1/UAC2 dongles.
  - Cleanly restores the Linux `snd-usb-audio` kernel driver (`USBDEVFS_CONNECT`) when paused, stopped, or released so other music apps are never blocked from using the DAC.
  - Seamless hot-plug fallback to **Google Oboe / AAudio (`PERFORMANCE_MODE_LOW_LATENCY`)** for Bluetooth TWS and phone speakers.
- **Direct Hardware DAC Volume Control & Volume-Key Hijack**:
  - Controls the DAC's **UAC1/UAC2 Feature Unit hardware volume** (`RANGE` + `SET_CUR` in `1/256 dB` Q8.8 + HW mute, synced with FiiO JA11 HID `0..60` amp) while keeping software PCM locked at **100% (1.0×) bit-perfect**.
  - Intercepts physical phone Volume `+/-` keys to adjust DAC hardware volume directly with an on-screen pill OSD.
- **Salt Player-Style Audio Controls & Signal Chain Inspector**:
  - Configurable output **Sample Rate** (`Auto Bit-Perfect`, `44.1 / 48 / 88.2 / 96 / 176.4 / 192 / 384 kHz` via zero-overhead bypassable 4-point Hermite cubic resampler in Rust) and **Bit-Depth** (`Auto Native`, `16 / 24 / 32-bit`).
  - Live 4-stage **Audio Quality & Signal Path Inspector** (`Source FLAC` → `Rust Decoder & Ring` → `DSP / Resampler` → `Hardware DAC Output & dB`).
- **Dedicated One UI Settings Panel & Persistent Config**:
  - Full-screen One UI Settings for USB DAC hardware control, audio pipeline, FLAC folders, cache clearing, and atomic JSON config backup/restore (`filesDir/hires_player_config.json`).
- **FiiO JA11 Hardware DSP / PEQ (HID)**:
  - Live-verified 21-byte Report ID `0x02` + CRC-8/MAXIM (`0x8C`) HID control: HW Volume (`0..60`), Master Preamp (`i16 BE × 10`), 5-band Parametric EQ, EQ Program presets, and Save to Flash.

## Repository Structure
```text
├── app/
│   ├── build.gradle.kts              # Universal 3-ABI Android + automatic Rust NDK build task
│   └── src/
│       ├── main/
│       │   ├── cpp/                  # C++17 USB Direct UAC1/2, Oboe/AAudio fallback, AudioRouter, JNI
│       │   ├── java/dev/pul/hiresplayer/
│       │   │   ├── audio/            # NativeAudioBridge (JNI) & Media3 HiResPlaybackService
│       │   │   ├── config/           # Atomic JSON PersistentConfigStore
│       │   │   ├── model/            # FLAC, AppConfig, AudioPath & SignalChain models
│       │   │   ├── scanner/          # Dual-gate FLAC-only SAF/Local scanner
│       │   │   ├── ui/               # Samsung Music One UI screens, components & OLED theme
│       │   │   ├── usb/              # Universal UAC1/UAC2 UsbDacManager
│       │   │   └── viewmodel/        # PlayerViewModel
│       │   └── res/                  # Adaptive Auralis vector icon, themes, USB device filter
│       └── test/                     # JUnit tests (FLAC validation & config round-trip)
├── crates/
│   └── hires-audio-core/             # Rust core (claxon FLAC, rtrb ring, PEQ/resampler, JA11 HID, C FFI)
└── tests/
    ├── audit_contracts.py            # 1:1 Rust FFI & Kotlin↔C++ JNI contract verifier
    └── cpp_host_test.cpp             # Host C++17 + Rust staticlib integration test
```

## Building From Source
### Prerequisites
1. **JDK 17+** (tested with Eclipse Temurin JDK 21).
2. **Android SDK** Platform 35, Build-Tools `35.0.1`, **Android NDK `27.2.12479018`**, and **CMake `3.22.1`**.
3. **Rust toolchain** with Android targets (no `cargo-ndk` needed — Gradle invokes NDK LLVM linkers directly):
   ```bash
   rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
   ```

### Build & Test
```bash
# Run Rust core unit tests
cargo test --manifest-path crates/hires-audio-core/Cargo.toml

# Verify FFI & JNI contracts
python tests/audit_contracts.py

# Run Android unit tests & build Universal 3-ABI APK
./gradlew testDebugUnitTest assembleDebug
```
The compiled Universal APK will be generated at `app/build/outputs/apk/debug/app-debug.apk`.
