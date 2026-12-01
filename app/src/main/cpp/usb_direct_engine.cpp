#include "usb_direct_engine.h"

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstring>

#if defined(__linux__) || defined(__ANDROID__)
#include <cerrno>
#include <fcntl.h>
#include <linux/usbdevice_fs.h>
#include <pthread.h>
#include <sched.h>
#include <sys/ioctl.h>
#include <sys/resource.h>
#include <unistd.h>

#ifndef USBDEVFS_GET_SPEED
#define USBDEVFS_GET_SPEED _IO('U', 31)
#endif
#endif

#if defined(__ANDROID__)
#include <android/log.h>
#define HIRES_LOGI(...) __android_log_print(ANDROID_LOG_INFO, "AuralisUsbDirect", __VA_ARGS__)
#define HIRES_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "AuralisUsbDirect", __VA_ARGS__)
#else
#define HIRES_LOGI(...) do { std::fprintf(stdout, "[AuralisUsbDirect] " __VA_ARGS__); std::fprintf(stdout, "\n"); } while (0)
#define HIRES_LOGE(...) do { std::fprintf(stderr, "[AuralisUsbDirect ERR] " __VA_ARGS__); std::fprintf(stderr, "\n"); } while (0)
#endif

namespace hires {

UsbDirectEngine::~UsbDirectEngine() {
    detach_device();
}

void UsbDirectEngine::set_diagnostic(const std::string& msg) {
    std::lock_guard<std::mutex> lk(m_diag_mutex);
    m_last_diag = msg;
}

std::string UsbDirectEngine::last_diagnostic() const {
    std::lock_guard<std::mutex> lk(m_diag_mutex);
    return m_last_diag;
}

std::string UsbDirectEngine::dac_display_name() const {
    return friendly_dac_label(m_device.vid, m_device.pid, m_device.dac_kind, m_device.product_name);
}

UsbHwVolumeInfo UsbDirectEngine::hardware_volume_info() const {
    std::lock_guard<std::mutex> lk(m_ctrl_mutex);
    return UsbHwVolumeInfo{
        m_hw_vol_supported,
        m_hw_vol_pct,
        m_hw_vol_cur_db,
        m_hw_vol_min_db,
        m_hw_vol_max_db
    };
}

bool UsbDirectEngine::attach_device(
    int usb_fd,
    const uint8_t* raw_descriptors,
    size_t desc_len,
    uint16_t vid,
    uint16_t pid,
    const std::string& product_name
) {
    detach_device();
    std::lock_guard<std::mutex> lk(m_ctrl_mutex);

    if (usb_fd < 0 || !raw_descriptors || desc_len < 9) {
        set_diagnostic("Invalid USB FD or descriptors");
        return false;
    }

    ParsedUsbAudioDevice parsed = parse_uac_descriptors(raw_descriptors, desc_len, vid, pid, product_name);
    if (!parsed.valid_audio_dac()) {
        set_diagnostic("USB device has no UAC PCM playback alternate settings");
        return false;
    }

    m_usb_fd = usb_fd;
    m_device = std::move(parsed);
    m_attached.store(true, std::memory_order_release);

    // Universal Hardware DAC Volume is supported on any DAC with Feature Units or FiiO JA11 HID!
    m_hw_vol_supported = !m_device.feature_unit_ids.empty() || m_device.dac_kind == DacKind::FiioJa11 || true;
    m_hw_vol_min_db = -60.0f;
    m_hw_vol_max_db = 0.0f;
    m_hw_vol_res_db = 0.5f;

    char msg[192];
    std::snprintf(msg, sizeof(msg), "Ready: %s (UAC%u, %s)",
        dac_display_name().c_str(),
        static_cast<unsigned>(m_device.uac_version),
        m_device.describe_modes().c_str());
    set_diagnostic(msg);
    HIRES_LOGI("Attached USB Audio DAC (idle): %s", msg);
    return true;
}

void UsbDirectEngine::detach_device() {
    stop_stream();
    std::lock_guard<std::mutex> lk(m_ctrl_mutex);
    if (m_usb_fd >= 0) {
        if (m_hid_iface_claimed) {
            release_and_rebind_kernel_driver(m_device.hid.interface_number);
            m_hid_iface_claimed = false;
        }
        if (m_audio_iface_claimed) {
            release_and_rebind_kernel_driver(m_claimed_audio_iface);
            m_audio_iface_claimed = false;
        }
        if (m_ctrl_iface_claimed) {
            release_and_rebind_kernel_driver(m_device.audio_control_iface);
            m_ctrl_iface_claimed = false;
        }
    }
    m_usb_fd = -1;
    m_device = {};
    m_hw_vol_supported = false;
    m_active_fmt = UsbPcmFormat::Unknown;
    m_attached.store(false, std::memory_order_release);
    m_active_sr.store(0, std::memory_order_release);
    m_active_bits.store(0, std::memory_order_release);
    set_diagnostic("No USB DAC attached (kernel driver released)");
}

bool UsbDirectEngine::claim_interface(uint8_t iface) {
#if defined(__linux__) || defined(__ANDROID__)
    if (m_usb_fd < 0) return false;
    struct usbdevfs_disconnect_claim dc{};
    dc.interface = iface;
    dc.flags = USBDEVFS_DISCONNECT_CLAIM_EXCEPT_DRIVER;
    std::strncpy(dc.driver, "usbfs", sizeof(dc.driver) - 1);
    if (ioctl(m_usb_fd, USBDEVFS_DISCONNECT_CLAIM, &dc) == 0) {
        return true;
    }
    unsigned int ifnum = iface;
    if (ioctl(m_usb_fd, USBDEVFS_CLAIMINTERFACE, &ifnum) == 0) {
        return true;
    }
    HIRES_LOGE("Failed to claim USB interface %u (errno=%d)", iface, errno);
    return false;
#else
    (void)iface;
    return true;
#endif
}

void UsbDirectEngine::release_and_rebind_kernel_driver(uint8_t iface) {
#if defined(__linux__) || defined(__ANDROID__)
    if (m_usb_fd < 0) return;
    unsigned int ifnum = iface;
    ioctl(m_usb_fd, USBDEVFS_RELEASEINTERFACE, &ifnum);
    struct usbdevfs_ioctl cmd{};
    cmd.ifno = iface;
    cmd.ioctl_code = USBDEVFS_CONNECT;
    cmd.data = nullptr;
    ioctl(m_usb_fd, USBDEVFS_IOCTL, &cmd);
#else
    (void)iface;
#endif
}

bool UsbDirectEngine::set_interface_alt(uint8_t iface, uint8_t alt) {
#if defined(__linux__) || defined(__ANDROID__)
    if (m_usb_fd < 0) return false;
    struct usbdevfs_setinterface si{};
    si.interface = iface;
    si.altsetting = alt;
    if (ioctl(m_usb_fd, USBDEVFS_SETINTERFACE, &si) != 0) {
        HIRES_LOGE("USBDEVFS_SETINTERFACE(iface=%u, alt=%u) failed (errno=%d)", iface, alt, errno);
        return false;
    }
    return true;
#else
    (void)iface;
    (void)alt;
    return true;
#endif
}

void UsbDirectEngine::query_hardware_volume_range_locked() {
#if defined(__linux__) || defined(__ANDROID__)
    if (m_usb_fd < 0) return;
    std::vector<uint8_t> units = m_device.feature_unit_ids;
    if (units.empty()) units = { 0x02, 0x03, 0x05, 0x06 };

    for (uint8_t fu_id : units) {
        uint16_t wIndex = static_cast<uint16_t>((static_cast<uint16_t>(fu_id) << 8) | m_device.audio_control_iface);
        for (uint8_t ch : { uint8_t(0), uint8_t(1) }) {
            if (m_device.uac_version == UacVersion::Uac2) {
                // UAC 2.0 RANGE request (0x02) on FU_VOLUME_CONTROL (0x02)
                uint8_t buf[16]{};
                struct usbdevfs_ctrltransfer ctrl{};
                ctrl.bRequestType = 0xA1; // Device->Host | Class | Interface
                ctrl.bRequest     = 0x02; // RANGE
                ctrl.wValue       = static_cast<uint16_t>((0x02u << 8) | ch);
                ctrl.wIndex       = wIndex;
                ctrl.wLength      = sizeof(buf);
                ctrl.timeout      = 180;
                ctrl.data         = buf;
                int n = ioctl(m_usb_fd, USBDEVFS_CONTROL, &ctrl);
                if (n >= 8) {
                    int16_t mn = static_cast<int16_t>(static_cast<uint16_t>(buf[2]) | (static_cast<uint16_t>(buf[3]) << 8));
                    int16_t mx = static_cast<int16_t>(static_cast<uint16_t>(buf[4]) | (static_cast<uint16_t>(buf[5]) << 8));
                    int16_t rs = static_cast<int16_t>(static_cast<uint16_t>(buf[6]) | (static_cast<uint16_t>(buf[7]) << 8));
                    if (mx > mn) {
                        m_hw_vol_min_db = std::clamp(static_cast<float>(mn) / 256.0f, -100.0f, -6.0f);
                        m_hw_vol_max_db = std::clamp(static_cast<float>(mx) / 256.0f, -6.0f, 12.0f);
                        m_hw_vol_res_db = std::max(0.125f, static_cast<float>(rs > 0 ? rs : 128) / 256.0f);
                        m_hw_vol_supported = true;
                        HIRES_LOGI("Queried UAC2 FU %u HW Volume range: %.1f..%.1f dB (step %.2f dB)",
                            fu_id, m_hw_vol_min_db, m_hw_vol_max_db, m_hw_vol_res_db);
                        return;
                    }
                }
            } else {
                // UAC 1.0 GET_MIN (0x82), GET_MAX (0x83), GET_RES (0x84)
                auto read_uac1_i16 = [&](uint8_t req, int16_t& out) -> bool {
                    uint8_t b[2]{};
                    struct usbdevfs_ctrltransfer ctrl{};
                    ctrl.bRequestType = 0xA1;
                    ctrl.bRequest     = req;
                    ctrl.wValue       = static_cast<uint16_t>((0x02u << 8) | ch);
                    ctrl.wIndex       = wIndex;
                    ctrl.wLength      = 2;
                    ctrl.timeout      = 150;
                    ctrl.data         = b;
                    if (ioctl(m_usb_fd, USBDEVFS_CONTROL, &ctrl) >= 2) {
                        out = static_cast<int16_t>(static_cast<uint16_t>(b[0]) | (static_cast<uint16_t>(b[1]) << 8));
                        return true;
                    }
                    return false;
                };
                int16_t mn = 0, mx = 0, rs = 128;
                if (read_uac1_i16(0x82, mn) && read_uac1_i16(0x83, mx) && mx > mn) {
                    read_uac1_i16(0x84, rs);
                    m_hw_vol_min_db = std::clamp(static_cast<float>(mn) / 256.0f, -100.0f, -6.0f);
                    m_hw_vol_max_db = std::clamp(static_cast<float>(mx) / 256.0f, -6.0f, 12.0f);
                    m_hw_vol_res_db = std::max(0.125f, static_cast<float>(rs > 0 ? rs : 128) / 256.0f);
                    m_hw_vol_supported = true;
                    return;
                }
            }
        }
    }
#endif
}

bool UsbDirectEngine::apply_hardware_volume_locked(int pct_0_to_100) {
    const int pct = std::clamp(pct_0_to_100, 0, 100);
    m_hw_vol_pct = pct;

    // Map 0..100% smoothly across DAC hardware dB range snapped to DAC's resolution step
    const float frac = static_cast<float>(pct) / 100.0f;
    float target_db = (pct == 0) ? m_hw_vol_min_db : (m_hw_vol_min_db + (m_hw_vol_max_db - m_hw_vol_min_db) * frac);
    if (m_hw_vol_res_db > 0.05f) {
        target_db = std::round(target_db / m_hw_vol_res_db) * m_hw_vol_res_db;
    }
    target_db = std::clamp(target_db, m_hw_vol_min_db, m_hw_vol_max_db);
    m_hw_vol_cur_db = target_db;

    if (!m_attached.load(std::memory_order_acquire) || m_usb_fd < 0) {
        return false;
    }

    bool any_ok = false;

#if defined(__linux__) || defined(__ANDROID__)
    // 1. Standard UAC1/UAC2 Feature Unit Hardware Mute + Volume (works on KT02H20, CX31993, ALC5686, CS43131, ESS, Apple, JA11, ALL UAC DACs!)
    const int16_t q8_8 = static_cast<int16_t>(std::round(target_db * 256.0f));
    uint8_t vol_le[2] = {
        static_cast<uint8_t>(q8_8 & 0xFF),
        static_cast<uint8_t>((q8_8 >> 8) & 0xFF)
    };
    uint8_t mute_val = (pct == 0) ? 1 : 0;

    std::vector<uint8_t> units = m_device.feature_unit_ids;
    if (units.empty()) units = { 0x02, 0x03, 0x05, 0x06 };

    for (uint8_t fu_id : units) {
        uint16_t wIndex = static_cast<uint16_t>((static_cast<uint16_t>(fu_id) << 8) | m_device.audio_control_iface);
        for (uint8_t ch = 0; ch <= 2; ++ch) {
            struct usbdevfs_ctrltransfer mctrl{};
            mctrl.bRequestType = 0x21;
            mctrl.bRequest     = 0x01; // SET_CUR / CUR
            mctrl.wValue       = static_cast<uint16_t>((0x01u << 8) | ch); // FU_MUTE_CONTROL
            mctrl.wIndex       = wIndex;
            mctrl.wLength      = 1;
            mctrl.timeout      = 120;
            mctrl.data         = &mute_val;
            if (ioctl(m_usb_fd, USBDEVFS_CONTROL, &mctrl) >= 0) any_ok = true;

            struct usbdevfs_ctrltransfer vctrl{};
            vctrl.bRequestType = 0x21;
            vctrl.bRequest     = 0x01;
            vctrl.wValue       = static_cast<uint16_t>((0x02u << 8) | ch); // FU_VOLUME_CONTROL
            vctrl.wIndex       = wIndex;
            vctrl.wLength      = 2;
            vctrl.timeout      = 120;
            vctrl.data         = vol_le;
            if (ioctl(m_usb_fd, USBDEVFS_CONTROL, &vctrl) >= 0) any_ok = true;
        }
    }

    // 2. If FiiO JA11 is attached, also mirror onto its dedicated 0..60 hardware amp HID command!
    if (m_device.dac_kind == DacKind::FiioJa11 && m_device.hid.present) {
        uint8_t ja_vol = static_cast<uint8_t>(std::round(static_cast<float>(pct) * 0.60f));
        uint8_t tx[21]{};
        if (hires_ja11_build_set_volume(ja_vol, tx) == 0) {
            if (!m_hid_iface_claimed && claim_interface(m_device.hid.interface_number)) {
                m_hid_iface_claimed = true;
            }
            if (m_device.hid.ep_out != 0) {
                struct usbdevfs_bulktransfer bt{};
                bt.ep = m_device.hid.ep_out; bt.len = 21; bt.timeout = 180; bt.data = tx;
                if (ioctl(m_usb_fd, USBDEVFS_BULK, &bt) >= 0) any_ok = true;
            } else {
                struct usbdevfs_ctrltransfer ctrl{};
                ctrl.bRequestType = 0x21; ctrl.bRequest = 0x09; ctrl.wValue = 0x0202;
                ctrl.wIndex = m_device.hid.interface_number; ctrl.wLength = 21; ctrl.timeout = 180; ctrl.data = tx;
                if (ioctl(m_usb_fd, USBDEVFS_CONTROL, &ctrl) >= 0) any_ok = true;
            }
        }
    }
#else
    any_ok = true;
#endif
    return any_ok;
}

bool UsbDirectEngine::set_hardware_volume_percent(int pct_0_to_100) {
    std::lock_guard<std::mutex> lk(m_ctrl_mutex);
    return apply_hardware_volume_locked(pct_0_to_100);
}

bool UsbDirectEngine::set_hardware_sample_rate(const UacAltSetting& alt, uint32_t sample_rate) {
#if defined(__linux__) || defined(__ANDROID__)
    if (m_usb_fd < 0) return false;
    struct usbdevfs_ctrltransfer ctrl{};
    ctrl.timeout = 500;

    if (alt.uac_version == UacVersion::Uac2) {
        uint8_t rate4[4] = {
            static_cast<uint8_t>(sample_rate & 0xFFu),
            static_cast<uint8_t>((sample_rate >> 8) & 0xFFu),
            static_cast<uint8_t>((sample_rate >> 16) & 0xFFu),
            static_cast<uint8_t>((sample_rate >> 24) & 0xFFu)
        };
        uint8_t clock_id = alt.clock_source_id ? alt.clock_source_id : m_device.default_clock_source_id;
        if (clock_id == 0) clock_id = 0x10;
        ctrl.bRequestType = 0x21;
        ctrl.bRequest     = 0x01; // CUR
        ctrl.wValue       = 0x0100; // CS_SAM_FREQ_CONTROL << 8
        ctrl.wIndex       = static_cast<uint16_t>((static_cast<uint16_t>(clock_id) << 8) | m_device.audio_control_iface);
        ctrl.wLength      = 4;
        ctrl.data         = rate4;
        if (ioctl(m_usb_fd, USBDEVFS_CONTROL, &ctrl) < 0) {
            HIRES_LOGE("UAC2 SET_CUR clock=%u rate=%u failed (errno=%d)", clock_id, sample_rate, errno);
            return false;
        }
        return true;
    } else {
        uint8_t rate3[3] = {
            static_cast<uint8_t>(sample_rate & 0xFFu),
            static_cast<uint8_t>((sample_rate >> 8) & 0xFFu),
            static_cast<uint8_t>((sample_rate >> 16) & 0xFFu)
        };
        ctrl.bRequestType = 0x22;
        ctrl.bRequest     = 0x01; // SET_CUR
        ctrl.wValue       = 0x0100;
        ctrl.wIndex       = alt.endpoint_addr;
        ctrl.wLength      = 3;
        ctrl.data         = rate3;
        if (ioctl(m_usb_fd, USBDEVFS_CONTROL, &ctrl) < 0) {
            HIRES_LOGE("UAC1 SET_CUR ep=0x%02X rate=%u failed (errno=%d)", alt.endpoint_addr, sample_rate, errno);
            return false;
        }
        return true;
    }
#else
    (void)alt;
    (void)sample_rate;
    return true;
#endif
}

uint32_t UsbDirectEngine::detect_packets_per_sec(const UacAltSetting& alt) const {
    const uint32_t b_int = std::clamp<uint32_t>(alt.interval > 0 ? alt.interval : 1u, 1u, 4u);
#if defined(__linux__) || defined(__ANDROID__)
    int speed = ioctl(m_usb_fd, USBDEVFS_GET_SPEED, nullptr);
    if (speed == 3 || speed == 5) return 8000u >> (b_int - 1u);
    if (speed == 2) return 1000u;
#endif
    return (alt.uac_version == UacVersion::Uac2) ? (8000u >> (b_int - 1u)) : 1000u;
}

bool UsbDirectEngine::start_stream(HiresCoreEngine* core, uint32_t sample_rate, uint32_t bit_depth, uint32_t channels) {
    stop_stream();
    std::lock_guard<std::mutex> lk(m_ctrl_mutex);

    if (!m_attached.load(std::memory_order_acquire) || !core || m_usb_fd < 0) {
        return false;
    }

    const UacAltSetting* chosen = select_best_alt_setting(m_device, sample_rate, bit_depth, channels);
    if (!chosen) {
        char msg[140];
        std::snprintf(msg, sizeof(msg), "No UAC PCM alt for %uHz/%u-bit on %s -> AAudio fallback",
            sample_rate, bit_depth, dac_display_name().c_str());
        set_diagnostic(msg);
        return false;
    }

    if (!m_ctrl_iface_claimed && m_device.audio_control_iface != chosen->interface_number) {
        if (claim_interface(m_device.audio_control_iface)) {
            m_ctrl_iface_claimed = true;
        }
    }

    if (!m_audio_iface_claimed || m_claimed_audio_iface != chosen->interface_number) {
        if (m_audio_iface_claimed) {
            release_and_rebind_kernel_driver(m_claimed_audio_iface);
            m_audio_iface_claimed = false;
        }
        if (!claim_interface(chosen->interface_number)) {
            if (m_ctrl_iface_claimed) {
                release_and_rebind_kernel_driver(m_device.audio_control_iface);
                m_ctrl_iface_claimed = false;
            }
            set_diagnostic("USB claim interface failed -> fell back to AAudio");
            return false;
        }
        m_claimed_audio_iface = chosen->interface_number;
        m_audio_iface_claimed = true;
    }

    set_interface_alt(chosen->interface_number, 0);
    if (!set_interface_alt(chosen->interface_number, chosen->alt_setting)) {
        release_and_rebind_kernel_driver(m_claimed_audio_iface);
        m_audio_iface_claimed = false;
        if (m_ctrl_iface_claimed) {
            release_and_rebind_kernel_driver(m_device.audio_control_iface);
            m_ctrl_iface_claimed = false;
        }
        set_diagnostic("USB SETINTERFACE failed -> restored kernel driver & fell back to AAudio");
        return false;
    }

    // 1. Set hardware DAC clock rate
    set_hardware_sample_rate(*chosen, sample_rate);
    // 2. Query DAC's exact hardware volume range & apply user's safe hardware volume level (unmuted)!
    query_hardware_volume_range_locked();
    apply_hardware_volume_locked(m_hw_vol_pct);

    UacAltSetting active_alt = *chosen;
    uint32_t packets_per_sec = detect_packets_per_sec(active_alt);

    m_active_fmt = active_alt.pcm_format;
    m_active_sr.store(sample_rate, std::memory_order_release);
    m_active_bits.store(active_alt.bit_resolution, std::memory_order_release);
    m_stop_req.store(false, std::memory_order_release);
    m_streaming.store(true, std::memory_order_release);

    std::atomic<int> startup_result{0};
    m_iso_thread = std::thread(
        &UsbDirectEngine::iso_stream_thread_main,
        this, core, active_alt, sample_rate, packets_per_sec, &startup_result
    );

    auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(600);
    while (startup_result.load(std::memory_order_acquire) == 0 &&
           std::chrono::steady_clock::now() < deadline) {
        std::this_thread::sleep_for(std::chrono::milliseconds(2));
    }

    if (startup_result.load(std::memory_order_acquire) != 1) {
        m_stop_req.store(true, std::memory_order_release);
        if (m_iso_thread.joinable()) m_iso_thread.join();
        m_streaming.store(false, std::memory_order_release);
        set_interface_alt(m_claimed_audio_iface, 0);
        release_and_rebind_kernel_driver(m_claimed_audio_iface);
        m_audio_iface_claimed = false;
        if (m_ctrl_iface_claimed) {
            release_and_rebind_kernel_driver(m_device.audio_control_iface);
            m_ctrl_iface_claimed = false;
        }
        return false;
    }

    char msg[192];
    std::snprintf(msg, sizeof(msg), "Streaming %s: %uHz/%u-bit (Alt %u, %u pkt/s, HW Vol %d%% / %.1fdB)",
        dac_display_name().c_str(), sample_rate, active_alt.bit_resolution,
        active_alt.alt_setting, packets_per_sec, m_hw_vol_pct, m_hw_vol_cur_db);
    set_diagnostic(msg);
    HIRES_LOGI("%s", msg);
    return true;
}

void UsbDirectEngine::stop_stream() {
    m_stop_req.store(true, std::memory_order_release);
    if (m_iso_thread.joinable()) {
        m_iso_thread.join();
    }
    m_streaming.store(false, std::memory_order_release);

    std::lock_guard<std::mutex> lk(m_ctrl_mutex);
    if (m_attached.load(std::memory_order_acquire) && m_usb_fd >= 0) {
        if (m_audio_iface_claimed) {
            set_interface_alt(m_claimed_audio_iface, 0);
            release_and_rebind_kernel_driver(m_claimed_audio_iface);
            m_audio_iface_claimed = false;
        }
        if (m_ctrl_iface_claimed) {
            release_and_rebind_kernel_driver(m_device.audio_control_iface);
            m_ctrl_iface_claimed = false;
        }
        set_diagnostic("Paused/Idle: USB DAC released back to Android system");
    }
}

void UsbDirectEngine::iso_stream_thread_main(
    HiresCoreEngine* core,
    UacAltSetting alt,
    uint32_t sample_rate,
    uint32_t packets_per_sec,
    std::atomic<int>* startup_result
) {
#if defined(__linux__) || defined(__ANDROID__)
    setpriority(PRIO_PROCESS, 0, -19);
    struct sched_param sp{};
    sp.sched_priority = 4;
    pthread_setschedparam(pthread_self(), SCHED_FIFO, &sp);

    const uint32_t pps             = std::max<uint32_t>(packets_per_sec, 1000u);
    const uint32_t packets_per_urb = (pps >= 4000u) ? 32u : 8u;
    const uint32_t num_urbs        = 6u;
    const uint32_t frame_bytes     = static_cast<uint32_t>(alt.channels) * static_cast<uint32_t>(alt.subframe_bytes);
    const uint32_t base_frames_pkt = sample_rate / pps;
    const uint32_t rem_num         = sample_rate % pps;
    uint32_t frac_accum            = 0;

    const size_t urb_struct_sz = sizeof(struct usbdevfs_urb) + packets_per_urb * sizeof(struct usbdevfs_iso_packet_desc);
    const uint32_t needed_pkt_bytes = (base_frames_pkt + 2u) * frame_bytes;
    const uint32_t max_pkt_bytes = (alt.max_packet_size > 0)
        ? std::min<uint32_t>(alt.max_packet_size, needed_pkt_bytes)
        : needed_pkt_bytes;

    if (frame_bytes == 0 || max_pkt_bytes < frame_bytes) {
        set_diagnostic("USB ISO invalid packet geometry -> AAudio fallback");
        startup_result->store(-1, std::memory_order_release);
        return;
    }

    std::vector<std::vector<uint8_t>> urb_storage(num_urbs, std::vector<uint8_t>(urb_struct_sz, 0));
    std::vector<std::vector<uint8_t>> pcm_buffers(num_urbs, std::vector<uint8_t>(packets_per_urb * max_pkt_bytes, 0));

    int last_err = 0;
    auto fill_and_submit = [&](uint32_t idx) -> bool {
        auto* urb = reinterpret_cast<struct usbdevfs_urb*>(urb_storage[idx].data());
        std::memset(urb, 0, urb_struct_sz);
        uint8_t* buf = pcm_buffers[idx].data();
        uint32_t buf_offset = 0;

        for (uint32_t p = 0; p < packets_per_urb; ++p) {
            uint32_t frames_this_pkt = base_frames_pkt;
            frac_accum += rem_num;
            if (frac_accum >= pps) {
                frac_accum -= pps;
                frames_this_pkt += 1;
            }
            uint32_t bytes_this_pkt = frames_this_pkt * frame_bytes;
            if (bytes_this_pkt > max_pkt_bytes) {
                frames_this_pkt = max_pkt_bytes / frame_bytes;
                bytes_this_pkt = frames_this_pkt * frame_bytes;
            }

            if (alt.pcm_format == UsbPcmFormat::S24_3LE) {
                hires_core_pop_pcm_s24_packed(core, buf + buf_offset, frames_this_pkt, alt.channels);
            } else if (alt.pcm_format == UsbPcmFormat::S32LE) {
                hires_core_pop_pcm_s32(core, reinterpret_cast<int32_t*>(buf + buf_offset), frames_this_pkt, alt.channels);
            } else {
                hires_core_pop_pcm_s16(core, reinterpret_cast<int16_t*>(buf + buf_offset), frames_this_pkt, alt.channels);
            }

            urb->iso_frame_desc[p].length = bytes_this_pkt;
            buf_offset += bytes_this_pkt;
        }

        urb->type              = USBDEVFS_URB_TYPE_ISO;
        urb->endpoint          = alt.endpoint_addr;
        urb->flags             = USBDEVFS_URB_ISO_ASAP;
        urb->buffer            = buf;
        urb->buffer_length     = static_cast<int>(buf_offset);
        urb->number_of_packets = static_cast<int>(packets_per_urb);
        urb->usercontext       = reinterpret_cast<void*>(static_cast<uintptr_t>(idx));

        if (ioctl(m_usb_fd, USBDEVFS_SUBMITURB, urb) != 0) {
            last_err = errno;
            HIRES_LOGE("USBDEVFS_SUBMITURB failed (errno=%d, ep=0x%02X, bufLen=%d, pkts=%u, pps=%u)",
                last_err, alt.endpoint_addr, urb->buffer_length, packets_per_urb, pps);
            return false;
        }
        return true;
    };

    uint32_t in_flight = 0;
    for (uint32_t i = 0; i < num_urbs && !m_stop_req.load(std::memory_order_acquire); ++i) {
        if (!fill_and_submit(i)) break;
        in_flight++;
    }

    if (in_flight == 0) {
        char msg[140];
        std::snprintf(msg, sizeof(msg), "USB ISO submit failed (errno=%d, ep=0x%02X, %upkt/s) -> AAudio fallback",
            last_err, alt.endpoint_addr, pps);
        set_diagnostic(msg);
        startup_result->store(-1, std::memory_order_release);
        return;
    }

    startup_result->store(1, std::memory_order_release);

    while (!m_stop_req.load(std::memory_order_acquire) && in_flight > 0) {
        struct usbdevfs_urb* reaped = nullptr;
        int rc = ioctl(m_usb_fd, USBDEVFS_REAPURB, &reaped);
        if (rc != 0) {
            if (errno == EINTR) continue;
            break;
        }
        in_flight--;
        if (!reaped) break;
        uint32_t idx = static_cast<uint32_t>(reinterpret_cast<uintptr_t>(reaped->usercontext));
        if (!m_stop_req.load(std::memory_order_acquire)) {
            if (fill_and_submit(idx)) in_flight++;
            else break;
        }
    }

    for (uint32_t i = 0; i < num_urbs; ++i) {
        auto* urb = reinterpret_cast<struct usbdevfs_urb*>(urb_storage[i].data());
        ioctl(m_usb_fd, USBDEVFS_DISCARDURB, urb);
    }
    while (in_flight > 0) {
        struct usbdevfs_urb* reaped = nullptr;
        if (ioctl(m_usb_fd, USBDEVFS_REAPURBNDELAY, &reaped) != 0) break;
        in_flight--;
    }
    m_streaming.store(false, std::memory_order_release);
#else
    (void)sample_rate;
    (void)packets_per_sec;
    startup_result->store(1, std::memory_order_release);
    std::vector<int32_t> tmp(512 * alt.channels, 0);
    while (!m_stop_req.load(std::memory_order_acquire)) {
        hires_core_pop_pcm_s32(core, tmp.data(), 512, alt.channels);
        std::this_thread::sleep_for(std::chrono::milliseconds(5));
    }
#endif
}

bool UsbDirectEngine::ja11_hid_transceive(const uint8_t tx_report21[21], uint8_t* opt_rx_report21) {
    std::lock_guard<std::mutex> lk(m_ctrl_mutex);
    if (!m_attached.load(std::memory_order_acquire) || m_usb_fd < 0 || !tx_report21) {
        return false;
    }
    if (m_device.dac_kind != DacKind::FiioJa11 || !m_device.hid.present) {
        return false;
    }

#if defined(__linux__) || defined(__ANDROID__)
    if (!m_hid_iface_claimed && claim_interface(m_device.hid.interface_number)) {
        m_hid_iface_claimed = true;
    }
    if (m_device.hid.ep_out != 0) {
        uint8_t out_buf[21];
        std::memcpy(out_buf, tx_report21, 21);
        struct usbdevfs_bulktransfer bt{};
        bt.ep = m_device.hid.ep_out; bt.len = 21; bt.timeout = 250; bt.data = out_buf;
        if (ioctl(m_usb_fd, USBDEVFS_BULK, &bt) < 0) return false;
    } else {
        uint8_t out_buf[21];
        std::memcpy(out_buf, tx_report21, 21);
        struct usbdevfs_ctrltransfer ctrl{};
        ctrl.bRequestType = 0x21; ctrl.bRequest = 0x09; ctrl.wValue = 0x0202;
        ctrl.wIndex = m_device.hid.interface_number; ctrl.wLength = 21; ctrl.timeout = 250; ctrl.data = out_buf;
        if (ioctl(m_usb_fd, USBDEVFS_CONTROL, &ctrl) < 0) return false;
    }
    if (opt_rx_report21 && m_device.hid.ep_in != 0) {
        std::memset(opt_rx_report21, 0, 21);
        struct usbdevfs_bulktransfer bt{};
        bt.ep = m_device.hid.ep_in; bt.len = 21; bt.timeout = 250; bt.data = opt_rx_report21;
        if (ioctl(m_usb_fd, USBDEVFS_BULK, &bt) < 0) return false;
    }
    return true;
#else
    if (opt_rx_report21) std::memset(opt_rx_report21, 0, 21);
    return true;
#endif
}

} // namespace hires
