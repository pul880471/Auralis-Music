#pragma once

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <string>
#include <vector>

namespace hires {

// Known USB Audio DAC identifiers
static constexpr uint16_t kVidFiio       = 0x2972;
static constexpr uint16_t kPidJa11Uac2   = 0x0102;
static constexpr uint16_t kPidJa11Uac1   = 0x0101;
static constexpr uint16_t kVidKtMicro    = 0x31B2; // KT02H20 / KTMicro family
static constexpr uint16_t kVidKtMicroAlt = 0x22E8;

enum class DacKind : int32_t {
    None        = 0,
    GenericUac  = 1,
    Kt02h20     = 2,
    FiioJa11    = 3
};

enum class UacVersion : uint8_t {
    Unknown = 0,
    Uac1    = 1,
    Uac2    = 2
};

enum class UsbPcmFormat : uint8_t {
    Unknown  = 0,
    S16LE    = 1, // 2 bytes/sample (16-bit)
    S24_3LE  = 2, // 3 bytes/sample packed (24-bit)
    S32LE    = 3  // 4 bytes/sample container (24-bit or 32-bit)
};

struct UacAltSetting {
    uint8_t  interface_number = 0;
    uint8_t  alt_setting      = 0;
    uint8_t  endpoint_addr    = 0;     // OUT isochronous endpoint (bit 7 == 0)
    uint8_t  feedback_ep_addr = 0;     // Optional IN feedback endpoint for async UAC2
    uint16_t max_packet_size  = 0;
    uint8_t  interval         = 1;     // bInterval
    uint8_t  channels         = 2;
    uint8_t  subframe_bytes   = 0;     // bSubframeSize (UAC1) or bSubslotSize (UAC2): 2, 3, or 4
    uint8_t  bit_resolution   = 0;     // 16, 24, or 32
    uint8_t  clock_source_id  = 0;     // UAC2 Clock Source entity ID
    uint8_t  terminal_link    = 0;     // bTerminalLink
    bool     is_continuous_sr = false;
    uint32_t min_sample_rate  = 0;
    uint32_t max_sample_rate  = 0;
    std::vector<uint32_t> discrete_rates;
    UsbPcmFormat pcm_format   = UsbPcmFormat::Unknown;
    UacVersion   uac_version  = UacVersion::Unknown;

    bool supports_rate(uint32_t sr) const {
        if (uac_version == UacVersion::Uac2 && discrete_rates.empty() && !is_continuous_sr) {
            // UAC2 sample rates live on the Clock Source (queried via CS_SAM_FREQ_CONTROL range);
            // standard Hi-Res UAC2 DACs (KT02H20, FiiO JA11) support 44.1k .. 384kHz.
            return sr == 44100 || sr == 48000 || sr == 88200 || sr == 96000 ||
                   sr == 176400 || sr == 192000 || sr == 352800 || sr == 384000;
        }
        if (is_continuous_sr && sr >= min_sample_rate && sr <= max_sample_rate) {
            return true;
        }
        for (uint32_t r : discrete_rates) {
            if (r == sr) return true;
        }
        return false;
    }
};

struct UsbHidInterfaceInfo {
    bool     present          = false;
    uint8_t  interface_number = 0;
    uint8_t  ep_in            = 0;
    uint8_t  ep_out           = 0;
    uint16_t max_packet_in    = 64;
    uint16_t max_packet_out   = 64;
};

struct ParsedUsbAudioDevice {
    uint16_t    vid = 0;
    uint16_t    pid = 0;
    DacKind     dac_kind = DacKind::None;
    UacVersion  uac_version = UacVersion::Unknown;
    uint8_t     audio_control_iface = 0;
    uint8_t     default_clock_source_id = 0;
    std::vector<uint8_t> feature_unit_ids;
    std::vector<UacAltSetting> playback_alts;
    UsbHidInterfaceInfo hid{};
    std::string product_name;

    bool valid_audio_dac() const {
        return !playback_alts.empty();
    }

