// Host C++17 + Linked Rust Core Verification Test for dev.pul.hiresplayer
// Verifies:
// 1. All C++17 headers & sources compile cleanly with -std=c++17 -Wall -Wextra against JDK <jni.h> & hires_audio_core.h
// 2. UAC2 USB Descriptor parsing for KT02H20 (24-bit/96kHz bit-perfect selection + badge)
// 3. UAC2 + HID USB Descriptor parsing for FiiO JA11 (0x2972:0x0102, 24-bit/192kHz + HID interface + HW vol/preamp/PEQ)
// 4. Hot-plug attach/detach & AudioRouter seamless fallback to AAUDIO • BLUETOOTH / SYSTEM

#include <cassert>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

#include "audio_router.h"
#include "uac_descriptors.h"

static std::vector<uint8_t> build_mock_uac2_descriptors(bool include_hid) {
    std::vector<uint8_t> d;
    auto push = [&](std::initializer_list<uint8_t> bytes) {
        d.insert(d.end(), bytes.begin(), bytes.end());
    };

    // Standard Configuration Descriptor (9 bytes)
    push({9, 0x02, 0x00, 0x00, static_cast<uint8_t>(include_hid ? 3 : 2), 1, 0, 0x80, 50});

    // Interface 0, Alt 0: Audio Control (UAC 2.0: class=0x01, sub=0x01, proto=0x20)
    push({9, 0x04, 0, 0, 0, 0x01, 0x01, 0x20, 0});
    // CS_INTERFACE Clock Source (subtype=0x0A, bClockID=0x10)
    push({8, 0x24, 0x0A, 0x10, 0x03, 0x07, 0x00, 0x00});

    // Interface 1, Alt 0: Audio Streaming Zero-Bandwidth
    push({9, 0x04, 1, 0, 0, 0x01, 0x02, 0x20, 0});

    // Interface 1, Alt 1: Audio Streaming 16-bit S16LE Stereo (subslot=2, bits=16)
    push({9, 0x04, 1, 1, 1, 0x01, 0x02, 0x20, 0});
    push({16, 0x24, 0x01, 0x01, 0x00, 0x01, 0x01, 0x00, 0x00, 0x00, 0x02, 0x03, 0x00, 0x00, 0x00, 0x00});
    push({6, 0x24, 0x02, 0x01, 2, 16});
    push({7, 0x05, 0x01, 0x05, 0x00, 0x02, 0x01}); // Iso OUT EP 0x01, maxPkt 512

    // Interface 1, Alt 2: Audio Streaming 24-bit S24_3LE Stereo (subslot=3, bits=24) + Async Feedback IN EP 0x81
    push({9, 0x04, 1, 2, 2, 0x01, 0x02, 0x20, 0});
    push({16, 0x24, 0x01, 0x01, 0x00, 0x01, 0x01, 0x00, 0x00, 0x00, 0x02, 0x03, 0x00, 0x00, 0x00, 0x00});
    push({6, 0x24, 0x02, 0x01, 3, 24});
    push({7, 0x05, 0x01, 0x05, 0x80, 0x03, 0x01}); // Iso OUT EP 0x01, maxPkt 896
    push({7, 0x05, 0x81, 0x11, 0x04, 0x00, 0x04}); // Iso Feedback IN EP 0x81

    if (include_hid) {
        // Interface 2, Alt 0: HID Control (FiiO JA11 MI_02)
        push({9, 0x04, 2, 0, 2, 0x03, 0x00, 0x00, 0});
        push({7, 0x05, 0x02, 0x03, 64, 0, 1}); // Interrupt OUT EP 0x02
        push({7, 0x05, 0x82, 0x03, 64, 0, 1}); // Interrupt IN  EP 0x82
    }
    return d;
}

