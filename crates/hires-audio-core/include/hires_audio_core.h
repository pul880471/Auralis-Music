#pragma once

#include <stdint.h>
#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif

// Opaque handle to the Rust Hi-Res Audio Core engine instance.
typedef struct HiresCoreEngine HiresCoreEngine;

// Playback state codes returned by hires_core_get_state.
typedef enum HiresPlaybackState {
    HIRES_STATE_STOPPED = 0,
    HIRES_STATE_PLAYING = 1,
    HIRES_STATE_PAUSED  = 2,
    HIRES_STATE_ENDED   = 3,
    HIRES_STATE_ERROR   = 4
} HiresPlaybackState;

// Stream audio format descriptor extracted from FLAC STREAMINFO.
typedef struct HiresAudioFormat {
    uint32_t sample_rate;       // e.g., 44100, 48000, 88200, 96000, 176400, 192000
    uint32_t channels;          // 1 or 2
    uint32_t bit_depth;         // 16 or 24 (native FLAC bits_per_sample)
    uint64_t total_samples;     // Total per-channel samples in file
    uint32_t duration_ms;       // Track duration in milliseconds
    uint32_t bitrate_kbps;      // Average bitrate in kbps
} HiresAudioFormat;

// Metadata extracted strictly from a validated FLAC stream (Vorbis Comments + STREAMINFO + PICTURE).
typedef struct HiresFlacMetadata {
    uint8_t  valid_flac;        // 1 if valid fLaC header + STREAMINFO, 0 otherwise
    uint32_t sample_rate;
    uint32_t channels;
    uint32_t bit_depth;
    uint64_t total_samples;
    uint32_t duration_ms;
    uint32_t bitrate_kbps;
    uint32_t cover_art_size;    // Size in bytes of embedded PICTURE block (0 if none)
    char     title[256];
    char     artist[256];
    char     album[256];
} HiresFlacMetadata;

// Real-time playback & lock-free ring buffer telemetry.
typedef struct HiresEngineStats {
    int32_t  state;             // HiresPlaybackState
    uint32_t sample_rate;
    uint32_t channels;
    uint32_t bit_depth;
    uint64_t position_ms;
    uint64_t duration_ms;
    uint32_t ring_buffered_frames;
    uint32_t ring_capacity_frames;
    uint64_t underrun_count;
    uint8_t  bit_perfect_active;// 1 when DSP/SW volume are completely bypassed
    uint8_t  track_changed_seq; // Increments on gapless transition to next track
    uint8_t  gapless_queued;    // 1 when next FLAC track is pre-opened for gapless handover
    uint8_t  _pad0;
} HiresEngineStats;

// Single PEQ filter band (shared by local DSP and FiiO JA11 5-band hardware PEQ).
typedef struct HiresPeqBand {
    uint8_t  band_index;        // 0..4
    uint8_t  filter_type;       // 0 = PK (Peaking), 1 = LSQ (Low-Shelf), 2 = HSQ (High-Shelf)
    float    freq_hz;           // 20.0 .. 20000.0
    float    gain_db;           // -12.0 .. +12.0
    float    q_factor;          // 0.10 .. 10.00
} HiresPeqBand;

// Decoded FiiO JA11 hardware status (VID 0x2972 / PID 0x0102 or 0x0101).
typedef struct HiresJa11Status {
    uint8_t  fw_major;
    uint8_t  fw_minor;
    uint8_t  hw_volume;         // 0..60
    uint8_t  eq_program;        // 0=Vocal, 1=Classic, 2=Bass, 3=User1, 4=Off(Bypass)
    uint8_t  uac_mode;          // 0=UAC1, 1=UAC2
    uint8_t  sample_rate_code;  // 0..14
    float    preamp_db;         // -12.0 .. +12.0 (i16 BE * 10 on wire)
    HiresPeqBand bands[5];
    uint8_t  inline_mic;        // 0=Off, 1=On
} HiresJa11Status;

// ---- Lifecycle ----
HiresCoreEngine* hires_core_create(uint32_t ring_capacity_frames);
void             hires_core_destroy(HiresCoreEngine* engine);

// ---- Strict FLAC Validation & Metadata Extraction ----
// Verifies 4-byte "fLaC" magic marker + valid STREAMINFO from file path or Android SAF FD.
// Note: open/probe FD functions duplicate or consume owned FD per documentation below.
int32_t hires_flac_validate_header(const uint8_t* bytes, size_t len);
int32_t hires_flac_probe_path(const char* path_utf8, HiresFlacMetadata* out_meta);
int32_t hires_flac_probe_fd(int32_t fd, uint64_t file_size_bytes, HiresFlacMetadata* out_meta);
// Extracts embedded FLAC PICTURE artwork into caller buffer; returns bytes written (or 0 if none).
uint32_t hires_flac_extract_cover_fd(int32_t fd, uint8_t* out_buf, uint32_t max_bytes);
uint32_t hires_flac_extract_cover_path(const char* path_utf8, uint8_t* out_buf, uint32_t max_bytes);

