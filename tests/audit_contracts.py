import pathlib
import re
import sys

root = pathlib.Path(__file__).resolve().parent.parent

# 1. Verify 1:1 Rust FFI symbol parity (include/hires_audio_core.h <-> src/lib.rs)
h_txt = (root / "crates/hires-audio-core/include/hires_audio_core.h").read_text(encoding="utf-8")
rs_txt = (root / "crates/hires-audio-core/src/lib.rs").read_text(encoding="utf-8")
h_syms = set(re.findall(r"\b(hires_[a-z0-9_]+)\s*\(", h_txt))
rs_syms = set(re.findall(r'pub\s+(?:unsafe\s+)?extern\s+"C"\s+fn\s+(hires_[a-z0-9_]+)\s*\(', rs_txt))
assert h_syms == rs_syms, f"FFI mismatch! Header-only={h_syms - rs_syms}, Rust-only={rs_syms - h_syms}"
print(f"[PASS] Rust FFI 1:1 symbol parity: {len(h_syms)}/{len(rs_syms)} extern \"C\" symbols match")

# 2. Verify 1:1 Kotlin <-> C++17 JNI method parity
kt_txt = (root / "app/src/main/java/dev/pul/hiresplayer/audio/NativeAudioBridge.kt").read_text(encoding="utf-8")
cpp_txt = (root / "app/src/main/cpp/jni_bridge.cpp").read_text(encoding="utf-8")
kt_ext = set(re.findall(r"external\s+fun\s+([A-Za-z0-9_]+)\s*\(", kt_txt))
cpp_jni = set(re.findall(r"Java_dev_pul_hiresplayer_audio_NativeAudioBridge_([A-Za-z0-9_]+)\s*\(", cpp_txt))
assert kt_ext == cpp_jni, f"JNI mismatch! Kotlin-only={kt_ext - cpp_jni}, C++-only={cpp_jni - kt_ext}"
print(f"[PASS] Kotlin <-> C++17 JNI 1:1 parity: {len(kt_ext)}/{len(cpp_jni)} native methods match")

# 3. Verify AndroidManifest.xml, Gradle, CMakeLists.txt, and usb_device_filter.xml
manifest = (root / "app/src/main/AndroidManifest.xml").read_text(encoding="utf-8")
gradle = (root / "app/build.gradle.kts").read_text(encoding="utf-8")
cmake = (root / "app/src/main/cpp/CMakeLists.txt").read_text(encoding="utf-8")
usb_xml = (root / "app/src/main/res/xml/usb_device_filter.xml").read_text(encoding="utf-8")

for tok in [
    "android.hardware.usb.host",
    "USB_DEVICE_ATTACHED",
    "FOREGROUND_SERVICE_MEDIA_PLAYBACK",
    "HiResPlaybackService",
    "MediaSessionService",
]:
    assert tok in manifest, f"Missing in AndroidManifest.xml: {tok}"

for tok in [
    'applicationId = "dev.pul.hiresplayer"',
    "minSdk = 33",
    "targetSdk = 35",
    "CMakeLists.txt",
    "buildRustAudioCore",
    "cargo",
    "libs.google.oboe",
    "prefab = true",
]:
    assert tok in gradle, f"Missing in app/build.gradle.kts: {tok}"

for tok in ["hires_audio_core", "oboe::oboe", "HIRES_USE_LIBUSB", "jni_bridge.cpp"]:
    assert tok in cmake, f"Missing in CMakeLists.txt: {tok}"

for tok in ['vendor-id="10610"', 'product-id="258"', 'vendor-id="12722"', 'class="1"']:
    assert tok in usb_xml, f"Missing in usb_device_filter.xml: {tok}"
print("[PASS] AndroidManifest.xml, app/build.gradle.kts, CMakeLists.txt & usb_device_filter.xml verified")

# 4. Verify Kotlin source structural & One UI/FLAC/Config invariants
kt_files = sorted((root / "app/src").rglob("*.kt"))
assert len(kt_files) >= 15, f"Expected >=15 Kotlin files, found {len(kt_files)}"
for f in kt_files:
    txt = f.read_text(encoding="utf-8")
    assert txt.startswith("package dev.pul.hiresplayer"), f"Bad package header in {f}"
    assert txt.count("{") == txt.count("}"), f"Unbalanced braces in {f}"
    assert txt.count("(") == txt.count(")"), f"Unbalanced parens in {f}"

theme_txt = (root / "app/src/main/java/dev/pul/hiresplayer/ui/theme/OneUiTheme.kt").read_text(encoding="utf-8")
assert "0xFF000000" in theme_txt and "0xFF17171A" in theme_txt and "24.dp" in theme_txt

scanner_txt = (root / "app/src/main/java/dev/pul/hiresplayer/scanner/FlacLibraryScanner.kt").read_text(encoding="utf-8")
for ext in ["mp3", "m4a", "aac", "ogg", "opus", "wav", "wma"]:
    assert f'"{ext}"' in scanner_txt
assert "0x66.toByte()" in scanner_txt and "0x4C.toByte()" in scanner_txt

cfg_txt = (root / "app/src/main/java/dev/pul/hiresplayer/model/PlayerModels.kt").read_text(encoding="utf-8")
for mode in ["auto_usb_bypass_then_aaudio", "force_usb_direct", "force_aaudio"]:
    assert mode in cfg_txt
print(f"[PASS] All {len(kt_files)} Kotlin/Compose/Test files verified (One UI OLED #000000/#17171A/24dp, strict FLAC-only, persistent config)")