int main() {
    using namespace hires;

    // 1. Test KT02H20 UAC2 descriptor parsing & bit-perfect 96kHz/24-bit alt setting selection
    auto ktDesc = build_mock_uac2_descriptors(false);
    auto ktDev = parse_uac_descriptors(ktDesc.data(), ktDesc.size(), kVidKtMicro, 0x0220, "KT02H20 Hi-Res DAC");
    assert(ktDev.valid_audio_dac());
    assert(ktDev.dac_kind == DacKind::Kt02h20);
    assert(ktDev.uac_version == UacVersion::Uac2);
    assert(ktDev.default_clock_source_id == 0x10);
    assert(ktDev.playback_alts.size() == 2);

    const UacAltSetting* alt24 = select_best_alt_setting(ktDev, 96000, 24, 2);
    assert(alt24 != nullptr && alt24->alt_setting == 2 && alt24->pcm_format == UsbPcmFormat::S24_3LE);
    const UacAltSetting* alt16 = select_best_alt_setting(ktDev, 44100, 16, 2);
    assert(alt16 != nullptr && alt16->alt_setting == 1 && alt16->pcm_format == UsbPcmFormat::S16LE);

    // 2. Test FiiO JA11 UAC2 + HID descriptor parsing (VID 0x2972 / PID 0x0102)
    auto jaDesc = build_mock_uac2_descriptors(true);
    auto jaDev = parse_uac_descriptors(jaDesc.data(), jaDesc.size(), kVidFiio, kPidJa11Uac2, "JadeAudio JA11");
    assert(jaDev.valid_audio_dac());
    assert(jaDev.dac_kind == DacKind::FiioJa11);
    assert(jaDev.hid.present && jaDev.hid.interface_number == 2 && jaDev.hid.ep_out == 0x02 && jaDev.hid.ep_in == 0x82);
    const UacAltSetting* ja192 = select_best_alt_setting(jaDev, 192000, 24, 2);
    assert(ja192 != nullptr && ja192->alt_setting == 2);

    // 3. Test AudioRouter hot-plug badge transitions & JA11 HID commands linked against Rust staticlib!
    AudioRouter router(8192);
    auto st0 = router.get_path_status();
    assert(st0.badge_text == "AAUDIO \xE2\x80\xA2 BLUETOOTH / SYSTEM");

    assert(router.attach_usb_dac(42, ktDesc.data(), ktDesc.size(), kVidKtMicro, 0x0220, "KT02H20"));
    auto stKt = router.get_path_status();
    assert(stKt.dac_kind == DacKind::Kt02h20);
    assert(stKt.badge_text.find("USB DIRECT \xE2\x80\xA2 KT02H20") == 0);

    router.detach_usb_dac();
    assert(router.get_path_status().badge_text == "AAUDIO \xE2\x80\xA2 BLUETOOTH / SYSTEM");

    assert(router.attach_usb_dac(43, jaDesc.data(), jaDesc.size(), kVidFiio, kPidJa11Uac2, "FiiO JA11"));
    assert(router.ja11_set_hw_volume(50));
    assert(router.ja11_set_eq_program(3));
    assert(router.ja11_set_preamp(-5.0f));
    assert(router.ja11_set_peq_band({0, 0, 21.0f, 3.3f, 0.5f}));
    assert(router.ja11_save_flash());
    auto stJa = router.get_path_status();
    assert(stJa.dac_kind == DacKind::FiioJa11);
    assert(stJa.badge_text.find("USB DIRECT \xE2\x80\xA2 FiiO JA11") == 0);

    // 4. Test v1.3.0 Universal DAC Hardware Volume, Forced Sample Rate / Bit-Depth & Salt-style Signal Chain Telemetry
    router.set_forced_sample_rate(96000);
    router.set_forced_bit_depth(24);
    assert(router.set_usb_hardware_volume_pct(72));
    std::string chain = router.get_signal_chain_packed();
    assert(chain.find("FiiO JA11") != std::string::npos);
    assert(chain.find("|72|") != std::string::npos);
    router.set_forced_sample_rate(0);
    router.set_forced_bit_depth(0);

    // 5. Test Universal DAC Friendly Label (CX31993 / ALC5686 / Apple / Generic UAC2)
    auto cxDev = parse_uac_descriptors(ktDesc.data(), ktDesc.size(), 0x0572, 0x1601, "CX31993 Pro DAC");
    assert(cxDev.valid_audio_dac());
    assert(friendly_dac_label(cxDev.vid, cxDev.pid, cxDev.dac_kind, cxDev.product_name).find("CX31993") != std::string::npos);
    assert(!cxDev.describe_modes().empty());

    std::printf("[PASS] C++17 + Rust FFI host verification PASSED (Universal UAC2 HW Vol, SR/Bit-Depth, Signal Chain, KT02H20, FiiO JA11)\n");
    return 0;
}