    std::string describe_modes() const {
        std::string out;
        for (size_t i = 0; i < playback_alts.size(); ++i) {
            const auto& a = playback_alts[i];
            if (i > 0) out += " • ";
            const char* fmt = (a.pcm_format == UsbPcmFormat::S16LE) ? "S16LE" :
                              (a.pcm_format == UsbPcmFormat::S24_3LE) ? "S24_3LE" : "S32LE";
            out += "Alt" + std::to_string(a.alt_setting) + ":" + std::to_string(a.bit_resolution) + "b(" + fmt + ")";
        }
        return out.empty() ? "None" : out;
    }
};

inline std::string friendly_dac_label(uint16_t vid, uint16_t pid, DacKind kind, const std::string& product_name) {
    if (kind == DacKind::FiioJa11) return "FiiO JA11";
    if (kind == DacKind::Kt02h20) return "KT02H20";
    std::string upper = product_name;
    for (char& c : upper) { if (c >= 'a' && c <= 'z') c = static_cast<char>(c - 'a' + 'A'); }
    if (vid == 0x05AC && pid == 0x110A) return "Apple USB-C DAC";
    if (vid == 0x0572 || vid == 0x3302 || upper.find("CX31993") != std::string::npos) return "CX31993 DAC";
    if (vid == 0x0BDA || upper.find("ALC5686") != std::string::npos || upper.find("ALC4050") != std::string::npos) {
        return product_name.empty() ? "Realtek USB DAC" : product_name;
    }
    if (vid == 0x2FC6 || vid == 0x31E5 || upper.find("CS43131") != std::string::npos) {
        return product_name.empty() ? "Cirrus CS43131 DAC" : product_name;
    }
    if (vid == 0x262A || upper.find("ES9281") != std::string::npos || upper.find("SAVITECH") != std::string::npos) {
        return product_name.empty() ? "ESS/Savitech DAC" : product_name;
    }
    if (!product_name.empty()) return product_name;
    char hex[32];
    std::snprintf(hex, sizeof(hex), "USB DAC %04X:%04X", vid, pid);
    return hex;
}

inline DacKind identify_dac_kind(uint16_t vid, uint16_t pid, const std::string& product_name) {
    if (vid == kVidFiio && (pid == kPidJa11Uac2 || pid == kPidJa11Uac1)) {
        return DacKind::FiioJa11;
    }
    std::string upper = product_name;
    for (char& c : upper) {
        if (c >= 'a' && c <= 'z') c = static_cast<char>(c - 'a' + 'A');
    }
    if (upper.find("JA11") != std::string::npos || upper.find("JM12") != std::string::npos) {
        return DacKind::FiioJa11;
    }
    if (vid == kVidKtMicro || vid == kVidKtMicroAlt ||
        upper.find("KT02H20") != std::string::npos || upper.find("KT_USB") != std::string::npos) {
        return DacKind::Kt02h20;
    }
    return DacKind::GenericUac;
}

inline UsbPcmFormat classify_pcm_format(uint8_t subframe_bytes, uint8_t bit_resolution) {
    if (subframe_bytes == 2 && bit_resolution <= 16) return UsbPcmFormat::S16LE;
    if (subframe_bytes == 3 && bit_resolution <= 24) return UsbPcmFormat::S24_3LE;
    if (subframe_bytes == 4 && bit_resolution <= 32) return UsbPcmFormat::S32LE;
    return UsbPcmFormat::Unknown;
}

/// Parses raw USB descriptors (as returned by Android UsbDeviceConnection.getRawDescriptors()
/// or Linux /dev/bus/usb descriptor stream) covering both UAC 1.0 and UAC 2.0 PCM streaming
/// alternate settings plus any companion HID control interface (for FiiO JA11).
inline ParsedUsbAudioDevice parse_uac_descriptors(
    const uint8_t* raw,
    size_t len,
    uint16_t vid,
    uint16_t pid,
    const std::string& product_name
) {
    ParsedUsbAudioDevice dev{};
    dev.vid = vid;
    dev.pid = pid;
    dev.product_name = product_name;
    dev.dac_kind = identify_dac_kind(vid, pid, product_name);

    if (!raw || len < 9) {
        return dev;
    }

    // Track current interface context while walking standard USB TLV descriptor chain
    bool in_audio_control = false;
    bool in_audio_streaming = false;
    bool in_hid_iface = false;
    uint8_t cur_iface_num = 0;
    uint8_t cur_alt_setting = 0;
    uint8_t cur_iface_proto = 0; // 0x00=UAC1, 0x20=UAC2
    UacAltSetting cur_alt{};
    bool cur_alt_has_format = false;
    bool cur_alt_has_out_ep = false;
    bool cur_alt_pcm = false;

    auto flush_cur_alt = [&]() {
        if (in_audio_streaming && cur_alt_setting != 0 && cur_alt_has_format && cur_alt_has_out_ep && cur_alt_pcm) {
            if (cur_alt.clock_source_id == 0) {
                cur_alt.clock_source_id = dev.default_clock_source_id;
            }
            cur_alt.pcm_format = classify_pcm_format(cur_alt.subframe_bytes, cur_alt.bit_resolution);
            if (cur_alt.pcm_format != UsbPcmFormat::Unknown) {
                dev.playback_alts.push_back(cur_alt);
            }
        }
        cur_alt = {};
        cur_alt_has_format = false;
        cur_alt_has_out_ep = false;
        cur_alt_pcm = false;
    };

    size_t off = 0;
    while (off + 2 <= len) {
        uint8_t bLength = raw[off];
        uint8_t bDescriptorType = raw[off + 1];
        if (bLength < 2 || off + bLength > len) {
            break;
        }
        const uint8_t* d = raw + off;

        if (bDescriptorType == 0x04 && bLength >= 9) {
            // Standard Interface Descriptor
            flush_cur_alt();
            cur_iface_num   = d[2];
            cur_alt_setting = d[3];
            uint8_t bClass  = d[5];
            uint8_t bSub    = d[6];
            cur_iface_proto = d[7];

            in_audio_control   = (bClass == 0x01 && bSub == 0x01);
            in_audio_streaming = (bClass == 0x01 && bSub == 0x02);
            in_hid_iface       = (bClass == 0x03);

            if (in_audio_control) {
                dev.audio_control_iface = cur_iface_num;
                if (cur_iface_proto == 0x20) dev.uac_version = UacVersion::Uac2;
                else if (dev.uac_version == UacVersion::Unknown) dev.uac_version = UacVersion::Uac1;
            } else if (in_audio_streaming) {
                cur_alt.interface_number = cur_iface_num;
                cur_alt.alt_setting      = cur_alt_setting;
                cur_alt.uac_version      = (cur_iface_proto == 0x20) ? UacVersion::Uac2 : UacVersion::Uac1;
                if (cur_iface_proto == 0x20) dev.uac_version = UacVersion::Uac2;
                else if (dev.uac_version == UacVersion::Unknown) dev.uac_version = UacVersion::Uac1;
            } else if (in_hid_iface && !dev.hid.present) {
                dev.hid.present = true;
                dev.hid.interface_number = cur_iface_num;
            }
        } else if (bDescriptorType == 0x24 && bLength >= 3) {
            // Class-Specific Interface Descriptor (CS_INTERFACE)
            uint8_t subtype = d[2];
            if (in_audio_control) {
                // UAC 1.0 & UAC 2.0 Feature Unit Descriptor (subtype 0x06, bUnitID at d[3])
                if (subtype == 0x06 && bLength >= 6) {
                    uint8_t fu_id = d[3];
                    if (std::find(dev.feature_unit_ids.begin(), dev.feature_unit_ids.end(), fu_id) == dev.feature_unit_ids.end()) {
                        dev.feature_unit_ids.push_back(fu_id);
                    }
                }
                // UAC 2.0 Clock Source Descriptor (subtype 0x0A)
                if (cur_iface_proto == 0x20 && subtype == 0x0A && bLength >= 8) {
                    if (dev.default_clock_source_id == 0) {
                        dev.default_clock_source_id = d[3]; // bClockID
                    }
                }
            } else if (in_audio_streaming) {
                if (subtype == 0x01) {
                    // AS_GENERAL
                    if (cur_alt.uac_version == UacVersion::Uac2 && bLength >= 16) {
                        cur_alt.terminal_link = d[3];
                        uint8_t format_type = d[5];
                        uint32_t bmFormats = static_cast<uint32_t>(d[6]) |
                                             (static_cast<uint32_t>(d[7]) << 8) |
                                             (static_cast<uint32_t>(d[8]) << 16) |
                                             (static_cast<uint32_t>(d[9]) << 24);
                        cur_alt.channels = d[10];
                        cur_alt_pcm = (format_type == 1) && ((bmFormats & 0x01u) != 0); // PCM bit 0
                    } else if (bLength >= 7) {
                        // UAC 1.0 AS_GENERAL
                        cur_alt.terminal_link = d[3];
                        uint16_t wFormatTag = static_cast<uint16_t>(d[5]) | (static_cast<uint16_t>(d[6]) << 8);
                        cur_alt_pcm = (wFormatTag == 0x0001); // PCM
                    }
                } else if (subtype == 0x02) {
                    // FORMAT_TYPE
                    if (cur_alt.uac_version == UacVersion::Uac2 && bLength >= 6) {
                        uint8_t fmt_type = d[3];
                        if (fmt_type == 1) {
                            cur_alt.subframe_bytes = d[4]; // bSubslotSize
                            cur_alt.bit_resolution = d[5]; // bBitResolution
                            cur_alt_has_format = true;
                        }
                    } else if (bLength >= 11) {
                        // UAC 1.0 FORMAT_TYPE_I
                        uint8_t fmt_type = d[3];
                        if (fmt_type == 1) {
                            cur_alt.channels       = d[4];
                            cur_alt.subframe_bytes = d[5]; // bSubframeSize
                            cur_alt.bit_resolution = d[6]; // bBitResolution
                            uint8_t tSamFreqType   = d[7];
                            if (tSamFreqType == 0 && bLength >= 14) {
                                cur_alt.is_continuous_sr = true;
                                cur_alt.min_sample_rate = static_cast<uint32_t>(d[8]) |
                                                          (static_cast<uint32_t>(d[9]) << 8) |
                                                          (static_cast<uint32_t>(d[10]) << 16);
                                cur_alt.max_sample_rate = static_cast<uint32_t>(d[11]) |
                                                          (static_cast<uint32_t>(d[12]) << 8) |
                                                          (static_cast<uint32_t>(d[13]) << 16);
                            } else {
                                for (uint8_t i = 0; i < tSamFreqType && (8 + (i + 1) * 3) <= bLength; ++i) {
                                    size_t base = 8 + static_cast<size_t>(i) * 3;
                                    uint32_t sr = static_cast<uint32_t>(d[base]) |
                                                  (static_cast<uint32_t>(d[base + 1]) << 8) |
                                                  (static_cast<uint32_t>(d[base + 2]) << 16);
                                    cur_alt.discrete_rates.push_back(sr);
                                }
                            }
                            cur_alt_has_format = true;
                        }
                    }
                }
            }
        } else if (bDescriptorType == 0x05 && bLength >= 7) {
            // Standard Endpoint Descriptor
            uint8_t ep_addr  = d[2];
            uint8_t bmAttr   = d[3];
            uint16_t max_pkt = static_cast<uint16_t>(d[4]) | (static_cast<uint16_t>(d[5]) << 8);
            uint8_t interval = d[6];
            uint8_t xfer     = bmAttr & 0x03;

            if (in_audio_streaming && xfer == 0x01 /* Isochronous */) {
                bool is_in = (ep_addr & 0x80) != 0;
                if (!is_in) {
                    cur_alt.endpoint_addr   = ep_addr;
                    // USB 2.0 High-Speed ISO max packet = (bits 10..0) * (1 + bits 12..11)
                    uint16_t base_pkt = static_cast<uint16_t>(max_pkt & 0x07FFu);
                    uint16_t mult     = static_cast<uint16_t>(1u + ((max_pkt >> 11) & 0x03u));
                    cur_alt.max_packet_size = static_cast<uint16_t>(base_pkt * mult);
                    cur_alt.interval        = interval > 0 ? interval : 1;
                    cur_alt_has_out_ep      = true;
                } else {
                    // Explicit async feedback IN endpoint
                    cur_alt.feedback_ep_addr = ep_addr;
                }
            } else if (in_hid_iface && xfer == 0x03 /* Interrupt */) {
                bool is_in = (ep_addr & 0x80) != 0;
                if (is_in && dev.hid.ep_in == 0) {
                    dev.hid.ep_in = ep_addr;
                    dev.hid.max_packet_in = max_pkt;
                } else if (!is_in && dev.hid.ep_out == 0) {
                    dev.hid.ep_out = ep_addr;
                    dev.hid.max_packet_out = max_pkt;
                }
            }
        }

        off += bLength;
    }

    flush_cur_alt();
    return dev;
}

/// Selects the optimal bit-perfect PCM alternateSetting matching target sample rate, bit depth,
/// and channels without resampling. Prefers exact bit depth match, then clean container promotion
/// (e.g. 24-bit stream in S24_3LE or S32LE container without truncation).
inline const UacAltSetting* select_best_alt_setting(
    const ParsedUsbAudioDevice& dev,
    uint32_t target_sr,
    uint32_t target_bits,
    uint32_t target_channels
) {
    const UacAltSetting* best = nullptr;
    int best_score = -10000;

    for (const auto& alt : dev.playback_alts) {
        if (!alt.supports_rate(target_sr)) {
            continue;
        }
        int score = 0;
        if (alt.channels == target_channels) score += 100;
        else if (alt.channels >= target_channels) score += 40;
        else continue;

        if (alt.bit_resolution == target_bits) {
            score += 120; // Exact bit-depth match (e.g., 24-bit on 24-bit or 16-bit on 16-bit)
        } else if (alt.bit_resolution > target_bits) {
            // Lossless container promotion (e.g. 16-bit -> 24-bit/32-bit zero-padded LSBs)
            score += 70 - static_cast<int>(alt.bit_resolution - target_bits);
        } else {
            // Bit truncation (avoid unless no better alt exists)
            score -= 80;
        }

        // Prefer packed S24_3LE or S32LE cleanly; UAC2 preferred over UAC1
        if (alt.uac_version == UacVersion::Uac2) score += 20;
        if (alt.feedback_ep_addr != 0) score += 10; // Async clocking preferred for lower jitter

        if (score > best_score) {
            best_score = score;
            best = &alt;
        }
    }
    return best;
}

} // namespace hires