// ---- Playback Loading & Gapless Queue (FLAC-Only!) ----
// Loads a FLAC track from local path or detached Unix FD (Rust takes ownership of detached FD).
// Returns 0 on success, negative error code on failure (e.g., non-FLAC rejected!).
int32_t hires_core_load_path(HiresCoreEngine* engine, const char* path_utf8, HiresAudioFormat* out_fmt);
int32_t hires_core_load_fd(HiresCoreEngine* engine, int32_t detached_fd, uint64_t file_size_bytes, HiresAudioFormat* out_fmt);

// Pre-opens the next FLAC track for true gapless transition when current track reaches EOF.
int32_t hires_core_queue_next_path(HiresCoreEngine* engine, const char* path_utf8);
int32_t hires_core_queue_next_fd(HiresCoreEngine* engine, int32_t detached_fd, uint64_t file_size_bytes);
void    hires_core_clear_next(HiresCoreEngine* engine);

// ---- Transport Control ----
void    hires_core_play(HiresCoreEngine* engine);
void    hires_core_pause(HiresCoreEngine* engine);
void    hires_core_stop(HiresCoreEngine* engine);
int32_t hires_core_seek_ms(HiresCoreEngine* engine, uint64_t position_ms);

// ---- Real-Time Audio Consumer Pull (Lock-Free SPSC!) ----
// Called on real-time USB isochronous or Oboe/AAudio callback thread (ZERO locks, ZERO allocs!).
// Pulls interleaved S32LE frames (MSB-aligned 24-bit in upper 24 bits or exact native precision;
// see bit_depth parameter in output_bits: 16, 24, or 32) or float32 frames for AAudio fallback.
// Returns actual frames popped; remaining frames are zero-filled if underrun occurs.
uint32_t hires_core_pop_pcm_s32(HiresCoreEngine* engine, int32_t* out_interleaved, uint32_t frames, uint32_t channels);
uint32_t hires_core_pop_pcm_s24_packed(HiresCoreEngine* engine, uint8_t* out_bytes, uint32_t frames, uint32_t channels);
uint32_t hires_core_pop_pcm_s16(HiresCoreEngine* engine, int16_t* out_interleaved, uint32_t frames, uint32_t channels);
uint32_t hires_core_pop_pcm_f32(HiresCoreEngine* engine, float* out_interleaved, uint32_t frames, uint32_t channels);

// ---- DSP & Bit-Perfect Control ----
// When bit_perfect_bypass == 1, local SW volume & local PEQ are completely bypassed for bit-exact USB PCM.
void hires_core_set_bit_perfect(HiresCoreEngine* engine, uint8_t bit_perfect_bypass);
void hires_core_set_sw_volume(HiresCoreEngine* engine, float linear_gain_0_to_1);
void hires_core_set_local_peq(HiresCoreEngine* engine, uint8_t enabled, float preamp_db, const HiresPeqBand* bands, uint32_t count);
float hires_core_compute_auto_preamp_db(const HiresPeqBand* bands, uint32_t count);
// Sets optional forced output sample rate (0 = Auto Bit-Perfect native track rate; e.g. 44100/48000/96000/192000/384000).
// Resampling is 100% bypassed when target_sr == 0 or target_sr == source_sr!
void hires_core_set_target_sample_rate(HiresCoreEngine* engine, uint32_t target_sr);

// ---- Telemetry ----
void hires_core_get_stats(HiresCoreEngine* engine, HiresEngineStats* out_stats);

// ---- FiiO JA11 / JCally JM12 HID Protocol Builders & Parsers (VID 0x2972 / PID 0x0102) ----
// Builds a 21-byte Report ID 0x02 HID packet with CRC-8/MAXIM checksum ready for USB OUT transfer.
int32_t hires_ja11_build_get_cmd(uint8_t cmd, const uint8_t* payload, uint8_t payload_len, uint8_t out_report21[21]);
int32_t hires_ja11_build_set_volume(uint8_t volume_0_to_60, uint8_t out_report21[21]);
int32_t hires_ja11_build_set_eq_program(uint8_t program_0_to_4, uint8_t out_report21[21]);
int32_t hires_ja11_build_set_preamp(float preamp_db, uint8_t out_report21[21]);
int32_t hires_ja11_build_set_peq_band(const HiresPeqBand* band, uint8_t out_report21[21]);
int32_t hires_ja11_build_save_flash(uint8_t out_report21[21]);
int32_t hires_ja11_build_reset_eq(uint8_t out_report21[21]);
int32_t hires_ja11_build_set_uac_mode(uint8_t uac_mode_0_or_1, uint8_t out_report21[21]);
int32_t hires_ja11_build_set_inline_mic(uint8_t enabled_0_or_1, uint8_t out_report21[21]);
// Parses an incoming 21-byte HID RX report into HiresJa11Status (verifies CRC-8/MAXIM + 0xEE footer).
// Returns command ID (>= 0) on valid frame, or negative error code on invalid CRC/framing.
int32_t hires_ja11_parse_rx_report(const uint8_t in_report21[21], HiresJa11Status* io_status);

#ifdef __cplusplus
}
#endif
