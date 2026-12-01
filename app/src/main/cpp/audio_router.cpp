#include "audio_router.h"

#include <cstdio>

namespace hires {

AudioRouter::AudioRouter(uint32_t ring_capacity_frames) {
    m_core = hires_core_create(ring_capacity_frames);
}

AudioRouter::~AudioRouter() {
    {
        std::lock_guard<std::mutex> lk(m_mutex);
        stop_all_outputs_locked();
        m_usb.detach_device();
    }
    if (m_core) {
        hires_core_destroy(m_core);
        m_core = nullptr;
    }
}

void AudioRouter::stop_all_outputs_locked() {
    m_usb.stop_stream();
    m_aaudio.stop();
    m_active_backend = ActiveBackend::None;
}

bool AudioRouter::activate_output_locked(uint32_t sr, uint32_t bits, uint32_t ch) {
    if (!m_core || sr == 0 || ch == 0) return false;

    const uint32_t eff_sr   = (m_forced_sr > 0) ? m_forced_sr : sr;
    const uint32_t eff_bits = (m_forced_bits > 0) ? m_forced_bits : bits;
    hires_core_set_target_sample_rate(m_core, m_forced_sr);

    const OutputModePolicy pol = m_policy.load(std::memory_order_acquire);
    const bool usb_ready = m_usb.is_attached();

    const bool try_usb = (pol == OutputModePolicy::AutoUsbBypassThenAAudio && usb_ready) ||
                         (pol == OutputModePolicy::ForceUsbDirect && usb_ready);

    if (try_usb) {
        m_aaudio.stop();
        // Lock SW volume at 1.0 (bit-perfect) on USB Direct so volume is 100% controlled by DAC hardware!
        hires_core_set_sw_volume(m_core, 1.0f);
        hires_core_set_bit_perfect(m_core, (m_local_peq_on || (m_forced_sr > 0 && m_forced_sr != sr)) ? 0 : 1);
        if (m_usb.start_stream(m_core, eff_sr, eff_bits, ch)) {
            m_active_backend = ActiveBackend::UsbDirect;
            m_stream_sr      = eff_sr;
            m_stream_bits    = m_usb.active_bit_depth() ? m_usb.active_bit_depth() : eff_bits;
            m_stream_ch      = ch;
            return true;
        }
        if (pol == OutputModePolicy::ForceUsbDirect) {
            m_active_backend = ActiveBackend::None;
            return false;
        }
    }

    if (pol == OutputModePolicy::ForceUsbDirect) {
        stop_all_outputs_locked();
        return false;
    }

    m_usb.stop_stream();
    hires_core_set_bit_perfect(m_core, 0);
    if (m_aaudio.start(m_core, eff_sr, ch)) {
        m_active_backend = ActiveBackend::AAudio;
        m_stream_sr      = m_aaudio.active_sample_rate() ? m_aaudio.active_sample_rate() : eff_sr;
        m_stream_bits    = eff_bits;
        m_stream_ch      = ch;
        return true;
    }
    m_active_backend = ActiveBackend::None;
    return false;
}

int32_t AudioRouter::load_flac_fd(int32_t detached_fd, uint64_t file_size, HiresAudioFormat* out_fmt) {
    std::lock_guard<std::mutex> lk(m_mutex);
    if (!m_core) return -1;

    HiresAudioFormat fmt{};
    int32_t rc = hires_core_load_fd(m_core, detached_fd, file_size, &fmt);
    if (rc != 0) return rc;
    if (out_fmt) *out_fmt = fmt;

    // Dynamically reconfigure DAC / AAudio clock if sample rate, bit depth, or channels changed!
    const bool format_changed = (fmt.sample_rate != m_stream_sr) ||
                                (fmt.bit_depth != m_stream_bits) ||
                                (fmt.channels != m_stream_ch) ||
                                (m_active_backend == ActiveBackend::None);
    if (format_changed && m_active_backend != ActiveBackend::None) {
        activate_output_locked(fmt.sample_rate, fmt.bit_depth, fmt.channels);
    } else {
        m_stream_sr   = fmt.sample_rate;
        m_stream_bits = fmt.bit_depth;
        m_stream_ch   = fmt.channels;
    }
    return 0;
}

int32_t AudioRouter::load_flac_path(const char* path, HiresAudioFormat* out_fmt) {
    std::lock_guard<std::mutex> lk(m_mutex);
    if (!m_core || !path) return -1;

    HiresAudioFormat fmt{};
    int32_t rc = hires_core_load_path(m_core, path, &fmt);
    if (rc != 0) return rc;
    if (out_fmt) *out_fmt = fmt;

    const bool format_changed = (fmt.sample_rate != m_stream_sr) ||
                                (fmt.bit_depth != m_stream_bits) ||
                                (fmt.channels != m_stream_ch);
    if (format_changed && m_active_backend != ActiveBackend::None) {
        activate_output_locked(fmt.sample_rate, fmt.bit_depth, fmt.channels);
    } else {
        m_stream_sr   = fmt.sample_rate;
        m_stream_bits = fmt.bit_depth;
        m_stream_ch   = fmt.channels;
    }
    return 0;
}

int32_t AudioRouter::queue_next_flac_fd(int32_t detached_fd, uint64_t file_size) {
    std::lock_guard<std::mutex> lk(m_mutex);
    return m_core ? hires_core_queue_next_fd(m_core, detached_fd, file_size) : -1;
}

int32_t AudioRouter::queue_next_flac_path(const char* path) {
    std::lock_guard<std::mutex> lk(m_mutex);
    return (m_core && path) ? hires_core_queue_next_path(m_core, path) : -1;
}

void AudioRouter::clear_next_queue() {
    std::lock_guard<std::mutex> lk(m_mutex);
    if (m_core) hires_core_clear_next(m_core);
}

void AudioRouter::play() {
    std::lock_guard<std::mutex> lk(m_mutex);
    if (!m_core) return;
    hires_core_play(m_core);

    HiresEngineStats st{};
    hires_core_get_stats(m_core, &st);
    uint32_t sr   = st.sample_rate ? st.sample_rate : m_stream_sr;
    uint32_t bits = st.bit_depth ? st.bit_depth : m_stream_bits;
    uint32_t ch   = st.channels ? st.channels : m_stream_ch;

    if (m_active_backend == ActiveBackend::None || sr != m_stream_sr || bits != m_stream_bits || ch != m_stream_ch) {
        activate_output_locked(sr, bits, ch);
    }
}

void AudioRouter::pause() {
    std::lock_guard<std::mutex> lk(m_mutex);
    if (m_core) hires_core_pause(m_core);
    // Release USB Direct interface back to kernel snd-usb-audio while paused so other music apps work!
    if (m_active_backend == ActiveBackend::UsbDirect) {
        m_usb.stop_stream();
        m_active_backend = ActiveBackend::None;
    }
}

void AudioRouter::stop() {
    std::lock_guard<std::mutex> lk(m_mutex);
    if (m_core) hires_core_stop(m_core);
    stop_all_outputs_locked();
}

int32_t AudioRouter::seek_ms(uint64_t pos_ms) {
    std::lock_guard<std::mutex> lk(m_mutex);
    return m_core ? hires_core_seek_ms(m_core, pos_ms) : -1;
}

bool AudioRouter::attach_usb_dac(
    int usb_fd,
    const uint8_t* raw_descriptors,
    size_t desc_len,
    uint16_t vid,
    uint16_t pid,
    const std::string& product_name
) {
    std::lock_guard<std::mutex> lk(m_mutex);
    if (!m_usb.attach_device(usb_fd, raw_descriptors, desc_len, vid, pid, product_name)) {
        return false;
    }

    // Seamless hot-plug handover: if currently playing (or active on AAudio), switch straight to USB Direct!
    HiresEngineStats st{};
    if (m_core) hires_core_get_stats(m_core, &st);
    const bool playing_now = (st.state == HIRES_STATE_PLAYING);
    if (playing_now && m_policy.load(std::memory_order_acquire) != OutputModePolicy::ForceAAudio) {
        uint32_t sr   = st.sample_rate ? st.sample_rate : m_stream_sr;
        uint32_t bits = st.bit_depth ? st.bit_depth : m_stream_bits;
        uint32_t ch   = st.channels ? st.channels : m_stream_ch;
        activate_output_locked(sr, bits, ch);
    }
    return true;
}

void AudioRouter::detach_usb_dac() {
    std::lock_guard<std::mutex> lk(m_mutex);
    const bool was_usb_active = (m_active_backend == ActiveBackend::UsbDirect);
    m_usb.detach_device();
    if (was_usb_active) {
        m_active_backend = ActiveBackend::None;
        HiresEngineStats st{};
        if (m_core) hires_core_get_stats(m_core, &st);
        if (st.state == HIRES_STATE_PLAYING &&
            m_policy.load(std::memory_order_acquire) == OutputModePolicy::AutoUsbBypassThenAAudio) {
            // Seamless hot-unplug fallback to AAudio without interrupting playback state!
            activate_output_locked(
                st.sample_rate ? st.sample_rate : m_stream_sr,
                st.bit_depth ? st.bit_depth : m_stream_bits,
                st.channels ? st.channels : m_stream_ch
            );
        }
    }
}

void AudioRouter::set_output_policy(OutputModePolicy policy) {
    std::lock_guard<std::mutex> lk(m_mutex);
    m_policy.store(policy, std::memory_order_release);
    HiresEngineStats st{};
    if (m_core) hires_core_get_stats(m_core, &st);
    if (st.state == HIRES_STATE_PLAYING || m_active_backend != ActiveBackend::None) {
        activate_output_locked(
            st.sample_rate ? st.sample_rate : m_stream_sr,
            st.bit_depth ? st.bit_depth : m_stream_bits,
            st.channels ? st.channels : m_stream_ch
        );
    }
}

void AudioRouter::poll_and_reconcile_format() {
    std::lock_guard<std::mutex> lk(m_mutex);
    if (!m_core || m_active_backend == ActiveBackend::None) return;
    HiresEngineStats st{};
    hires_core_get_stats(m_core, &st);
    // Auto-recover to Oboe/AAudio if USB ISO stream died unexpectedly mid-playback!
    if (m_active_backend == ActiveBackend::UsbDirect && !m_usb.is_streaming() && st.state == HIRES_STATE_PLAYING) {
        m_usb.stop_stream();
        m_active_backend = ActiveBackend::None;
        if (m_policy.load(std::memory_order_acquire) == OutputModePolicy::AutoUsbBypassThenAAudio) {
            hires_core_set_bit_perfect(m_core, 0);
            if (m_aaudio.start(m_core, st.sample_rate ? st.sample_rate : m_stream_sr, st.channels ? st.channels : m_stream_ch)) {
                m_active_backend = ActiveBackend::AAudio;
            }
        }
        return;
    }
    if (st.state == HIRES_STATE_PLAYING && st.sample_rate > 0 && st.channels > 0) {
        uint32_t want_sr = (m_forced_sr > 0) ? m_forced_sr : st.sample_rate;
        uint32_t want_bits = (m_forced_bits > 0) ? m_forced_bits : st.bit_depth;
        if (want_sr != m_stream_sr || (m_forced_bits > 0 && want_bits != m_stream_bits) || st.channels != m_stream_ch) {
            activate_output_locked(st.sample_rate, st.bit_depth, st.channels);
        }
    }
}

std::string AudioRouter::get_usb_diagnostic() {
    return m_usb.last_diagnostic();
}

void AudioRouter::set_forced_sample_rate(uint32_t sr_hz) {
    std::lock_guard<std::mutex> lk(m_mutex);
    m_forced_sr = sr_hz;
    if (m_core) hires_core_set_target_sample_rate(m_core, sr_hz);
    HiresEngineStats st{};
    if (m_core) hires_core_get_stats(m_core, &st);
    if (st.state == HIRES_STATE_PLAYING || m_active_backend != ActiveBackend::None) {
        activate_output_locked(
            st.sample_rate ? st.sample_rate : m_stream_sr,
            st.bit_depth ? st.bit_depth : m_stream_bits,
            st.channels ? st.channels : m_stream_ch
        );
    }
}

void AudioRouter::set_forced_bit_depth(uint32_t bits) {
    std::lock_guard<std::mutex> lk(m_mutex);
    m_forced_bits = (bits == 16 || bits == 24 || bits == 32) ? bits : 0;
    HiresEngineStats st{};
    if (m_core) hires_core_get_stats(m_core, &st);
    if (st.state == HIRES_STATE_PLAYING || m_active_backend != ActiveBackend::None) {
        activate_output_locked(
            st.sample_rate ? st.sample_rate : m_stream_sr,
            st.bit_depth ? st.bit_depth : m_stream_bits,
            st.channels ? st.channels : m_stream_ch
        );
    }
}

bool AudioRouter::set_usb_hardware_volume_pct(int pct_0_to_100) {
    return m_usb.set_hardware_volume_percent(pct_0_to_100);
}

UsbHwVolumeInfo AudioRouter::get_usb_hardware_volume_info() const {
    return m_usb.hardware_volume_info();
}

std::string AudioRouter::get_signal_chain_packed() {
    std::lock_guard<std::mutex> lk(m_mutex);
    HiresEngineStats st{};
    if (m_core) hires_core_get_stats(m_core, &st);
    auto hwv = m_usb.hardware_volume_info();
    const char* outBackend = (m_active_backend == ActiveBackend::UsbDirect) ? "USB Direct ISO" :
                             (m_active_backend == ActiveBackend::AAudio) ? "Google Oboe / AAudio" : "Idle";
    const char* pcmFmt = (m_active_backend == ActiveBackend::UsbDirect)
        ? (m_usb.active_pcm_format() == UsbPcmFormat::S16LE ? "S16LE" :
           m_usb.active_pcm_format() == UsbPcmFormat::S24_3LE ? "S24_3LE" : "S32LE")
        : "Float32";
    uint32_t outSr = (m_active_backend == ActiveBackend::UsbDirect && m_usb.active_sample_rate() > 0)
        ? m_usb.active_sample_rate()
        : (m_forced_sr > 0 ? m_forced_sr : (st.sample_rate ? st.sample_rate : m_stream_sr));
    uint32_t outBits = (m_active_backend == ActiveBackend::UsbDirect && m_usb.active_bit_depth() > 0)
        ? m_usb.active_bit_depth()
        : (m_forced_bits > 0 ? m_forced_bits : (st.bit_depth ? st.bit_depth : m_stream_bits));
    bool bp = (m_active_backend == ActiveBackend::UsbDirect) && (st.bit_perfect_active != 0) &&
              (m_forced_sr == 0 || m_forced_sr == st.sample_rate);
    std::string dacName = m_usb.is_attached() ? m_usb.dac_display_name() : "Phone / Bluetooth";
    std::string modes = m_usb.is_attached() ? m_usb.device_info().describe_modes() : "System Mixer";
    int uacVer = m_usb.is_attached() ? static_cast<int>(m_usb.device_info().uac_version) : 0;

    char buf[768];
    std::snprintf(buf, sizeof(buf),
        "%u|%u|%u|%s|%u|%u|%s|%d|%s|%d|%s|%d|%.1f|%.1f|%.1f|%u|%u|%llu|%s",
        st.sample_rate, st.bit_depth, st.channels,
        outBackend, outSr, outBits, pcmFmt, bp ? 1 : 0,
        dacName.c_str(), uacVer, modes.c_str(),
        hwv.percent, hwv.cur_db, hwv.min_db, hwv.max_db,
        st.ring_buffered_frames, st.ring_capacity_frames,
        static_cast<unsigned long long>(st.underrun_count),
        m_usb.last_diagnostic().c_str());
    return std::string(buf);
}

void AudioRouter::set_sw_volume(float linear_0_to_1) {
    std::lock_guard<std::mutex> lk(m_mutex);
    if (m_core) hires_core_set_sw_volume(m_core, linear_0_to_1);
}

void AudioRouter::set_local_peq(bool enabled, float preamp_db, const HiresPeqBand* bands, uint32_t count) {
    std::lock_guard<std::mutex> lk(m_mutex);
    m_local_peq_on = enabled;
    if (m_core) {
        hires_core_set_local_peq(m_core, enabled ? 1 : 0, preamp_db, bands, count);
        if (m_active_backend == ActiveBackend::UsbDirect) {
            hires_core_set_bit_perfect(m_core, enabled ? 0 : 1);
        }
    }
}

float AudioRouter::compute_auto_preamp(const HiresPeqBand* bands, uint32_t count) {
    return hires_core_compute_auto_preamp_db(bands, count);
}

bool AudioRouter::ja11_set_hw_volume(uint8_t vol_0_to_60) {
    uint8_t tx[21]{};
    if (hires_ja11_build_set_volume(vol_0_to_60, tx) != 0) return false;
    if (m_usb.ja11_hid_transceive(tx, nullptr)) {
        m_ja11_cache.hw_volume = vol_0_to_60 > 60 ? 60 : vol_0_to_60;
        return true;
    }
    return false;
}

bool AudioRouter::ja11_set_eq_program(uint8_t prog_0_to_4) {
    uint8_t tx[21]{};
    if (hires_ja11_build_set_eq_program(prog_0_to_4, tx) != 0) return false;
    if (m_usb.ja11_hid_transceive(tx, nullptr)) {
        m_ja11_cache.eq_program = prog_0_to_4 > 4 ? 4 : prog_0_to_4;
        return true;
    }
    return false;
}

bool AudioRouter::ja11_set_preamp(float preamp_db) {
    uint8_t tx[21]{};
    if (hires_ja11_build_set_preamp(preamp_db, tx) != 0) return false;
    if (m_usb.ja11_hid_transceive(tx, nullptr)) {
        m_ja11_cache.preamp_db = preamp_db;
        return true;
    }
    return false;
}

bool AudioRouter::ja11_set_peq_band(const HiresPeqBand& band) {
    uint8_t tx[21]{};
    if (hires_ja11_build_set_peq_band(&band, tx) != 0) return false;
    if (m_usb.ja11_hid_transceive(tx, nullptr)) {
        if (band.band_index < 5) m_ja11_cache.bands[band.band_index] = band;
        return true;
    }
    return false;
}

bool AudioRouter::ja11_save_flash() {
    uint8_t tx[21]{};
    if (hires_ja11_build_save_flash(tx) != 0) return false;
    return m_usb.ja11_hid_transceive(tx, nullptr);
}

bool AudioRouter::ja11_reset_eq() {
    uint8_t tx[21]{};
    if (hires_ja11_build_reset_eq(tx) != 0) return false;
    return m_usb.ja11_hid_transceive(tx, nullptr);
}

bool AudioRouter::ja11_query_status(HiresJa11Status* out_status) {
    if (!out_status) return false;
    uint8_t tx[21]{}, rx[21]{};
    const uint8_t cmds[] = { 0x0B /*FW*/, 0x02 /*Vol*/, 0x16 /*EQ Prog*/, 0x17 /*Preamp*/, 0x20 /*UAC*/ };
    for (uint8_t c : cmds) {
        if (hires_ja11_build_get_cmd(c, nullptr, 0, tx) == 0 && m_usb.ja11_hid_transceive(tx, rx)) {
            hires_ja11_parse_rx_report(rx, &m_ja11_cache);
        }
    }
    for (uint8_t b = 0; b < 5; ++b) {
        if (hires_ja11_build_get_cmd(0x15, &b, 1, tx) == 0 && m_usb.ja11_hid_transceive(tx, rx)) {
            hires_ja11_parse_rx_report(rx, &m_ja11_cache);
        }
    }
    *out_status = m_ja11_cache;
    return m_usb.is_attached() && m_usb.dac_kind() == DacKind::FiioJa11;
}

void AudioRouter::get_engine_stats(HiresEngineStats* out_stats) {
    if (m_core && out_stats) {
        hires_core_get_stats(m_core, out_stats);
    }
}

RouterPathStatus AudioRouter::get_path_status() {
    std::lock_guard<std::mutex> lk(m_mutex);
    RouterPathStatus out{};
    HiresEngineStats st{};
    if (m_core) hires_core_get_stats(m_core, &st);

    out.active_backend = m_active_backend;
    out.dac_kind       = m_usb.is_attached() ? m_usb.dac_kind() : DacKind::None;
    out.sample_rate    = (m_forced_sr > 0) ? m_forced_sr : (st.sample_rate ? st.sample_rate : m_stream_sr);
    out.bit_depth      = (m_active_backend == ActiveBackend::UsbDirect && m_usb.active_bit_depth() > 0)
                            ? m_usb.active_bit_depth()
                            : (m_forced_bits > 0 ? m_forced_bits : (st.bit_depth ? st.bit_depth : m_stream_bits));
    out.bit_perfect    = (m_active_backend == ActiveBackend::UsbDirect) && (st.bit_perfect_active != 0) &&
                         (m_forced_sr == 0 || m_forced_sr == st.sample_rate);
    out.dac_name       = m_usb.is_attached() ? m_usb.dac_display_name() : "BLUETOOTH / SYSTEM";

    char srBuf[32];
    if (out.sample_rate % 1000 == 0) {
        std::snprintf(srBuf, sizeof(srBuf), "%ukHz", out.sample_rate / 1000);
    } else {
        std::snprintf(srBuf, sizeof(srBuf), "%.1fkHz", static_cast<double>(out.sample_rate) / 1000.0);
    }

    char badge[160];
    // Show USB DIRECT badge when actively streaming on USB Direct OR ready (not forced/fallen back to AAudio)
    const bool show_usb_badge = (m_active_backend == ActiveBackend::UsbDirect) ||
        (m_active_backend == ActiveBackend::None && m_usb.is_attached() &&
         m_policy.load(std::memory_order_acquire) != OutputModePolicy::ForceAAudio);
    if (show_usb_badge) {
        if (out.dac_kind == DacKind::Kt02h20) {
            std::snprintf(badge, sizeof(badge), "USB DIRECT \xE2\x80\xA2 KT02H20 \xE2\x80\xA2 %s / %u-bit%s",
                srBuf, out.bit_depth, out.bit_perfect ? " (Bit-Perfect)" : "");
        } else if (out.dac_kind == DacKind::FiioJa11) {
            std::snprintf(badge, sizeof(badge), "USB DIRECT \xE2\x80\xA2 FiiO JA11 \xE2\x80\xA2 %s / %u-bit",
                srBuf, out.bit_depth);
        } else {
            std::snprintf(badge, sizeof(badge), "USB DIRECT \xE2\x80\xA2 %s \xE2\x80\xA2 %s / %u-bit%s",
                out.dac_name.c_str(), srBuf, out.bit_depth, out.bit_perfect ? " (Bit-Perfect)" : "");
        }
    } else if (m_usb.is_attached()) {
        std::snprintf(badge, sizeof(badge), "AAUDIO \xE2\x80\xA2 %s (SYSTEM USB)", out.dac_name.c_str());
    } else {
        std::snprintf(badge, sizeof(badge), "AAUDIO \xE2\x80\xA2 BLUETOOTH / SYSTEM");
    }
    out.badge_text = badge;
    return out;
}

} // namespace hires
