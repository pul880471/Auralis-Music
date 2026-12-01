#pragma once

#include <atomic>
#include <cstdint>
#include <mutex>
#include <string>

#include "aaudio_fallback_engine.h"
#include "hires_audio_core.h"
#include "usb_direct_engine.h"

namespace hires {

enum class OutputModePolicy : int32_t {
    AutoUsbBypassThenAAudio = 0,
    ForceUsbDirect          = 1,
    ForceAAudio             = 2
};

enum class ActiveBackend : int32_t {
    None      = 0,
    UsbDirect = 1,
    AAudio    = 2
};

struct RouterPathStatus {
    ActiveBackend active_backend = ActiveBackend::None;
    DacKind       dac_kind       = DacKind::None;
    uint32_t      sample_rate    = 0;
    uint32_t      bit_depth      = 0;
    bool          bit_perfect    = false;
    std::string   dac_name;
    std::string   badge_text;
};

/// Central Native Audio Router coordinating Rust FLAC Core, Direct USB UAC Engine,
/// and Google Oboe/AAudio Fallback Engine.
/// Handles hot-plug attach/detach, output policy switching, and dynamic sample-rate switches
/// (e.g., 44.1kHz -> 96kHz -> 192kHz) without losing playback state!
class AudioRouter {
public:
    explicit AudioRouter(uint32_t ring_capacity_frames = 65536);
    ~AudioRouter();

    AudioRouter(const AudioRouter&) = delete;
    AudioRouter& operator=(const AudioRouter&) = delete;

    // ---- Track Loading & Gapless Queue (FLAC-Only!) ----
    int32_t load_flac_fd(int32_t detached_fd, uint64_t file_size, HiresAudioFormat* out_fmt);
    int32_t load_flac_path(const char* path, HiresAudioFormat* out_fmt);
    int32_t queue_next_flac_fd(int32_t detached_fd, uint64_t file_size);
    int32_t queue_next_flac_path(const char* path);
    void    clear_next_queue();

    // ---- Transport ----
    void    play();
    void    pause();
    void    stop();
    int32_t seek_ms(uint64_t pos_ms);

    // ---- USB OTG Hot-Plug & Output Policy ----
    bool attach_usb_dac(
        int usb_fd,
        const uint8_t* raw_descriptors,
        size_t desc_len,
        uint16_t vid,
        uint16_t pid,
        const std::string& product_name
    );
    void detach_usb_dac();
    void set_output_policy(OutputModePolicy policy);
    OutputModePolicy output_policy() const { return m_policy.load(std::memory_order_acquire); }

    // ---- Dynamic Sample-Rate & Gapless Format Monitor ----
    // Polled periodically from Android playback loop to detect cross-format gapless transitions
    // (e.g. Track A 44.1kHz/16-bit -> Track B 96kHz/24-bit) and reconfigure hardware clock seamlessly!
    void poll_and_reconcile_format();

    // ---- DSP & FiiO JA11 Hardware Control ----
    void  set_sw_volume(float linear_0_to_1);
    void  set_local_peq(bool enabled, float preamp_db, const HiresPeqBand* bands, uint32_t count);
    float compute_auto_preamp(const HiresPeqBand* bands, uint32_t count);

    bool  ja11_set_hw_volume(uint8_t vol_0_to_60);
    bool  ja11_set_eq_program(uint8_t prog_0_to_4);
    bool  ja11_set_preamp(float preamp_db);
    bool  ja11_set_peq_band(const HiresPeqBand& band);
    bool  ja11_save_flash();
    bool  ja11_reset_eq();
    bool  ja11_query_status(HiresJa11Status* out_status);

    // ---- Output Overrides (Sample Rate / Bit Depth) & Universal Hardware DAC Volume ----
    void set_forced_sample_rate(uint32_t sr_hz);
    void set_forced_bit_depth(uint32_t bits);
    bool set_usb_hardware_volume_pct(int pct_0_to_100);
    UsbHwVolumeInfo get_usb_hardware_volume_info() const;

    // ---- Telemetry, Real-Time Audio Path Badge & Salt-Style Signal Chain ----
    void             get_engine_stats(HiresEngineStats* out_stats);
    RouterPathStatus get_path_status();
    std::string      get_usb_diagnostic();
    std::string      get_signal_chain_packed();

private:
    bool activate_output_locked(uint32_t sr, uint32_t bits, uint32_t ch);
    void stop_all_outputs_locked();

    std::mutex           m_mutex;
    HiresCoreEngine*     m_core = nullptr;
    UsbDirectEngine      m_usb;
    AAudioFallbackEngine m_aaudio;

    std::atomic<OutputModePolicy> m_policy{OutputModePolicy::AutoUsbBypassThenAAudio};
    ActiveBackend m_active_backend = ActiveBackend::None;
    uint32_t      m_stream_sr      = 48000;
    uint32_t      m_stream_bits    = 24;
    uint32_t      m_stream_ch      = 2;
    uint32_t      m_forced_sr      = 0; // 0 = Auto (Bit-Perfect)
    uint32_t      m_forced_bits    = 0; // 0 = Auto (Native)
    bool          m_local_peq_on   = false;
    HiresJa11Status m_ja11_cache{};
};

} // namespace hires
