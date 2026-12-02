<div align="center">

# 🎵 Auralis

**Lossless Hi-Res FLAC Music Player for Android with Universal Direct USB DAC Bypass**

[![Version](https://img.shields.io/badge/Version-v1.3.0-emerald?style=for-the-badge)](../../releases)
[![Android](https://img.shields.io/badge/Android-13%2B%20(API%2033--35)-3DDC84?style=for-the-badge&logo=android&logoColor=white)](https://www.android.com/)
[![ABI](https://img.shields.io/badge/ABI-arm64%20%7C%20armv7%20%7C%20x86__64-blueviolet?style=for-the-badge)](#installation-for-users)
[![Rust](https://img.shields.io/badge/Audio%20Core-Rust-DEA584?style=for-the-badge&logo=rust&logoColor=black)](crates/hires-audio-core)
[![C++17](https://img.shields.io/badge/USB%20Engine-C%2B%2B17-00599C?style=for-the-badge&logo=cplusplus&logoColor=white)](app/src/main/cpp)
[![Kotlin](https://img.shields.io/badge/UI-Jetpack%20Compose-7F52FF?style=for-the-badge&logo=kotlin&logoColor=white)](app/src/main/java/dev/pul/hiresplayer)

*Pure bit-perfect FLAC playback • Direct hardware USB DAC volume • Samsung One UI OLED Dark design*

![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg?style=for-the-badge)


</div>

---

## ✨ Why Auralis?

Most Android music players send audio through Android's system mixer, which resamples your lossless files and compresses dynamic range. **Auralis** talks directly to your USB-C DAC in **bit-perfect mode** while staying super clean and easy to use.

- **🎧 Universal USB DAC Bypass** — Streams directly to any UAC1 / UAC2 USB-C dongle without Android AudioFlinger resampling. Automatically hands the DAC back to Android when paused so Spotify, YouTube, and other apps still work seamlessly.
- **🔊 True Hardware DAC Volume** — Controls your DAC's built-in hardware amplifier directly (UAC1/UAC2 Feature Unit + FiiO JA11 HID) instead of lowering digital software volume. Even your phone's physical **Volume + / −** buttons adjust the DAC hardware directly!
- **🎛️ Sample Rate, Bit-Depth & Live Signal Path** — Lock output to **Auto (Bit-Perfect)** or choose `44.1 kHz – 384 kHz` and `16 / 24 / 32-bit`. Tap the audio badge anytime to inspect the live 4-stage audio pipeline.
- **💎 Strict FLAC-Only Library** — Add any folder on internal storage, SD card, or USB OTG. Strictly verifies real `.flac` files (`fLaC` header check) so lossy junk never clutters your hi-res library.
- **🌙 Samsung Music One UI OLED Design** — True `#000000` OLED dark UI, floating album-art-tinted mini-player pill, dedicated full-screen settings, and Android Media3 Live Media Pill support.
- **🎚️ Built-in 5-Band PEQ & FiiO JA11 Hardware DSP** — Real-time parametric EQ with Auto Preamp, plus native HID hardware tuning (HW Volume, Preamp, 5-band PEQ, Flash Save) for FiiO JA11 / JCally JM12.

---

## 📲 Installation (For Users)

No coding required!

1. Open the **[Releases](../../releases)** page and download the latest `Auralis-v1.3.0-release.apk` (Universal APK — works on almost all modern Android 13–15 phones).
2. Install the APK on your phone.
3. Open **Auralis** → tap **Add Folder** and select the folder where your `.flac` files live.
4. Plug in your USB-C DAC and tap **Allow** on the USB permission prompt. Done!

> **Tip:** Tap the **Audio Path Badge** at the top of the screen anytime to view your live bit-perfect signal chain or adjust DAC hardware volume.

---

## 🔌 Supported USB DACs

Works out of the box with **any standard UAC1 / UAC2 USB Audio DAC**, including:

| Chipset / Dongle | USB Direct Bit-Perfect | Hardware Volume (UAC / HID) | Hardware PEQ (HID) |
| :--- | :---: | :---: | :---: |
| **FiiO JA11 / JCally JM12** (`0x2972`) | ✅ Up to 384 kHz / 32-bit | ✅ UAC + HID (0–60) | ✅ 5-Band + Flash |
| **KT02H20** (`0x31B2`) | ✅ Up to 384 kHz / 32-bit | ✅ UAC Feature Unit | — (Local PEQ) |
| **CX31993 / Realtek ALC5686 & ALC4050** | ✅ Up to 384 kHz / 32-bit | ✅ UAC Feature Unit | — (Local PEQ) |
| **Cirrus Logic CS43131 / ESS ES9281** | ✅ Up to 384 kHz / 32-bit | ✅ UAC Feature Unit | — (Local PEQ) |
| **Apple USB-C Dongle & Generic UAC1/2** | ✅ Native Rate | ✅ UAC Feature Unit | — (Local PEQ) |
| **Bluetooth TWS & Phone Speakers** | ⚡ Low-Latency Oboe / AAudio Fallback | — | ✅ Local 5-Band PEQ |

---

## 🧠 How the Audio Engine Works

```mermaid
flowchart LR
    A["FLAC File<br/>16/24-bit Lossless"] --> B["Rust Core<br/>claxon Decoder + SPSC Ring"]
    B --> C{"DSP / Resampler<br/>Bypassable"}
    C -->|"Bit-Perfect / PEQ"| D["C++17 AudioRouter<br/>JNI Bridge"]
    D -->|"USB DAC Connected"| E["USB Direct UAC1/2<br/>usbdevfs + HW Vol"]
    D -->|"TWS / Speaker"| F["Google Oboe<br/>AAudio Low-Latency"]
```

---

## 🛠️ Build From Source (For Developers)

Want to compile Auralis yourself? Follow these 3 quick steps:

### 1. Install Requirements
- **JDK 17+** (e.g. Eclipse Temurin JDK 21)
- **Android Studio / SDK** with Platform `35`, Build-Tools `35.0.1`, **NDK `27.2.12479018`**, and **CMake `3.22.1`**
- **Rust** ([rustup.rs](https://rustup.rs)) with Android targets:
  ```bash
  rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
  ```

### 2. Clone & Build APK
```bash
git clone https://github.com/pul880471/Auralis-Music.git
cd Auralis-Music
./gradlew testDebugUnitTest assembleDebug
```
> Gradle automatically compiles the Rust core for all 3 ABIs (`arm64-v8a`, `armeabi-v7a`, `x86_64`), builds the C++17 NDK + Oboe bridge, runs tests, and outputs the APK to `app/build/outputs/apk/debug/app-debug.apk`.

### 3. Optional Verification Tests
```bash
# Rust decoder, resampler, PEQ & JA11 HID unit tests
cargo test --manifest-path crates/hires-audio-core/Cargo.toml

# Verify 1:1 Rust FFI & Kotlin-C++ JNI contracts
python tests/audit_contracts.py
```

<details>
<summary><b>📂 Project Structure (Click to expand)</b></summary>

```text
├── app/
│   ├── build.gradle.kts              # Universal 3-ABI Android + automatic Rust NDK build
│   └── src/main/
│       ├── cpp/                      # C++17 USB Direct UAC1/2, Oboe/AAudio, AudioRouter, JNI
│       ├── java/dev/pul/hiresplayer/ # Kotlin + Jetpack Compose One UI, Media3, SAF Scanner
│       └── res/                      # Auralis adaptive vector icon, OLED theme, USB filter
├── crates/hires-audio-core/          # Rust FLAC decoder, SPSC ring, Hermite resampler, PEQ, JA11 HID
└── tests/                            # FFI/JNI contract auditor & C++17 host integration test
```

</details>

---

## 🤝 Contributing

Issues, PRs, and USB DAC compatibility reports are always welcome! If you test Auralis with a new USB-C DAC dongle, feel free to open an issue sharing your DAC model and results.
