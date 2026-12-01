#pragma once

#include <atomic>
#include <cstdint>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "hires_audio_core.h"
#include "uac_descriptors.h"

namespace hires {

struct UsbHwVolumeInfo {
    bool  supported = false;
    int   percent   = 75;       // 0..100
    float cur_db    = -12.0f;
    float min_db    = -60.0f;
    float max_db    = 0.0f;
};

/// Universal Direct USB Audio Bypass Engine for ALL UAC1 & UAC2 DACs.
/// - Works with KT02H20, FiiO JA11/JM12, CX31993, ALC5686, CS43131, ESS/Savitech, Apple Dongle & generic UAC1/2 DACs
/// - Direct Hardware DAC Volume Control via UAC1/UAC2 Feature Unit (1/256 dB Q8.8) + FiiO JA11 HID sync
/// - Manual or Bit-Perfect Auto Sample Rate & Bit-Depth selection
/// - Cleanly releases & rebinds kernel snd-usb-audio via USBDEVFS_CONNECT when paused/stopped/detached!
class UsbDirectEngine {
public:
    UsbDirectEngine() = default;
    ~UsbDirectEngine();

    UsbDirectEngine(const UsbDirectEngine&) = delete;
    UsbDirectEngine& operator=(const UsbDirectEngine&) = delete;

    bool attach_device(
        int usb_fd,
        const uint8_t* raw_descriptors,
        size_t desc_len,
        uint16_t vid,
        uint16_t pid,
        const std::string& product_name
    );

    void detach_device();

    bool start_stream(HiresCoreEngine* core, uint32_t sample_rate, uint32_t bit_depth, uint32_t channels);
    void stop_stream();

    /// Sets hardware DAC volume directly on the USB DAC (0..100%, 0 = Hardware Mute) without touching SW audio bits!
    bool set_hardware_volume_percent(int pct_0_to_100);
    UsbHwVolumeInfo hardware_volume_info() const;

    bool ja11_hid_transceive(const uint8_t tx_report21[21], uint8_t* opt_rx_report21);

    bool is_attached() const { return m_attached.load(std::memory_order_acquire); }
    bool is_streaming() const { return m_streaming.load(std::memory_order_acquire); }
    const ParsedUsbAudioDevice& device_info() const { return m_device; }
    uint32_t active_sample_rate() const { return m_active_sr.load(std::memory_order_acquire); }
    uint32_t active_bit_depth() const { return m_active_bits.load(std::memory_order_acquire); }
    UsbPcmFormat active_pcm_format() const { return m_active_fmt; }
    DacKind dac_kind() const { return m_device.dac_kind; }
    std::string dac_display_name() const;
    std::string last_diagnostic() const;

private:
    bool claim_interface(uint8_t iface);
    void release_and_rebind_kernel_driver(uint8_t iface);
    bool set_interface_alt(uint8_t iface, uint8_t alt);
    bool set_hardware_sample_rate(const UacAltSetting& alt, uint32_t sample_rate);
    void query_hardware_volume_range_locked();
    bool apply_hardware_volume_locked(int pct_0_to_100);
    uint32_t detect_packets_per_sec(const UacAltSetting& alt) const;
    void set_diagnostic(const std::string& msg);

    void iso_stream_thread_main(
        HiresCoreEngine* core,
        UacAltSetting alt,
        uint32_t sample_rate,
        uint32_t packets_per_sec,
        std::atomic<int>* startup_result
    );

    mutable std::mutex m_ctrl_mutex;
    int m_usb_fd = -1;
    ParsedUsbAudioDevice m_device{};
    bool m_audio_iface_claimed = false;
    bool m_ctrl_iface_claimed  = false;
    bool m_hid_iface_claimed   = false;
    uint8_t m_claimed_audio_iface = 0;

    // Hardware DAC volume range (Q8.8 dB: value / 256.0f = dB)
    bool  m_hw_vol_supported = false;
    int   m_hw_vol_pct       = 75;
    float m_hw_vol_min_db    = -60.0f;
    float m_hw_vol_max_db    = 0.0f;
    float m_hw_vol_res_db    = 0.5f;
    float m_hw_vol_cur_db    = -12.0f;
    UsbPcmFormat m_active_fmt = UsbPcmFormat::Unknown;

    std::atomic<bool> m_attached{false};
    std::atomic<bool> m_streaming{false};
    std::atomic<bool> m_stop_req{false};
    std::atomic<uint32_t> m_active_sr{0};
    std::atomic<uint32_t> m_active_bits{0};
    std::thread m_iso_thread;

    mutable std::mutex m_diag_mutex;
    std::string m_last_diag = "No USB DAC attached";
};

} // namespace hires
