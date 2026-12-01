//! Hi-Res FLAC Audio Core & FiiO JA11 HID FFI Engine
//!
//! Exposes a C-compatible ABI (`include/hires_audio_core.h`) for Android C++17 / JNI:
//! - Strict 16-bit & 24-bit FLAC decoding (`claxon`) with Vorbis tag + cover art extraction
//! - Lock-free SPSC PCM ring buffer (`rtrb`) with zero-lock/zero-alloc real-time consumers
//! - Sample-accurate same-format and ring-drained cross-format gapless handover
//! - Bit-perfect bypass & double-precision 5-band biquad PEQ DSP
//! - FiiO JA11 / JCally JM12 HID 21-byte frame builder & RX parser (CRC-8/MAXIM 0x8C)

pub mod dsp;
pub mod flac_decoder;
pub mod ja11_hid;
pub mod ring_buffer;

use std::cell::UnsafeCell;
use std::ffi::{c_char, CStr};
use std::panic::AssertUnwindSafe;
use std::path::Path;
use std::sync::atomic::{AtomicBool, AtomicI32, AtomicU32, AtomicU64, AtomicU8, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::thread::{self, JoinHandle};
use std::time::Duration;

use rtrb::RingBuffer;

use crate::dsp::{compute_auto_preamp_db, CubicResampler, DspChain};
use crate::flac_decoder::{
    extract_cover_fd, extract_cover_path, probe_flac_fd, probe_flac_path,
    validate_flac_header_bytes, FlacStreamDecoder, FlacTrackInfo,
};
use crate::ja11_hid::{
    build_get_cmd, build_reset_eq, build_save_flash, build_set_eq_program, build_set_inline_mic,
    build_set_peq_band, build_set_preamp, build_set_uac_mode, build_set_volume, parse_rx_report,
    Ja11Status, PeqBand, REPORT_LEN,
};
use crate::ring_buffer::{create_pcm_ring, PcmRingConsumer, PcmRingProducer};

#[repr(i32)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum HiresPlaybackState {
    Stopped = 0,
    Playing = 1,
    Paused = 2,
    Ended = 3,
    Error = 4,
}

#[repr(C)]
#[derive(Debug, Clone, Copy, Default)]
pub struct HiresAudioFormat {
    pub sample_rate: u32,
    pub channels: u32,
    pub bit_depth: u32,
    pub total_samples: u64,
    pub duration_ms: u32,
    pub bitrate_kbps: u32,
}

#[repr(C)]
#[derive(Debug, Clone, Copy)]
pub struct HiresFlacMetadata {
    pub valid_flac: u8,
    pub sample_rate: u32,
    pub channels: u32,
    pub bit_depth: u32,
    pub total_samples: u64,
    pub duration_ms: u32,
    pub bitrate_kbps: u32,
    pub cover_art_size: u32,
    pub title: [c_char; 256],
    pub artist: [c_char; 256],
    pub album: [c_char; 256],
}

impl Default for HiresFlacMetadata {
    fn default() -> Self {
        Self {
            valid_flac: 0,
            sample_rate: 0,
            channels: 0,
            bit_depth: 0,
            total_samples: 0,
            duration_ms: 0,
            bitrate_kbps: 0,
            cover_art_size: 0,
            title: [0; 256],
            artist: [0; 256],
            album: [0; 256],
        }
    }
}

#[repr(C)]
#[derive(Debug, Clone, Copy, Default)]
pub struct HiresEngineStats {
    pub state: i32,
    pub sample_rate: u32,
    pub channels: u32,
    pub bit_depth: u32,
    pub position_ms: u64,
    pub duration_ms: u64,
    pub ring_buffered_frames: u32,
    pub ring_capacity_frames: u32,
    pub underrun_count: u64,
    pub bit_perfect_active: u8,
    pub track_changed_seq: u8,
    pub gapless_queued: u8,
    pub _pad0: u8,
}

#[derive(Debug, Clone, Copy)]
struct TrackBoundary {
    at_stream_frame: u64,
    sample_rate: u32,
    channels: u32,
    bit_depth: u32,
    duration_ms: u64,
}

#[derive(Debug, Clone, Copy, Default)]
struct TelemetrySnapshot {
    sample_rate: u32,
    channels: u32,
    bit_depth: u32,
    position_ms: u64,
    duration_ms: u64,
    playing_stream_base: u64,
    playing_track_start_frame: u64,
    track_changed_seq: u8,
}

#[derive(Debug, Clone, Copy)]
struct DspSnapshot {
    bit_perfect_bypass: bool,
    sw_volume_linear: f32,
    peq_enabled: bool,
    preamp_db: f32,
    bands: [PeqBand; 5],
    band_count: usize,
}

impl Default for DspSnapshot {
    fn default() -> Self {
        Self {
            bit_perfect_bypass: true,
            sw_volume_linear: 1.0,
            peq_enabled: false,
            preamp_db: 0.0,
            bands: [PeqBand::default(); 5],
            band_count: 0,
        }
    }
}

impl DspSnapshot {
    fn is_bit_perfect_active(&self) -> bool {
        self.bit_perfect_bypass
            || (!self.peq_enabled && (self.sw_volume_linear - 1.0).abs() < 1e-6)
    }
}

struct DecoderCmdState {
    pending_load: Option<FlacStreamDecoder>,
    pending_queue_next: Option<Option<FlacStreamDecoder>>,
    pending_seek_ms: Option<u64>,
    pending_play: bool,
    pending_pause: bool,
    pending_stop: bool,
    cmd_seq: u64,
    ack_seq: u64,
    last_cmd_result: i32,
    shutdown: bool,
}

impl Default for DecoderCmdState {
    fn default() -> Self {
        Self {
            pending_load: None,
            pending_queue_next: None,
            pending_seek_ms: None,
            pending_play: false,
            pending_pause: false,
            pending_stop: false,
            cmd_seq: 0,
            ack_seq: 0,
            last_cmd_result: 0,
            shutdown: false,
        }
    }
}

struct ConsumerCell(UnsafeCell<PcmRingConsumer>);
// SAFETY: Accessed exclusively by one consumer thread while `consumer_in_use == true`,
// or by the decoder thread while `flush_requested == true && consumer_in_use == false`.
unsafe impl Sync for ConsumerCell {}

struct BoundaryRxInner {
    rx: rtrb::Consumer<TrackBoundary>,
    next_boundary: Option<TrackBoundary>,
}

struct BoundaryRxCell(UnsafeCell<BoundaryRxInner>);
// SAFETY: Protected by the exact same Dekker flush gate as `ConsumerCell`.
unsafe impl Sync for BoundaryRxCell {}

struct TelemetryCell(UnsafeCell<TelemetrySnapshot>);
// SAFETY: Single active writer at any instant (consumer while `consumer_in_use == true`,
// or decoder while quiesced), read concurrently via seqlock (`stats_seq`).
unsafe impl Sync for TelemetryCell {}

struct EngineShared {
    control_lock: Mutex<()>,
    cmd_mutex: Mutex<DecoderCmdState>,
    cmd_cv: Condvar,
    ack_cv: Condvar,

    dsp_mutex: Mutex<DspSnapshot>,
    dsp_version: AtomicU64,

    consumer: ConsumerCell,
    boundary_rx: BoundaryRxCell,

    flush_requested: AtomicBool,
    consumer_in_use: AtomicBool,

    total_pushed_frames: AtomicU64,
    total_popped_frames: AtomicU64,
    eof_at_stream_frame: AtomicU64,
    ring_capacity_frames: u32,

    cross_format_pending: AtomicBool,
    cross_at_stream_frame: AtomicU64,
    cross_sr: AtomicU32,
    cross_ch: AtomicU32,
    cross_bits: AtomicU32,
    cross_dur_ms: AtomicU64,

    state: AtomicI32,
    active_channels: AtomicU32,
    stats_seq: AtomicU64,
    telemetry: TelemetryCell,

    underrun_count: AtomicU64,
    bit_perfect_active: AtomicU8,
    gapless_queued: AtomicU8,
    target_sample_rate: AtomicU32, // 0 = Auto (Bit-Perfect native track rate)
}

struct QuiesceGuard<'a>(&'a EngineShared);
impl Drop for QuiesceGuard<'_> {
    fn drop(&mut self) {
        self.0.flush_requested.store(false, Ordering::Release);
    }
}

struct ConsumerGuard<'a>(&'a EngineShared);
impl Drop for ConsumerGuard<'_> {
    fn drop(&mut self) {
        self.0.consumer_in_use.store(false, Ordering::Release);
    }
}

impl EngineShared {
    fn begin_consumer_quiesce(&self) -> QuiesceGuard<'_> {
        self.flush_requested.store(true, Ordering::SeqCst);
        while self.consumer_in_use.load(Ordering::SeqCst) {
            std::hint::spin_loop();
        }
        // SAFETY: `flush_requested == true` and `consumer_in_use == false`, so no consumer is active.
        unsafe {
            let rx = &mut *self.consumer.0.get();
            rx.drain_all();
            let brx = &mut *self.boundary_rx.0.get();
            brx.next_boundary = None;
            while brx.rx.pop().is_ok() {}
        }
        self.total_pushed_frames.store(0, Ordering::Release);
        self.total_popped_frames.store(0, Ordering::Release);
        self.eof_at_stream_frame.store(u64::MAX, Ordering::Release);
        self.cross_format_pending.store(false, Ordering::Release);
        QuiesceGuard(self)
    }

    #[inline]
    fn consumer_enter(&self) -> Option<ConsumerGuard<'_>> {
        if self.state.load(Ordering::Acquire) != HiresPlaybackState::Playing as i32
            || self.flush_requested.load(Ordering::SeqCst)
        {
            return None;
        }
        if self
            .consumer_in_use
            .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
            .is_err()
        {
            return None;
        }
        if self.flush_requested.load(Ordering::SeqCst)
            || self.state.load(Ordering::Acquire) != HiresPlaybackState::Playing as i32
        {
            self.consumer_in_use.store(false, Ordering::Release);
            return None;
        }
        Some(ConsumerGuard(self))
    }

    #[inline]
    fn write_telemetry<F: FnOnce(&mut TelemetrySnapshot)>(&self, f: F) {
        let s = self.stats_seq.load(Ordering::Relaxed);
        self.stats_seq.store(s.wrapping_add(1), Ordering::Release);
        std::sync::atomic::fence(Ordering::SeqCst);
        // SAFETY: Caller holds either `ConsumerGuard` or `QuiesceGuard`.
        unsafe {
            let snap = &mut *self.telemetry.0.get();
            f(snap);
        }
        self.stats_seq.store(s.wrapping_add(2), Ordering::Release);
    }

    #[inline]
    fn read_telemetry(&self) -> TelemetrySnapshot {
        loop {
            let s1 = self.stats_seq.load(Ordering::Acquire);
            if (s1 & 1) != 0 {
                std::hint::spin_loop();
                continue;
            }
            // SAFETY: Seqlock read validated by matching even sequence numbers before/after.
            let snap = unsafe { *self.telemetry.0.get() };
            std::sync::atomic::fence(Ordering::Acquire);
            let s2 = self.stats_seq.load(Ordering::Acquire);
            if s1 == s2 {
                return snap;
            }
        }
    }

    fn send_cmd<F: FnOnce(&mut DecoderCmdState)>(&self, fill: F) -> i32 {
        let _ctl = self.control_lock.lock().unwrap_or_else(|e| e.into_inner());
        let mut cmd = self.cmd_mutex.lock().unwrap_or_else(|e| e.into_inner());
        fill(&mut cmd);
        cmd.cmd_seq = cmd.cmd_seq.wrapping_add(1);
        let target = cmd.cmd_seq;
        self.cmd_cv.notify_all();
        while cmd.ack_seq != target && !cmd.shutdown {
            cmd = self.ack_cv.wait(cmd).unwrap_or_else(|e| e.into_inner());
        }
        cmd.last_cmd_result
    }
}

pub struct HiresCoreEngine {
    shared: Arc<EngineShared>,
    decoder_thread: Option<JoinHandle<()>>,
}

impl HiresCoreEngine {
    pub fn new(ring_capacity_frames: u32) -> Self {
        let cap_frames = (ring_capacity_frames as usize).max(2048);
        let (pcm_tx, pcm_rx) = create_pcm_ring(cap_frames, 2);
        let (boundary_tx, boundary_rx) = RingBuffer::<TrackBoundary>::new(64);

        let shared = Arc::new(EngineShared {
            control_lock: Mutex::new(()),
            cmd_mutex: Mutex::new(DecoderCmdState::default()),
            cmd_cv: Condvar::new(),
            ack_cv: Condvar::new(),
            dsp_mutex: Mutex::new(DspSnapshot::default()),
            dsp_version: AtomicU64::new(0),
            consumer: ConsumerCell(UnsafeCell::new(pcm_rx)),
            boundary_rx: BoundaryRxCell(UnsafeCell::new(BoundaryRxInner {
                rx: boundary_rx,
                next_boundary: None,
            })),
            flush_requested: AtomicBool::new(false),
            consumer_in_use: AtomicBool::new(false),
            total_pushed_frames: AtomicU64::new(0),
            total_popped_frames: AtomicU64::new(0),
            eof_at_stream_frame: AtomicU64::new(u64::MAX),
            ring_capacity_frames: cap_frames as u32,
            cross_format_pending: AtomicBool::new(false),
            cross_at_stream_frame: AtomicU64::new(0),
            cross_sr: AtomicU32::new(0),
            cross_ch: AtomicU32::new(0),
            cross_bits: AtomicU32::new(0),
            cross_dur_ms: AtomicU64::new(0),
            state: AtomicI32::new(HiresPlaybackState::Stopped as i32),
            active_channels: AtomicU32::new(0),
            stats_seq: AtomicU64::new(0),
            telemetry: TelemetryCell(UnsafeCell::new(TelemetrySnapshot::default())),
            underrun_count: AtomicU64::new(0),
            bit_perfect_active: AtomicU8::new(1),
            gapless_queued: AtomicU8::new(0),
            target_sample_rate: AtomicU32::new(0),
        });

        let thread_shared = Arc::clone(&shared);
        let handle = thread::Builder::new()
            .name("hires-flac-decoder".to_string())
            .spawn(move || decoder_loop(thread_shared, pcm_tx, boundary_tx))
            .expect("failed to spawn hires-flac-decoder thread");

        Self {
            shared,
            decoder_thread: Some(handle),
        }
    }
}

impl Drop for HiresCoreEngine {
    fn drop(&mut self) {
        {
            let mut cmd = self.shared.cmd_mutex.lock().unwrap_or_else(|e| e.into_inner());
            cmd.shutdown = true;
            self.shared.cmd_cv.notify_all();
            self.shared.ack_cv.notify_all();
        }
        if let Some(handle) = self.decoder_thread.take() {
            let _ = handle.join();
        }
    }
}

#[inline]
fn compute_pos_ms(snap: &TelemetrySnapshot, total_popped_frames: u64) -> u64 {
    if snap.sample_rate == 0 {
        return 0;
    }
    let rel_frames = total_popped_frames.saturating_sub(snap.playing_stream_base);
    let track_frame = snap.playing_track_start_frame.saturating_add(rel_frames);
    let ms = ((track_frame as u128 * 1000) / (snap.sample_rate as u128)) as u64;
    if snap.duration_ms > 0 {
        ms.min(snap.duration_ms)
    } else {
        ms
    }
}

fn sync_dsp_if_needed(shared: &EngineShared, dsp: &mut DspChain, seen_ver: &mut u64) {
    let ver = shared.dsp_version.load(Ordering::Acquire);
    if ver != *seen_ver {
        let snap = *shared.dsp_mutex.lock().unwrap_or_else(|e| e.into_inner());
        dsp.set_bit_perfect(snap.bit_perfect_bypass);
        dsp.set_sw_volume(snap.sw_volume_linear);
        dsp.set_peq(snap.peq_enabled, snap.preamp_db, &snap.bands[..snap.band_count]);
        shared.bit_perfect_active.store(
            if dsp.is_bit_perfect_active() { 1 } else { 0 },
            Ordering::Release,
        );
        *seen_ver = ver;
    }
}

fn push_available_frames(
    shared: &EngineShared,
    dec: &mut FlacStreamDecoder,
    pcm_tx: &mut PcmRingProducer,
    dsp: &mut DspChain,
    resampler: &mut CubicResampler,
    scratch: &mut Vec<i32>,
    max_frames_cap: usize,
) -> Result<usize, ()> {
    let ch = dec.info.channels as usize;
    if ch == 0 {
        return Err(());
    }
    let forced_sr = shared.target_sample_rate.load(Ordering::Acquire);
    let eff_sr = if forced_sr > 0 { forced_sr } else { dec.info.sample_rate };
    resampler.configure(dec.info.sample_rate, forced_sr, ch);
    dsp.set_sample_rate(eff_sr);
    let is_bp = dsp.is_bit_perfect_active() && !resampler.is_active();
    shared
        .bit_perfect_active
        .store(if is_bp { 1 } else { 0 }, Ordering::Release);

    let mut pushed_frames_total = 0usize;

    loop {
        let free_frames = pcm_tx.free_slots() / ch;
        let remaining_cap = max_frames_cap.saturating_sub(pushed_frames_total);
        let budget_frames = free_frames.min(remaining_cap);
        if budget_frames == 0 {
            break;
        }

        let slice = match dec.next_interleaved_s32() {
            Ok(s) => s,
            Err(_) => return Err(()),
        };
        if slice.is_empty() {
            break;
        }

        if !resampler.is_active() {
            let avail_frames = slice.len() / ch;
            let frames_to_push = avail_frames.min(budget_frames);
            if frames_to_push == 0 {
                break;
            }
            let samples_to_push = frames_to_push * ch;

            let written = if dsp.is_bit_perfect_active() {
                pcm_tx.push_slice(&slice[..samples_to_push])
            } else {
                scratch.clear();
                scratch.extend_from_slice(&slice[..samples_to_push]);
                dsp.process_interleaved_s32(scratch, ch);
                pcm_tx.push_slice(scratch)
            };

            let aligned_written = (written / ch) * ch;
            if aligned_written == 0 {
                break;
            }
            dec.consume_interleaved(aligned_written);
            let frames_written = (aligned_written / ch) as u64;
            shared
                .total_pushed_frames
                .fetch_add(frames_written, Ordering::Release);
            pushed_frames_total += frames_written as usize;

            if aligned_written < samples_to_push {
                break;
            }
        } else {
            // Active Hermite cubic resampling to user-requested output sample rate
            let (in_consumed, out_frames) =
                resampler.process_interleaved_s32(slice, scratch, budget_frames);
            if out_frames > 0 {
                dsp.process_interleaved_s32(scratch, ch);
                let written = pcm_tx.push_slice(&scratch[..out_frames * ch]);
                let frames_written = (written / ch) as u64;
                shared
                    .total_pushed_frames
                    .fetch_add(frames_written, Ordering::Release);
                pushed_frames_total += frames_written as usize;
            }
            if in_consumed > 0 {
                dec.consume_interleaved(in_consumed * ch);
            }
            if in_consumed == 0 && out_frames == 0 {
                break;
            }
        }
    }

    Ok(pushed_frames_total)
}

fn decoder_loop(
    shared: Arc<EngineShared>,
    mut pcm_tx: PcmRingProducer,
    mut boundary_tx: rtrb::Producer<TrackBoundary>,
) {
    let mut current_decoder: Option<FlacStreamDecoder> = None;
    let mut queued_next: Option<FlacStreamDecoder> = None;
    let mut dsp = DspChain::new();
    let mut resampler = CubicResampler::new();
    let mut seen_dsp_ver = 0u64;
    let mut dsp_scratch: Vec<i32> = Vec::with_capacity(8192);
    let mut prebuffer_allowed = false;

    loop {
        // 1. Drain & apply any pending control commands synchronously.
        let mut ack_needed: Option<(u64, i32)> = None;
        {
            let mut cmd = shared.cmd_mutex.lock().unwrap_or_else(|e| e.into_inner());
            if cmd.shutdown {
                break;
            }

            if cmd.cmd_seq != cmd.ack_seq {
                let mut result = 0i32;

                if let Some(new_dec) = cmd.pending_load.take() {
                    let _q = shared.begin_consumer_quiesce();
                    queued_next = None;
                    shared.gapless_queued.store(0, Ordering::Release);
                    shared.underrun_count.store(0, Ordering::Release);
                    unsafe {
                        (*shared.consumer.0.get()).reset_underruns();
                    }

                    dsp.set_sample_rate(new_dec.info.sample_rate);
                    dsp.reset_states();
                    resampler.reset();
                    sync_dsp_if_needed(&shared, &mut dsp, &mut seen_dsp_ver);

                    let info = new_dec.info.clone();
                    shared
                        .active_channels
                        .store(info.channels, Ordering::Release);
                    shared.write_telemetry(|snap| {
                        snap.sample_rate = info.sample_rate;
                        snap.channels = info.channels;
                        snap.bit_depth = info.bit_depth;
                        snap.duration_ms = info.duration_ms as u64;
                        snap.position_ms = 0;
                        snap.playing_stream_base = 0;
                        snap.playing_track_start_frame = 0;
                    });
                    shared
                        .state
                        .store(HiresPlaybackState::Stopped as i32, Ordering::Release);
                    current_decoder = Some(new_dec);
                    prebuffer_allowed = true;
                }

                if let Some(next_opt) = cmd.pending_queue_next.take() {
                    match next_opt {
                        Some(next_dec) => {
                            queued_next = Some(next_dec);
                            shared.gapless_queued.store(1, Ordering::Release);
                        }
                        None => {
                            queued_next = None;
                            shared.gapless_queued.store(0, Ordering::Release);
                            if shared.cross_format_pending.load(Ordering::Acquire) {
                                let pushed = shared.total_pushed_frames.load(Ordering::Acquire);
                                shared.eof_at_stream_frame.store(pushed, Ordering::SeqCst);
                                shared.cross_format_pending.store(false, Ordering::Release);
                            }
                        }
                    }
                }

                if cmd.pending_stop {
                    cmd.pending_stop = false;
                    let _q = shared.begin_consumer_quiesce();
                    shared
                        .state
                        .store(HiresPlaybackState::Stopped as i32, Ordering::Release);
                    prebuffer_allowed = false;
                    if let Some(dec) = current_decoder.as_mut() {
                        if dec.seek_ms(0).is_err() {
                            shared
                                .state
                                .store(HiresPlaybackState::Error as i32, Ordering::Release);
                        }
                        dsp.reset_states();
                        shared.write_telemetry(|snap| {
                            snap.position_ms = 0;
                            snap.playing_stream_base = 0;
                            snap.playing_track_start_frame = 0;
                        });
                    }
                }

                if let Some(target_ms) = cmd.pending_seek_ms.take() {
                    if let Some(dec) = current_decoder.as_mut() {
                        let _q = shared.begin_consumer_quiesce();
                        match dec.seek_ms(target_ms) {
                            Ok(()) => {
                                dsp.reset_states();
                                let start_frame = dec.decoded_frames();
                                let pos_ms = dec.position_ms();
                                shared.write_telemetry(|snap| {
                                    snap.position_ms = pos_ms;
                                    snap.playing_stream_base = 0;
                                    snap.playing_track_start_frame = start_frame;
                                });
                                if shared.state.load(Ordering::Acquire)
                                    == HiresPlaybackState::Ended as i32
                                {
                                    shared
                                        .state
                                        .store(HiresPlaybackState::Paused as i32, Ordering::Release);
                                }
                                prebuffer_allowed = true;
                            }
                            Err(_) => {
                                shared
                                    .state
                                    .store(HiresPlaybackState::Error as i32, Ordering::Release);
                                result = -1;
                            }
                        }
                    } else {
                        result = -1;
                    }
                }

                if cmd.pending_pause {
                    cmd.pending_pause = false;
                    if shared.state.load(Ordering::Acquire) == HiresPlaybackState::Playing as i32 {
                        shared
                            .state
                            .store(HiresPlaybackState::Paused as i32, Ordering::Release);
                    }
                }

                if cmd.pending_play {
                    cmd.pending_play = false;
                    let cur_state = shared.state.load(Ordering::Acquire);
                    if current_decoder.is_some() {
                        if cur_state == HiresPlaybackState::Ended as i32 {
                            let _q = shared.begin_consumer_quiesce();
                            if let Some(dec) = current_decoder.as_mut() {
                                if dec.seek_ms(0).is_ok() {
                                    dsp.reset_states();
                                    shared.write_telemetry(|snap| {
                                        snap.position_ms = 0;
                                        snap.playing_stream_base = 0;
                                        snap.playing_track_start_frame = 0;
                                    });
                                    shared.state.store(
                                        HiresPlaybackState::Playing as i32,
                                        Ordering::Release,
                                    );
                                } else {
                                    shared.state.store(
                                        HiresPlaybackState::Error as i32,
                                        Ordering::Release,
                                    );
                                }
                            }
                        } else if cur_state != HiresPlaybackState::Error as i32 {
                            shared
                                .state
                                .store(HiresPlaybackState::Playing as i32, Ordering::Release);
                        }
                        prebuffer_allowed = true;
                        // Synchronously prime ring buffer if empty so immediate consumer pulls succeed.
                        if shared.state.load(Ordering::Acquire)
                            == HiresPlaybackState::Playing as i32
                            && !shared.cross_format_pending.load(Ordering::Acquire)
                        {
                            if let Some(dec) = current_decoder.as_mut() {
                                sync_dsp_if_needed(&shared, &mut dsp, &mut seen_dsp_ver);
                                if push_available_frames(
                                    &shared,
                                    dec,
                                    &mut pcm_tx,
                                    &mut dsp,
                                    &mut resampler,
                                    &mut dsp_scratch,
                                    shared.ring_capacity_frames as usize,
                                )
                                .is_err()
                                {
                                    shared.state.store(
                                        HiresPlaybackState::Error as i32,
                                        Ordering::Release,
                                    );
                                }
                            }
                        }
                    }
                }

                cmd.last_cmd_result = result;
                ack_needed = Some((cmd.cmd_seq, result));
            }
        }

        if let Some((seq, _res)) = ack_needed {
            let mut cmd = shared.cmd_mutex.lock().unwrap_or_else(|e| e.into_inner());
            cmd.ack_seq = seq;
            shared.ack_cv.notify_all();
        }

        // 2. Sync DSP parameters if updated.
        sync_dsp_if_needed(&shared, &mut dsp, &mut seen_dsp_ver);

        // 3. Decode & gapless management when Playing or prebuffering.
        let cur_state = shared.state.load(Ordering::Acquire);
        let should_decode = cur_state == HiresPlaybackState::Playing as i32
            || (prebuffer_allowed
                && (cur_state == HiresPlaybackState::Stopped as i32
                    || cur_state == HiresPlaybackState::Paused as i32));

        if !should_decode || current_decoder.is_none() {
            let cmd = shared.cmd_mutex.lock().unwrap_or_else(|e| e.into_inner());
            if !cmd.shutdown && cmd.cmd_seq == cmd.ack_seq {
                let _ = shared
                    .cmd_cv
                    .wait_timeout(cmd, Duration::from_millis(5))
                    .unwrap_or_else(|e| e.into_inner());
            }
            continue;
        }

        // Handle pending cross-format handover waiting on Track A ring drain.
        if shared.cross_format_pending.load(Ordering::Acquire) {
            let cmd = shared.cmd_mutex.lock().unwrap_or_else(|e| e.into_inner());
            if !cmd.shutdown && cmd.cmd_seq == cmd.ack_seq {
                let _ = shared
                    .cmd_cv
                    .wait_timeout(cmd, Duration::from_micros(500))
                    .unwrap_or_else(|e| e.into_inner());
            }
            continue;
        }

        // If cross-format drain just completed while Playing, promote queued_next -> current_decoder!
        let needs_cross_promote = if let Some(dec) = current_decoder.as_ref() {
            dec.is_eof()
                && queued_next.is_some()
                && shared.eof_at_stream_frame.load(Ordering::Acquire) == u64::MAX
                && shared.total_pushed_frames.load(Ordering::Acquire)
                    == shared.total_popped_frames.load(Ordering::Acquire)
        } else {
            false
        };

        if needs_cross_promote {
            if let Some(next_dec) = queued_next.take() {
                shared.gapless_queued.store(0, Ordering::Release);
                dsp.set_sample_rate(next_dec.info.sample_rate);
                dsp.reset_states();
                current_decoder = Some(next_dec);
            }
        }

        let mut progressed = false;
        let mut waiting_cross_format = false;
        let mut waiting_eof = false;

        if let Some(dec) = current_decoder.as_mut() {
            let ch = dec.info.channels.max(1) as usize;
            let free_frames = pcm_tx.free_slots() / ch;
            if free_frames > 0 && !dec.is_eof() {
                match push_available_frames(
                    &shared,
                    dec,
                    &mut pcm_tx,
                    &mut dsp,
                    &mut resampler,
                    &mut dsp_scratch,
                    free_frames.min(4096),
                ) {
                    Ok(pushed) => {
                        if pushed > 0 {
                            progressed = true;
                        }
                    }
                    Err(()) => {
                        shared
                            .state
                            .store(HiresPlaybackState::Error as i32, Ordering::Release);
                        prebuffer_allowed = false;
                        continue;
                    }
                }
            }

            if dec.is_eof() {
                if let Some(mut next_dec) = queued_next.take() {
                    let same_format = next_dec.info.sample_rate == dec.info.sample_rate
                        && next_dec.info.channels == dec.info.channels
                        && next_dec.info.bit_depth == dec.info.bit_depth;
                    let pushed_at = shared.total_pushed_frames.load(Ordering::Acquire);

                    if same_format {
                        shared.eof_at_stream_frame.store(u64::MAX, Ordering::SeqCst);
                        let _ = boundary_tx.push(TrackBoundary {
                            at_stream_frame: pushed_at,
                            sample_rate: next_dec.info.sample_rate,
                            channels: next_dec.info.channels,
                            bit_depth: next_dec.info.bit_depth,
                            duration_ms: next_dec.info.duration_ms as u64,
                        });
                        shared.gapless_queued.store(0, Ordering::Release);
                        current_decoder = Some(next_dec);
                        progressed = true;
                    } else {
                        // Cross-format gapless: pre-decode Track B's first block, hold Track B in
                        // `queued_next`, and wait until consumer drains 100% of Track A from ring.
                        let _ = next_dec.next_interleaved_s32();
                        let next_info = next_dec.info.clone();
                        queued_next = Some(next_dec);

                        shared.eof_at_stream_frame.store(u64::MAX, Ordering::SeqCst);
                        shared.cross_sr.store(next_info.sample_rate, Ordering::Release);
                        shared.cross_ch.store(next_info.channels, Ordering::Release);
                        shared.cross_bits.store(next_info.bit_depth, Ordering::Release);
                        shared
                            .cross_dur_ms
                            .store(next_info.duration_ms as u64, Ordering::Release);
                        shared
                            .cross_at_stream_frame
                            .store(pushed_at, Ordering::Release);
                        shared.cross_format_pending.store(true, Ordering::SeqCst);
                        waiting_cross_format = true;
                    }
                } else {
                    let pushed_at = shared.total_pushed_frames.load(Ordering::Acquire);
                    if shared.eof_at_stream_frame.load(Ordering::Acquire) == u64::MAX {
                        shared.eof_at_stream_frame.store(pushed_at, Ordering::SeqCst);
                    }
                    waiting_eof = true;
                }
            }
        }

        if waiting_cross_format || waiting_eof || !progressed {
            let wait_dur = if waiting_cross_format {
                Duration::from_micros(500)
            } else {
                Duration::from_millis(2)
            };
            let cmd = shared.cmd_mutex.lock().unwrap_or_else(|e| e.into_inner());
            if !cmd.shutdown && cmd.cmd_seq == cmd.ack_seq {
                let _ = shared
                    .cmd_cv
                    .wait_timeout(cmd, wait_dur)
                    .unwrap_or_else(|e| e.into_inner());
            }
        }
    }
}

fn advance_boundaries(
    shared: &EngineShared,
    popped_after: u64,
    snap: &mut TelemetrySnapshot,
) {
    // SAFETY: Caller holds `ConsumerGuard`.
    let brx = unsafe { &mut *shared.boundary_rx.0.get() };
    if brx.next_boundary.is_none() {
        brx.next_boundary = brx.rx.pop().ok();
    }
    while let Some(b) = brx.next_boundary {
        if popped_after >= b.at_stream_frame {
            snap.sample_rate = b.sample_rate;
            snap.channels = b.channels;
            snap.bit_depth = b.bit_depth;
            snap.duration_ms = b.duration_ms;
            snap.playing_stream_base = b.at_stream_frame;
            snap.playing_track_start_frame = 0;
            snap.track_changed_seq = snap.track_changed_seq.wrapping_add(1);
            shared.active_channels.store(b.channels, Ordering::Release);
            brx.next_boundary = brx.rx.pop().ok();
        } else {
            break;
        }
    }
}

trait PcmPopTarget {
    fn pop_frames(&mut self, consumer: &mut PcmRingConsumer, frames: usize, ch: usize) -> usize;
    fn zero_frames(&mut self, from_frame: usize, to_frame: usize, ch: usize);
}

impl PcmPopTarget for &mut [i32] {
    #[inline]
    fn pop_frames(&mut self, consumer: &mut PcmRingConsumer, frames: usize, ch: usize) -> usize {
        consumer.pop_s32(&mut self[..frames * ch], ch)
    }
    #[inline]
    fn zero_frames(&mut self, from_frame: usize, to_frame: usize, ch: usize) {
        self[from_frame * ch..to_frame * ch].fill(0);
    }
}

struct S24PackedBuf<'a>(&'a mut [u8]);

impl PcmPopTarget for S24PackedBuf<'_> {
    #[inline]
    fn pop_frames(&mut self, consumer: &mut PcmRingConsumer, frames: usize, ch: usize) -> usize {
        consumer.pop_s24_packed(&mut self.0[..frames * ch * 3], frames, ch)
    }
    #[inline]
    fn zero_frames(&mut self, from_frame: usize, to_frame: usize, ch: usize) {
        self.0[from_frame * ch * 3..to_frame * ch * 3].fill(0);
    }
}

impl PcmPopTarget for &mut [i16] {
    #[inline]
    fn pop_frames(&mut self, consumer: &mut PcmRingConsumer, frames: usize, ch: usize) -> usize {
        consumer.pop_s16(&mut self[..frames * ch], ch)
    }
    #[inline]
    fn zero_frames(&mut self, from_frame: usize, to_frame: usize, ch: usize) {
        self[from_frame * ch..to_frame * ch].fill(0);
    }
}

impl PcmPopTarget for &mut [f32] {
    #[inline]
    fn pop_frames(&mut self, consumer: &mut PcmRingConsumer, frames: usize, ch: usize) -> usize {
        consumer.pop_f32(&mut self[..frames * ch], ch)
    }
    #[inline]
    fn zero_frames(&mut self, from_frame: usize, to_frame: usize, ch: usize) {
        self[from_frame * ch..to_frame * ch].fill(0.0);
    }
}

fn pop_pcm_common<T: PcmPopTarget>(
    engine: *mut HiresCoreEngine,
    frames: u32,
    channels: u32,
    mut target: T,
) -> u32 {
    if engine.is_null() || frames == 0 || channels == 0 {
        return 0;
    }
    let ch = channels as usize;
    let req_frames = frames as usize;
    if req_frames.checked_mul(ch).is_none() {
        return 0;
    }

    // SAFETY: Caller guarantees `engine` is a valid non-null pointer from `hires_core_create`.
    let shared = unsafe { &(*engine).shared };

    let Some(_guard) = shared.consumer_enter() else {
        target.zero_frames(0, req_frames, ch);
        return 0;
    };

    let active_ch = shared.active_channels.load(Ordering::Acquire);
    if channels > 2 || active_ch == 0 || channels != active_ch {
        target.zero_frames(0, req_frames, ch);
        return 0;
    }

    // SAFETY: Protected by `ConsumerGuard`.
    let consumer = unsafe { &mut *shared.consumer.0.get() };
    let popped_before = shared.total_popped_frames.load(Ordering::Acquire);

    let mut cross_pending = shared.cross_format_pending.load(Ordering::SeqCst);
    let mut eof_frame = shared.eof_at_stream_frame.load(Ordering::SeqCst);

    if !cross_pending && eof_frame == u64::MAX {
        let avail_frames = consumer.buffered_samples() / ch;
        if avail_frames < req_frames {
            // Re-check after reading ring level to avoid false underrun at EOF / cross-format boundary.
            cross_pending = shared.cross_format_pending.load(Ordering::SeqCst);
            eof_frame = shared.eof_at_stream_frame.load(Ordering::SeqCst);
        }
    }

    if cross_pending {
        let target_frame = shared.cross_at_stream_frame.load(Ordering::Acquire);
        let remaining = target_frame.saturating_sub(popped_before) as usize;
        let to_pop = req_frames.min(remaining);
        let popped = if to_pop > 0 {
            target.pop_frames(consumer, to_pop, ch)
        } else {
            0
        };
        if popped < req_frames {
            target.zero_frames(popped, req_frames, ch);
        }
        shared
            .underrun_count
            .store(consumer.underrun_count(), Ordering::Release);
        let popped_after = popped_before + popped as u64;
        shared
            .total_popped_frames
            .store(popped_after, Ordering::Release);

        if popped_after >= target_frame {
            let new_sr = shared.cross_sr.load(Ordering::Acquire);
            let new_ch = shared.cross_ch.load(Ordering::Acquire);
            let new_bits = shared.cross_bits.load(Ordering::Acquire);
            let new_dur = shared.cross_dur_ms.load(Ordering::Acquire);
            shared.write_telemetry(|snap| {
                advance_boundaries(shared, popped_after, snap);
                snap.sample_rate = new_sr;
                snap.channels = new_ch;
                snap.bit_depth = new_bits;
                snap.duration_ms = new_dur;
                snap.position_ms = 0;
                snap.playing_stream_base = target_frame;
                snap.playing_track_start_frame = 0;
                snap.track_changed_seq = snap.track_changed_seq.wrapping_add(1);
            });
            shared.active_channels.store(new_ch, Ordering::Release);
            shared.cross_format_pending.store(false, Ordering::SeqCst);
        } else {
            shared.write_telemetry(|snap| {
                advance_boundaries(shared, popped_after, snap);
                snap.position_ms = compute_pos_ms(snap, popped_after);
            });
        }
        return popped as u32;
    }

    if eof_frame != u64::MAX {
        let remaining = eof_frame.saturating_sub(popped_before) as usize;
        let to_pop = req_frames.min(remaining);
        let popped = if to_pop > 0 {
            target.pop_frames(consumer, to_pop, ch)
        } else {
            0
        };
        if popped < req_frames {
            target.zero_frames(popped, req_frames, ch);
        }
        shared
            .underrun_count
            .store(consumer.underrun_count(), Ordering::Release);
        let popped_after = popped_before + popped as u64;
        shared
            .total_popped_frames
            .store(popped_after, Ordering::Release);

        shared.write_telemetry(|snap| {
            advance_boundaries(shared, popped_after, snap);
            snap.position_ms = compute_pos_ms(snap, popped_after);
        });
        if popped_after >= eof_frame {
            shared
                .state
                .store(HiresPlaybackState::Ended as i32, Ordering::Release);
        }
        return popped as u32;
    }

    let popped = target.pop_frames(consumer, req_frames, ch);
    shared
        .underrun_count
        .store(consumer.underrun_count(), Ordering::Release);
    let popped_after = popped_before + popped as u64;
    shared
        .total_popped_frames
        .store(popped_after, Ordering::Release);

    shared.write_telemetry(|snap| {
        advance_boundaries(shared, popped_after, snap);
        snap.position_ms = compute_pos_ms(snap, popped_after);
    });

    popped as u32
}

unsafe fn cstr_to_str<'a>(ptr: *const c_char) -> Option<&'a str> {
    if ptr.is_null() {
        return None;
    }
    CStr::from_ptr(ptr).to_str().ok()
}

fn copy_str_to_c_buf(src: &str, dst: &mut [c_char; 256]) {
    dst.fill(0);
    let max_bytes = dst.len() - 1;
    let mut end = src.len().min(max_bytes);
    while end > 0 && !src.is_char_boundary(end) {
        end -= 1;
    }
    for (i, &b) in src.as_bytes()[..end].iter().enumerate() {
        dst[i] = b as c_char;
    }
    dst[end] = 0;
}

fn fill_metadata(info: &FlacTrackInfo, out: &mut HiresFlacMetadata) {
    out.valid_flac = 1;
    out.sample_rate = info.sample_rate;
    out.channels = info.channels;
    out.bit_depth = info.bit_depth;
    out.total_samples = info.total_samples;
    out.duration_ms = info.duration_ms;
    out.bitrate_kbps = info.bitrate_kbps;
    out.cover_art_size = info.cover_art_size;
    copy_str_to_c_buf(&info.title, &mut out.title);
    copy_str_to_c_buf(&info.artist, &mut out.artist);
    copy_str_to_c_buf(&info.album, &mut out.album);
}

fn fill_audio_format(info: &FlacTrackInfo, out: &mut HiresAudioFormat) {
    out.sample_rate = info.sample_rate;
    out.channels = info.channels;
    out.bit_depth = info.bit_depth;
    out.total_samples = info.total_samples;
    out.duration_ms = info.duration_ms;
    out.bitrate_kbps = info.bitrate_kbps;
}

#[inline]
unsafe fn write_report21(out_report21: *mut u8, report: [u8; REPORT_LEN]) -> i32 {
    if out_report21.is_null() {
        return -1;
    }
    std::ptr::copy_nonoverlapping(report.as_ptr(), out_report21, REPORT_LEN);
    0
}

#[cfg(unix)]
unsafe fn close_detached_fd_if_valid(fd: i32) {
    use std::os::unix::io::FromRawFd;
    if fd >= 0 {
        drop(std::fs::File::from_raw_fd(fd));
    }
}

fn load_decoder(
    engine: *mut HiresCoreEngine,
    dec: FlacStreamDecoder,
    out_fmt: *mut HiresAudioFormat,
) -> i32 {
    if engine.is_null() {
        return -1;
    }
    if !out_fmt.is_null() {
        // SAFETY: Caller guarantees `out_fmt` is valid if non-null.
        unsafe { fill_audio_format(&dec.info, &mut *out_fmt) };
    }
    // SAFETY: `engine` is valid and non-null.
    let shared = unsafe { &(*engine).shared };
    shared.send_cmd(|cmd| {
        cmd.pending_load = Some(dec);
    })
}

fn queue_next_decoder(engine: *mut HiresCoreEngine, dec: FlacStreamDecoder) -> i32 {
    if engine.is_null() {
        return -1;
    }
    // SAFETY: `engine` is valid and non-null.
    let shared = unsafe { &(*engine).shared };
    shared.send_cmd(|cmd| {
        cmd.pending_queue_next = Some(Some(dec));
    })
}

// ============================================================================
// extern "C" FFI Exports (35 symbols matching include/hires_audio_core.h)
// ============================================================================

#[no_mangle]
pub unsafe extern "C" fn hires_core_create(ring_capacity_frames: u32) -> *mut HiresCoreEngine {
    std::panic::catch_unwind(AssertUnwindSafe(|| {
        Box::into_raw(Box::new(HiresCoreEngine::new(ring_capacity_frames)))
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub unsafe extern "C" fn hires_core_destroy(engine: *mut HiresCoreEngine) {
    let _ = std::panic::catch_unwind(AssertUnwindSafe(|| {
        if !engine.is_null() {
            drop(Box::from_raw(engine));
        }
    }));
}

#[no_mangle]
pub unsafe extern "C" fn hires_flac_validate_header(bytes: *const u8, len: usize) -> i32 {
    std::panic::catch_unwind(AssertUnwindSafe(|| {
        if bytes.is_null() || len < 8 {
            return 0;
        }
        let slice = std::slice::from_raw_parts(bytes, len);
        if validate_flac_header_bytes(slice) {
            1
        } else {
            0
        }
    }))
    .unwrap_or(0)
}

#[no_mangle]
pub unsafe extern "C" fn hires_flac_probe_path(
    path_utf8: *const c_char,
    out_meta: *mut HiresFlacMetadata,
) -> i32 {
    std::panic::catch_unwind(AssertUnwindSafe(|| {
        if !out_meta.is_null() {
            *out_meta = HiresFlacMetadata::default();
        }
        let Some(path_str) = cstr_to_str(path_utf8) else {
            return -1;
        };
        match probe_flac_path(Path::new(path_str)) {
            Ok(info) => {
                if !out_meta.is_null() {
                    fill_metadata(&info, &mut *out_meta);
                }
                0
            }
            Err(_) => -1,
        }
    }))
    .unwrap_or(-1)
}

#[no_mangle]
pub unsafe extern "C" fn hires_flac_probe_fd(
    fd: i32,
    file_size_bytes: u64,
    out_meta: *mut HiresFlacMetadata,
) -> i32 {
    std::panic::catch_unwind(AssertUnwindSafe(|| {
        if !out_meta.is_null() {
            *out_meta = HiresFlacMetadata::default();
        }
        match probe_flac_fd(fd, file_size_bytes) {
            Ok(info) => {
                if !out_meta.is_null() {
                    fill_metadata(&info, &mut *out_meta);
                }
                0
            }
            Err(_) => -1,
        }
    }))
    .unwrap_or(-1)
}

#[no_mangle]
pub unsafe extern "C" fn hires_flac_extract_cover_fd(
    fd: i32,
    out_buf: *mut u8,
    max_bytes: u32,
) -> u32 {
    std::panic::catch_unwind(AssertUnwindSafe(|| {
        if out_buf.is_null() || max_bytes == 0 {
            return 0;
        }
        match extract_cover_fd(fd) {
            Ok(Some(bytes)) => {
                let n = bytes.len().min(max_bytes as usize);
                std::ptr::copy_nonoverlapping(bytes.as_ptr(), out_buf, n);
                n as u32
            }
            _ => 0,
        }
    }))
    .unwrap_or(0)
}

#[no_mangle]
pub unsafe extern "C" fn hires_flac_extract_cover_path(
    path_utf8: *const c_char,
    out_buf: *mut u8,
    max_bytes: u32,
) -> u32 {
    std::panic::catch_unwind(AssertUnwindSafe(|| {
        if out_buf.is_null() || max_bytes == 0 {
            return 0;
        }
        let Some(path_str) = cstr_to_str(path_utf8) else {
            return 0;
        };
        match extract_cover_path(Path::new(path_str)) {
            Ok(Some(bytes)) => {
                let n = bytes.len().min(max_bytes as usize);
                std::ptr::copy_nonoverlapping(bytes.as_ptr(), out_buf, n);
                n as u32
            }
            _ => 0,
        }
    }))
    .unwrap_or(0)
}

#[no_mangle]
pub unsafe extern "C" fn hires_core_load_path(
    engine: *mut HiresCoreEngine,
    path_utf8: *const c_char,
    out_fmt: *mut HiresAudioFormat,
) -> i32 {
    std::panic::catch_unwind(AssertUnwindSafe(|| {
        if engine.is_null() {
            return -1;
        }
        let Some(path_str) = cstr_to_str(path_utf8) else {
            return -1;
        };
        match FlacStreamDecoder::open_path(Path::new(path_str)) {
            Ok(dec) => load_decoder(engine, dec, out_fmt),
            Err(_) => -1,
        }
    }))
    .unwrap_or(-1)
}

#[no_mangle]
pub unsafe extern "C" fn hires_core_load_fd(
    engine: *mut HiresCoreEngine,
    detached_fd: i32,
    file_size_bytes: u64,
    out_fmt: *mut HiresAudioFormat,
) -> i32 {
    std::panic::catch_unwind(AssertUnwindSafe(|| {
        if engine.is_null() {
            #[cfg(unix)]
            close_detached_fd_if_valid(detached_fd);
            return -1;
        }
        match FlacStreamDecoder::open_detached_fd(detached_fd, file_size_bytes) {
            Ok(dec) => load_decoder(engine, dec, out_fmt),
            Err(_) => -1,
        }
    }))
    .unwrap_or(-1)
}

#[no_mangle]
pub unsafe extern "C" fn hires_core_queue_next_path(
    engine: *mut HiresCoreEngine,
    path_utf8: *const c_char,
) -> i32 {
    std::panic::catch_unwind(AssertUnwindSafe(|| {
        if engine.is_null() {
            return -1;
        }
        let Some(path_str) = cstr_to_str(path_utf8) else {
            return -1;
        };
        match FlacStreamDecoder::open_path(Path::new(path_str)) {
            Ok(dec) => queue_next_decoder(engine, dec),
            Err(_) => -1,
        }
    }))
    .unwrap_or(-1)
}

#[no_mangle]
pub unsafe extern "C" fn hires_core_queue_next_fd(
    engine: *mut HiresCoreEngine,
    detached_fd: i32,
    file_size_bytes: u64,
) -> i32 {
    std::panic::catch_unwind(AssertUnwindSafe(|| {
        if engine.is_null() {
            #[cfg(unix)]
            close_detached_fd_if_valid(detached_fd);
            return -1;
        }
        match FlacStreamDecoder::open_detached_fd(detached_fd, file_size_bytes) {
            Ok(dec) => queue_next_decoder(engine, dec),
            Err(_) => -1,
        }
    }))
    .unwrap_or(-1)
}

#[no_mangle]
pub unsafe extern "C" fn hires_core_clear_next(engine: *mut HiresCoreEngine) {
    let _ = std::panic::catch_unwind(AssertUnwindSafe(|| {
        if engine.is_null() {
            return;
        }
        let shared = &(*engine).shared;
        let _ = shared.send_cmd(|cmd| {
            cmd.pending_queue_next = Some(None);
        });
    }));
}

#[no_mangle]
pub unsafe extern "C" fn hires_core_play(engine: *mut HiresCoreEngine) {
    let _ = std::panic::catch_unwind(AssertUnwindSafe(|| {
        if engine.is_null() {
            return;
        }
        let shared = &(*engine).shared;
        let _ = shared.send_cmd(|cmd| {
            cmd.pending_pause = false;
            cmd.pending_play = true;
        });
    }));
}

#[no_mangle]
pub unsafe extern "C" fn hires_core_pause(engine: *mut HiresCoreEngine) {
    let _ = std::panic::catch_unwind(AssertUnwindSafe(|| {
        if engine.is_null() {
            return;
        }
        let shared = &(*engine).shared;
        let _ = shared.send_cmd(|cmd| {
            cmd.pending_play = false;
            cmd.pending_pause = true;
        });
    }));
}

#[no_mangle]
pub unsafe extern "C" fn hires_core_stop(engine: *mut HiresCoreEngine) {
    let _ = std::panic::catch_unwind(AssertUnwindSafe(|| {
        if engine.is_null() {
            return;
        }
        let shared = &(*engine).shared;
        let _ = shared.send_cmd(|cmd| {
            cmd.pending_play = false;
            cmd.pending_pause = false;
            cmd.pending_stop = true;
        });
    }));
}

#[no_mangle]
pub unsafe extern "C" fn hires_core_seek_ms(
    engine: *mut HiresCoreEngine,
    position_ms: u64,
) -> i32 {
    std::panic::catch_unwind(AssertUnwindSafe(|| {
        if engine.is_null() {
            return -1;
        }
        let shared = &(*engine).shared;
        shared.send_cmd(|cmd| {
            cmd.pending_seek_ms = Some(position_ms);
        })
    }))
    .unwrap_or(-1)
}

#[no_mangle]
pub unsafe extern "C" fn hires_core_pop_pcm_s32(
    engine: *mut HiresCoreEngine,
    out_interleaved: *mut i32,
    frames: u32,
    channels: u32,
) -> u32 {
    std::panic::catch_unwind(AssertUnwindSafe(|| {
        if out_interleaved.is_null() || frames == 0 || channels == 0 {
            return 0;
        }
        let ch = channels as usize;
        let Some(total_samples) = (frames as usize).checked_mul(ch) else {
            return 0;
        };
        let slice = std::slice::from_raw_parts_mut(out_interleaved, total_samples);
        pop_pcm_common(engine, frames, channels, slice)
    }))
    .unwrap_or(0)
}

#[no_mangle]
pub unsafe extern "C" fn hires_core_pop_pcm_s24_packed(
    engine: *mut HiresCoreEngine,
    out_bytes: *mut u8,
    frames: u32,
    channels: u32,
) -> u32 {
    std::panic::catch_unwind(AssertUnwindSafe(|| {
        if out_bytes.is_null() || frames == 0 || channels == 0 {
            return 0;
        }
        let ch = channels as usize;
        let Some(total_samples) = (frames as usize).checked_mul(ch) else {
            return 0;
        };
        let Some(total_bytes) = total_samples.checked_mul(3) else {
            return 0;
        };
        let slice = std::slice::from_raw_parts_mut(out_bytes, total_bytes);
        pop_pcm_common(engine, frames, channels, S24PackedBuf(slice))
    }))
    .unwrap_or(0)
}

#[no_mangle]
pub unsafe extern "C" fn hires_core_pop_pcm_s16(
    engine: *mut HiresCoreEngine,
    out_interleaved: *mut i16,
    frames: u32,
    channels: u32,
) -> u32 {
    std::panic::catch_unwind(AssertUnwindSafe(|| {
        if out_interleaved.is_null() || frames == 0 || channels == 0 {
            return 0;
        }
        let ch = channels as usize;
        let Some(total_samples) = (frames as usize).checked_mul(ch) else {
            return 0;
        };
        let slice = std::slice::from_raw_parts_mut(out_interleaved, total_samples);
        pop_pcm_common(engine, frames, channels, slice)
    }))
    .unwrap_or(0)
}

#[no_mangle]
pub unsafe extern "C" fn hires_core_pop_pcm_f32(
    engine: *mut HiresCoreEngine,
    out_interleaved: *mut f32,
    frames: u32,
    channels: u32,
) -> u32 {
    std::panic::catch_unwind(AssertUnwindSafe(|| {
        if out_interleaved.is_null() || frames == 0 || channels == 0 {
            return 0;
        }
        let ch = channels as usize;
        let Some(total_samples) = (frames as usize).checked_mul(ch) else {
            return 0;
        };
        let slice = std::slice::from_raw_parts_mut(out_interleaved, total_samples);
        pop_pcm_common(engine, frames, channels, slice)
    }))
    .unwrap_or(0)
}

#[no_mangle]
pub unsafe extern "C" fn hires_core_set_bit_perfect(
    engine: *mut HiresCoreEngine,
    bit_perfect_bypass: u8,
) {
    let _ = std::panic::catch_unwind(AssertUnwindSafe(|| {
        if engine.is_null() {
            return;
        }
        let shared = &(*engine).shared;
        let mut snap = shared.dsp_mutex.lock().unwrap_or_else(|e| e.into_inner());
        snap.bit_perfect_bypass = bit_perfect_bypass != 0;
        shared
            .bit_perfect_active
            .store(if snap.is_bit_perfect_active() { 1 } else { 0 }, Ordering::Release);
        shared.dsp_version.fetch_add(1, Ordering::Release);
        shared.cmd_cv.notify_all();
    }));
}

#[no_mangle]
pub unsafe extern "C" fn hires_core_set_sw_volume(
    engine: *mut HiresCoreEngine,
    linear_gain_0_to_1: f32,
) {
    let _ = std::panic::catch_unwind(AssertUnwindSafe(|| {
        if engine.is_null() || !linear_gain_0_to_1.is_finite() {
            return;
        }
        let shared = &(*engine).shared;
        let mut snap = shared.dsp_mutex.lock().unwrap_or_else(|e| e.into_inner());
        snap.sw_volume_linear = linear_gain_0_to_1.clamp(0.0, 1.0);
        shared
            .bit_perfect_active
            .store(if snap.is_bit_perfect_active() { 1 } else { 0 }, Ordering::Release);
        shared.dsp_version.fetch_add(1, Ordering::Release);
        shared.cmd_cv.notify_all();
    }));
}

#[no_mangle]
pub unsafe extern "C" fn hires_core_set_local_peq(
    engine: *mut HiresCoreEngine,
    enabled: u8,
    preamp_db: f32,
    bands: *const PeqBand,
    count: u32,
) {
    let _ = std::panic::catch_unwind(AssertUnwindSafe(|| {
        if engine.is_null() {
            return;
        }
        let n = if bands.is_null() {
            0
        } else {
            (count as usize).min(5)
        };
        let slice = if n > 0 {
            std::slice::from_raw_parts(bands, n)
        } else {
            &[]
        };

        let shared = &(*engine).shared;
        let mut snap = shared.dsp_mutex.lock().unwrap_or_else(|e| e.into_inner());
        snap.peq_enabled = enabled != 0;
        snap.preamp_db = if preamp_db.is_finite() {
            preamp_db.clamp(-12.0, 12.0)
        } else {
            0.0
        };
        snap.band_count = n;
        for (i, b) in slice.iter().enumerate() {
            snap.bands[i] = *b;
        }
        shared
            .bit_perfect_active
            .store(if snap.is_bit_perfect_active() { 1 } else { 0 }, Ordering::Release);
        shared.dsp_version.fetch_add(1, Ordering::Release);
        shared.cmd_cv.notify_all();
    }));
}

#[no_mangle]
pub unsafe extern "C" fn hires_core_compute_auto_preamp_db(
    bands: *const PeqBand,
    count: u32,
) -> f32 {
    std::panic::catch_unwind(AssertUnwindSafe(|| {
        if bands.is_null() || count == 0 {
            return 0.0;
        }
        let n = (count as usize).min(5);
        let slice = std::slice::from_raw_parts(bands, n);
        compute_auto_preamp_db(slice)
    }))
    .unwrap_or(0.0)
}

#[no_mangle]
pub unsafe extern "C" fn hires_core_set_target_sample_rate(
    engine: *mut HiresCoreEngine,
    target_sr: u32,
) {
    let _ = std::panic::catch_unwind(AssertUnwindSafe(|| {
        if engine.is_null() {
            return;
        }
        let shared = &(*engine).shared;
        shared
            .target_sample_rate
            .store(target_sr, Ordering::Release);
    }));
}

#[no_mangle]
pub unsafe extern "C" fn hires_core_get_stats(
    engine: *mut HiresCoreEngine,
    out_stats: *mut HiresEngineStats,
) {
    let _ = std::panic::catch_unwind(AssertUnwindSafe(|| {
        if engine.is_null() || out_stats.is_null() {
            return;
        }
        let shared = &(*engine).shared;
        let snap = shared.read_telemetry();
        let pushed = shared.total_pushed_frames.load(Ordering::Acquire);
        let popped = shared.total_popped_frames.load(Ordering::Acquire);
        let buffered = pushed
            .saturating_sub(popped)
            .min(shared.ring_capacity_frames as u64) as u32;

        *out_stats = HiresEngineStats {
            state: shared.state.load(Ordering::Acquire),
            sample_rate: snap.sample_rate,
            channels: snap.channels,
            bit_depth: snap.bit_depth,
            position_ms: snap.position_ms,
            duration_ms: snap.duration_ms,
            ring_buffered_frames: buffered,
            ring_capacity_frames: shared.ring_capacity_frames,
            underrun_count: shared.underrun_count.load(Ordering::Acquire),
            bit_perfect_active: shared.bit_perfect_active.load(Ordering::Acquire),
            track_changed_seq: snap.track_changed_seq,
            gapless_queued: shared.gapless_queued.load(Ordering::Acquire),
            _pad0: 0,
        };
    }));
}

#[no_mangle]
pub unsafe extern "C" fn hires_ja11_build_get_cmd(
    cmd: u8,
    payload: *const u8,
    payload_len: u8,
    out_report21: *mut u8,
) -> i32 {
    std::panic::catch_unwind(AssertUnwindSafe(|| {
        if out_report21.is_null() || (payload_len > 0 && payload.is_null()) {
            return -1;
        }
        let slice = if payload_len > 0 {
            std::slice::from_raw_parts(payload, payload_len as usize)
        } else {
            &[]
        };
        match build_get_cmd(cmd, slice) {
            Ok(report) => write_report21(out_report21, report),
            Err(_) => -1,
        }
    }))
    .unwrap_or(-1)
}

#[no_mangle]
pub unsafe extern "C" fn hires_ja11_build_set_volume(
    volume_0_to_60: u8,
    out_report21: *mut u8,
) -> i32 {
    std::panic::catch_unwind(AssertUnwindSafe(|| {
        write_report21(out_report21, build_set_volume(volume_0_to_60))
    }))
    .unwrap_or(-1)
}

#[no_mangle]
pub unsafe extern "C" fn hires_ja11_build_set_eq_program(
    program_0_to_4: u8,
    out_report21: *mut u8,
) -> i32 {
    std::panic::catch_unwind(AssertUnwindSafe(|| {
        write_report21(out_report21, build_set_eq_program(program_0_to_4))
    }))
    .unwrap_or(-1)
}

#[no_mangle]
pub unsafe extern "C" fn hires_ja11_build_set_preamp(
    preamp_db: f32,
    out_report21: *mut u8,
) -> i32 {
    std::panic::catch_unwind(AssertUnwindSafe(|| {
        write_report21(out_report21, build_set_preamp(preamp_db))
    }))
    .unwrap_or(-1)
}

#[no_mangle]
pub unsafe extern "C" fn hires_ja11_build_set_peq_band(
    band: *const PeqBand,
    out_report21: *mut u8,
) -> i32 {
    std::panic::catch_unwind(AssertUnwindSafe(|| {
        if band.is_null() || out_report21.is_null() {
            return -1;
        }
        write_report21(out_report21, build_set_peq_band(&*band))
    }))
    .unwrap_or(-1)
}

#[no_mangle]
pub unsafe extern "C" fn hires_ja11_build_save_flash(out_report21: *mut u8) -> i32 {
    std::panic::catch_unwind(AssertUnwindSafe(|| {
        write_report21(out_report21, build_save_flash())
    }))
    .unwrap_or(-1)
}

#[no_mangle]
pub unsafe extern "C" fn hires_ja11_build_reset_eq(out_report21: *mut u8) -> i32 {
    std::panic::catch_unwind(AssertUnwindSafe(|| {
        write_report21(out_report21, build_reset_eq())
    }))
    .unwrap_or(-1)
}

#[no_mangle]
pub unsafe extern "C" fn hires_ja11_build_set_uac_mode(
    uac_mode_0_or_1: u8,
    out_report21: *mut u8,
) -> i32 {
    std::panic::catch_unwind(AssertUnwindSafe(|| {
        write_report21(out_report21, build_set_uac_mode(uac_mode_0_or_1))
    }))
    .unwrap_or(-1)
}

#[no_mangle]
pub unsafe extern "C" fn hires_ja11_build_set_inline_mic(
    enabled_0_or_1: u8,
    out_report21: *mut u8,
) -> i32 {
    std::panic::catch_unwind(AssertUnwindSafe(|| {
        write_report21(out_report21, build_set_inline_mic(enabled_0_or_1))
    }))
    .unwrap_or(-1)
}

#[no_mangle]
pub unsafe extern "C" fn hires_ja11_parse_rx_report(
    in_report21: *const u8,
    io_status: *mut Ja11Status,
) -> i32 {
    std::panic::catch_unwind(AssertUnwindSafe(|| {
        if in_report21.is_null() || io_status.is_null() {
            return -1;
        }
        let report_ref: &[u8; REPORT_LEN] = &*(in_report21 as *const [u8; REPORT_LEN]);
        match parse_rx_report(report_ref, &mut *io_status) {
            Ok(cmd) => cmd as i32,
            Err(code) => code,
        }
    }))
    .unwrap_or(-1)
}


#[cfg(test)]
mod tests {
    use super::*;
    use std::ffi::CString;
    use std::io::Write;
    use std::time::Instant;

    fn flac_crc8(data: &[u8]) -> u8 {
        let mut crc: u8 = 0;
        for &b in data {
            crc ^= b;
            for _ in 0..8 {
                if (crc & 0x80) != 0 {
                    crc = (crc << 1) ^ 0x07;
                } else {
                    crc <<= 1;
                }
            }
        }
        crc
    }

    fn flac_crc16(data: &[u8]) -> u16 {
        let mut crc: u16 = 0;
        for &b in data {
            crc ^= (b as u16) << 8;
            for _ in 0..8 {
                if (crc & 0x8000) != 0 {
                    crc = (crc << 1) ^ 0x8005;
                } else {
                    crc <<= 1;
                }
            }
        }
        crc
    }

    /// Generates a 100% RFC-9639 compliant stereo FLAC stream (16-bit or 24-bit) with
    /// STREAMINFO, VORBIS_COMMENT, optional PICTURE cover art, and VERBATIM audio frames.
    fn build_valid_flac_bytes(
        sample_rate: u32,
        bit_depth: u32,
        frames_l: &[i32],
        frames_r: &[i32],
        title: &str,
        artist: &str,
        album: &str,
        cover_jpeg: Option<&[u8]>,
    ) -> Vec<u8> {
        assert_eq!(frames_l.len(), frames_r.len());
        let block_size = frames_l.len() as u16;
        assert!(block_size >= 16 && block_size <= 4096);

        let mut out = Vec::new();
        out.extend_from_slice(b"fLaC");

        // 1. STREAMINFO metadata block (type 0, length 34, not last)
        out.push(0x00);
        out.extend_from_slice(&[0x00, 0x00, 34]);
        out.extend_from_slice(&block_size.to_be_bytes()); // min block size
        out.extend_from_slice(&block_size.to_be_bytes()); // max block size
        out.extend_from_slice(&[0, 0, 0]); // min frame size (unknown)
        out.extend_from_slice(&[0, 0, 0]); // max frame size (unknown)

        // 20-bit sample_rate | 3-bit (channels-1) | 5-bit (bps-1) | 36-bit total_samples
        let sr = (sample_rate as u64) & 0xF_FFFF;
        let ch_m1: u64 = 1; // 2 channels
        let bps_m1: u64 = (bit_depth as u64 - 1) & 0x1F;
        let total = frames_l.len() as u64;
        let packed: u64 = (sr << 44) | (ch_m1 << 41) | (bps_m1 << 36) | (total & 0x0F_FFFF_FFFF);
        out.extend_from_slice(&packed.to_be_bytes());
        out.extend_from_slice(&[0u8; 16]); // MD5 = 0 (unset, valid per RFC 9639)

        // 2. VORBIS_COMMENT metadata block (type 4)
        let mut vc = Vec::new();
        let vendor = b"hires-audio-core";
        vc.extend_from_slice(&(vendor.len() as u32).to_le_bytes());
        vc.extend_from_slice(vendor);
        let tags = [
            format!("TITLE={title}"),
            format!("ARTIST={artist}"),
            format!("ALBUM={album}"),
        ];
        vc.extend_from_slice(&(tags.len() as u32).to_le_bytes());
        for t in &tags {
            let b = t.as_bytes();
            vc.extend_from_slice(&(b.len() as u32).to_le_bytes());
            vc.extend_from_slice(b);
        }
        let vc_last = if cover_jpeg.is_some() { 0x00 } else { 0x80 };
        out.push(vc_last | 4);
        let vc_len = vc.len() as u32;
        out.extend_from_slice(&[(vc_len >> 16) as u8, (vc_len >> 8) as u8, vc_len as u8]);
        out.extend_from_slice(&vc);

        // 3. Optional PICTURE metadata block (type 6, last)
        if let Some(img) = cover_jpeg {
            let mut pic = Vec::new();
            pic.extend_from_slice(&3u32.to_be_bytes()); // Front cover
            let mime = b"image/jpeg";
            pic.extend_from_slice(&(mime.len() as u32).to_be_bytes());
            pic.extend_from_slice(mime);
            pic.extend_from_slice(&0u32.to_be_bytes()); // description len
            pic.extend_from_slice(&100u32.to_be_bytes()); // width
            pic.extend_from_slice(&100u32.to_be_bytes()); // height
            pic.extend_from_slice(&24u32.to_be_bytes()); // depth
            pic.extend_from_slice(&0u32.to_be_bytes()); // indexed colors
            pic.extend_from_slice(&(img.len() as u32).to_be_bytes());
            pic.extend_from_slice(img);

            out.push(0x80 | 6);
            let p_len = pic.len() as u32;
            out.extend_from_slice(&[(p_len >> 16) as u8, (p_len >> 8) as u8, p_len as u8]);
            out.extend_from_slice(&pic);
        }

        // 4. Single audio frame (independent stereo, VERBATIM subframes)
        let mut frame = Vec::new();
        // Sync code (14 bits: 0x3FFE) + reserved 0 + blocking strategy 0 (fixed)
        frame.push(0xFF);
        frame.push(0xF8);
        // Block size code = 0b0111 (16-bit blocksize-1 at end of header), sample rate code = 0b0000 (from STREAMINFO)
        frame.push(0x70);
        // Channel assignment = 0b0001 (2 independent channels), sample size = 0b100 (16-bit) / 0b110 (24-bit), reserved 0
        let bps_code: u8 = if bit_depth == 16 { 0b100 } else { 0b110 };
        frame.push(0x10 | (bps_code << 1));
        // Frame number 0 (UTF-8 coded: 0x00)
        frame.push(0x00);
        // 16-bit (block_size - 1)
        frame.extend_from_slice(&(block_size - 1).to_be_bytes());
        let hcrc = flac_crc8(&frame);
        frame.push(hcrc);

        // Subframe L (VERBATIM = 0x02) + Subframe R (VERBATIM = 0x02)
        for ch_samples in [frames_l, frames_r] {
            frame.push(0x02);
            for &s in ch_samples {
                if bit_depth == 16 {
                    frame.extend_from_slice(&(s as i16).to_be_bytes());
                } else {
                    let be = s.to_be_bytes();
                    frame.extend_from_slice(&be[1..4]); // signed 24-bit big-endian
                }
            }
        }

        let fcrc = flac_crc16(&frame);
        frame.extend_from_slice(&fcrc.to_be_bytes());
        out.extend_from_slice(&frame);
        out
    }

    fn write_temp_file(name: &str, data: &[u8]) -> std::path::PathBuf {
        let mut p = std::env::temp_dir();
        p.push(format!("hires_test_{}_{}", std::process::id(), name));
        let mut f = std::fs::File::create(&p).expect("create temp file");
        f.write_all(data).expect("write temp file");
        p
    }

    #[test]
    fn test_strict_flac_magic_validation_rejects_non_flac() {
        let valid_16 = build_valid_flac_bytes(44100, 16, &[0; 32], &[0; 32], "T", "A", "Al", None);
        assert!(validate_flac_header_bytes(&valid_16));
        assert_eq!(unsafe { hires_flac_validate_header(valid_16.as_ptr(), valid_16.len()) }, 1);

        // Reject MP3 (ID3), WAV (RIFF), OGG (OggS), M4A/AAC (ftyp), WMA, and garbage
        let bad_samples: [&[u8]; 6] = [
            b"ID3\x03\x00\x00\x00\x00\x00\x20",
            b"RIFF\x24\x00\x00\x00WAVEfmt ",
            b"OggS\x00\x02\x00\x00\x00\x00\x00\x00",
            b"\x00\x00\x00\x20ftypM4A \x00\x00",
            b"\x30\x26\xB2\x75\x8E\x66\xCF\x11",
            b"fLaC\x01\x00\x00\x22", // invalid first block type (not STREAMINFO=0)
        ];
        for bad in bad_samples {
            assert!(!validate_flac_header_bytes(bad));
            assert_eq!(unsafe { hires_flac_validate_header(bad.as_ptr(), bad.len()) }, 0);
        }
    }

    #[test]
    fn test_16bit_and_24bit_flac_decode_metadata_cover_and_gapless() {
        let samples_l_16: Vec<i32> = (0..64).map(|i| (i as i32 - 32) * 512).collect();
        let samples_r_16: Vec<i32> = (0..64).map(|i| (32 - i as i32) * 512).collect();
        let dummy_jpg = [0xFFu8, 0xD8, 0xFF, 0xE0, 0x12, 0x34, 0xFF, 0xD9];

        let flac_a = build_valid_flac_bytes(
            96_000, 24,
            &(0..64).map(|i| (i as i32 - 32) * 4096).collect::<Vec<_>>(),
            &(0..64).map(|i| (32 - i as i32) * 4096).collect::<Vec<_>>(),
            "Midnight Hi-Res",
            "Pul Audio Lab",
            "Bit-Perfect Masters",
            Some(&dummy_jpg),
        );
        let flac_b = build_valid_flac_bytes(
            96_000, 24,
            &(0..64).map(|_| 123456).collect::<Vec<_>>(),
            &(0..64).map(|_| -123456).collect::<Vec<_>>(),
            "Gapless Track 2",
            "Pul Audio Lab",
            "Bit-Perfect Masters",
            None,
        );
        let flac_16 = build_valid_flac_bytes(
            44_100, 16,
            &samples_l_16,
            &samples_r_16,
            "Redbook CD",
            "Pul Audio Lab",
            "16-Bit Master",
            None,
        );

        let path_a = write_temp_file("track_a_24_96.flac", &flac_a);
        let path_b = write_temp_file("track_b_24_96.flac", &flac_b);
        let path_16 = write_temp_file("track_c_16_44.flac", &flac_16);

        let c_a = CString::new(path_a.to_str().unwrap()).unwrap();
        let c_b = CString::new(path_b.to_str().unwrap()).unwrap();
        let c_16 = CString::new(path_16.to_str().unwrap()).unwrap();

        // 1. Probe 24-bit/96kHz metadata + cover art
        let mut meta = HiresFlacMetadata::default();
        assert_eq!(unsafe { hires_flac_probe_path(c_a.as_ptr(), &mut meta) }, 0);
        assert_eq!(meta.valid_flac, 1);
        assert_eq!(meta.sample_rate, 96_000);
        assert_eq!(meta.bit_depth, 24);
        assert_eq!(meta.channels, 2);
        assert_eq!(meta.cover_art_size as usize, dummy_jpg.len());
        let title_str = unsafe { CStr::from_ptr(meta.title.as_ptr()) }.to_str().unwrap();
        assert_eq!(title_str, "Midnight Hi-Res");

        let mut cover_out = [0u8; 32];
        let cov_n = unsafe { hires_flac_extract_cover_path(c_a.as_ptr(), cover_out.as_mut_ptr(), 32) };
        assert_eq!(cov_n as usize, dummy_jpg.len());
        assert_eq!(&cover_out[..dummy_jpg.len()], &dummy_jpg);

        // 2. Probe 16-bit/44.1kHz metadata
        let mut meta16 = HiresFlacMetadata::default();
        assert_eq!(unsafe { hires_flac_probe_path(c_16.as_ptr(), &mut meta16) }, 0);
        assert_eq!(meta16.sample_rate, 44_100);
        assert_eq!(meta16.bit_depth, 16);

        // Verify claxon decodes the synthetic 24-bit frame cleanly directly first
        {
            let mut d = FlacStreamDecoder::open_path(&path_a).expect("open_path a");
            let s = d.next_interleaved_s32().expect("claxon decode frame a");
            assert_eq!(s.len(), 64 * 2);
        }

        // 3. Full engine bit-perfect 24-bit decode + same-format gapless handover!
        let eng = unsafe { hires_core_create(8192) };
        assert!(!eng.is_null());
        let mut fmt = HiresAudioFormat::default();
        assert_eq!(unsafe { hires_core_load_path(eng, c_a.as_ptr(), &mut fmt) }, 0);
        assert_eq!(fmt.sample_rate, 96_000);
        assert_eq!(fmt.bit_depth, 24);
        assert_eq!(unsafe { hires_core_queue_next_path(eng, c_b.as_ptr()) }, 0);
        unsafe { hires_core_play(eng) };

        // Wait briefly for decoder thread to fill both Track A and Track B gaplessly
        let start = Instant::now();
        let mut total_s32 = Vec::<i32>::new();
        let mut chunk = [0i32; 64]; // 32 stereo frames
        while total_s32.len() < 128 * 2 && start.elapsed() < Duration::from_secs(2) {
            let n = unsafe { hires_core_pop_pcm_s32(eng, chunk.as_mut_ptr(), 32, 2) } as usize;
            if n > 0 {
                total_s32.extend_from_slice(&chunk[..n * 2]);
            } else {
                thread::sleep(Duration::from_millis(2));
            }
        }
        assert_eq!(total_s32.len(), 128 * 2, "Expected 64 frames Track A + 64 frames Track B gaplessly");
        // Check bit-exact 24-bit<<8 values at Track A start and Track B start!
        assert_eq!(total_s32[0], (-32 * 4096i32) << 8);
        assert_eq!(total_s32[1], (32 * 4096i32) << 8);
        assert_eq!(total_s32[64 * 2], 123456i32 << 8);
        assert_eq!(total_s32[64 * 2 + 1], (-123456i32) << 8);

        let mut stats = HiresEngineStats::default();
        unsafe { hires_core_get_stats(eng, &mut stats) };
        assert!(stats.track_changed_seq >= 1, "Gapless track boundary must increment track_changed_seq");
        assert_eq!(stats.bit_perfect_active, 1);

        // 4. Verify 16-bit decode via pop_pcm_s16 bit-exact!
        assert_eq!(unsafe { hires_core_load_path(eng, c_16.as_ptr(), &mut fmt) }, 0);
        unsafe { hires_core_play(eng) };
        let mut out16 = [0i16; 128];
        let mut got16 = 0usize;
        let t16 = Instant::now();
        while got16 < 64 && t16.elapsed() < Duration::from_secs(2) {
            let n = unsafe { hires_core_pop_pcm_s16(eng, out16[got16 * 2..].as_mut_ptr(), (64 - got16) as u32, 2) } as usize;
            if n > 0 {
                got16 += n;
            } else {
                thread::sleep(Duration::from_millis(2));
            }
        }
        assert_eq!(got16, 64);
        assert_eq!(out16[0], (-32 * 512) as i16);
        assert_eq!(out16[1], (32 * 512) as i16);

        unsafe { hires_core_destroy(eng) };
        let _ = std::fs::remove_file(path_a);
        let _ = std::fs::remove_file(path_b);
        let _ = std::fs::remove_file(path_16);
    }

    #[test]
    fn test_ring_buffer_s24_packed_and_f32_integrity() {
        let (mut tx, mut rx) = create_pcm_ring(2048, 2);
        // 24-bit positive value 0x123456 shifted << 8 => 0x12345600
        let sample_l: i32 = 0x123456 << 8;
        let sample_r: i32 = (-0x010203i32) << 8;
        assert_eq!(tx.push_slice(&[sample_l, sample_r, sample_l, sample_r]), 4);

        let mut bytes = [0u8; 6]; // 1 stereo 24-bit packed frame
        assert_eq!(rx.pop_s24_packed(&mut bytes, 1, 2), 1);
        assert_eq!(&bytes[0..3], &[0x56, 0x34, 0x12]); // exact little-endian S24_3LE!

        let mut f32_out = [0.0f32; 2];
        assert_eq!(rx.pop_f32(&mut f32_out, 2), 1);
        assert!((f32_out[0] - (sample_l as f32 / 2147483648.0)).abs() < 1e-6);
    }

    #[test]
    fn test_auto_preamp_and_bit_perfect_bypass_dsp() {
        let bands = [
            PeqBand { band_index: 0, filter_type: 0, freq_hz: 60.0, gain_db: 4.5, q_factor: 1.0 },
            PeqBand { band_index: 1, filter_type: 2, freq_hz: 11000.0, gain_db: 2.0, q_factor: 0.7 },
        ];
        let preamp = compute_auto_preamp_db(&bands);
        assert!(preamp <= -4.9 && preamp >= -6.5, "Expected ~-5.0 dB headroom, got {preamp}");

        let mut dsp = DspChain::new();
        dsp.set_sample_rate(96_000);
        dsp.set_peq(true, preamp, &bands);
        dsp.set_bit_perfect(true);
        let mut samples = [0x11223300i32, -0x44556600i32];
        let orig = samples;
        dsp.process_interleaved_s32(&mut samples, 2);
        assert_eq!(samples, orig, "Bit-perfect bypass must not alter any bit");
    }

    #[test]
    fn test_ja11_hid_packets_crc8_maxim_and_roundtrip() {
        // 1. Volume 0x02 (value 48 / 60)
        let mut rep = [0u8; 21];
        assert_eq!(unsafe { hires_ja11_build_set_volume(48, rep.as_mut_ptr()) }, 0);
        assert_eq!(rep[0], 0x02);
        assert_eq!(rep[1], 0xAA);
        assert_eq!(rep[2], 0x0A);
        assert_eq!(rep[5], 0x02);
        assert_eq!(rep[6], 1);
        assert_eq!(rep[7], 48);
        assert_eq!(rep[8], ja11_hid::crc8_maxim(&rep[3..8]));
        assert_eq!(rep[9], 0xEE);

        // 2. Master Gain / Preamp 0x17 (-5.0 dB => i16 BE 0xFF 0xCE, verified on live JA11 v2.20!)
        assert_eq!(unsafe { hires_ja11_build_set_preamp(-5.0, rep.as_mut_ptr()) }, 0);
        assert_eq!(rep[5], 0x17);
        assert_eq!(rep[6], 2);
        assert_eq!(rep[7], 0xFF);
        assert_eq!(rep[8], 0xCE);
        assert_eq!(rep[9], ja11_hid::crc8_maxim(&rep[3..9]));
        assert_eq!(rep[10], 0xEE);

        // Parse simulated RX frame for Master Gain -5.0 dB
        let mut rx_gain = rep;
        rx_gain[1] = 0xBB;
        rx_gain[2] = 0x0B;
        let mut st = Ja11Status::default();
        assert_eq!(unsafe { hires_ja11_parse_rx_report(rx_gain.as_ptr(), &mut st) }, 0x17);
        assert!((st.preamp_db - (-5.0)).abs() < 0.01);

        // 3. PEQ Band 0x15 (Band 0: PK, 21 Hz, +3.3 dB, Q 0.50)
        let band = PeqBand { band_index: 0, filter_type: 0, freq_hz: 21.0, gain_db: 3.3, q_factor: 0.50 };
        assert_eq!(unsafe { hires_ja11_build_set_peq_band(&band, rep.as_mut_ptr()) }, 0);
        assert_eq!(rep[5], 0x15);
        assert_eq!(rep[6], 8);
        assert_eq!(&rep[7..15], &[0, 0x00, 33, 0x00, 21, 0x00, 50, 0]);
        assert_eq!(rep[15], ja11_hid::crc8_maxim(&rep[3..15]));
        assert_eq!(rep[16], 0xEE);

        // Round-trip RX for PEQ band
        let mut rx_band = rep;
        rx_band[1] = 0xBB;
        rx_band[2] = 0x0B;
        assert_eq!(unsafe { hires_ja11_parse_rx_report(rx_band.as_ptr(), &mut st) }, 0x15);
        assert!((st.bands[0].gain_db - 3.3).abs() < 0.05);
        assert!((st.bands[0].freq_hz - 21.0).abs() < 0.5);
        assert!((st.bands[0].q_factor - 0.50).abs() < 0.01);

        // 4. EQ Program 0x16, Save Flash 0x19, Reset EQ 0x1B, UAC Mode 0x20, Inline Mic 0x12
        assert_eq!(unsafe { hires_ja11_build_set_eq_program(3, rep.as_mut_ptr()) }, 0);
        assert_eq!(rep[5], 0x16);
        assert_eq!(rep[7], 3);
        assert_eq!(rep[9], 0xEE);

        assert_eq!(unsafe { hires_ja11_build_save_flash(rep.as_mut_ptr()) }, 0);
        assert_eq!(rep[5], 0x19);
        assert_eq!(rep[7], 0x03);
        assert_eq!(rep[9], 0xEE);

        assert_eq!(unsafe { hires_ja11_build_reset_eq(rep.as_mut_ptr()) }, 0);
        assert_eq!(rep[5], 0x1B);
        assert_eq!(rep[6], 0);
        assert_eq!(rep[8], 0xEE);

        assert_eq!(unsafe { hires_ja11_build_set_uac_mode(1, rep.as_mut_ptr()) }, 0);
        assert_eq!(rep[5], 0x20);
        assert_eq!(rep[7], 1);
        assert_eq!(rep[9], 0xEE);

        assert_eq!(unsafe { hires_ja11_build_set_inline_mic(1, rep.as_mut_ptr()) }, 0);
        assert_eq!(rep[5], 0x12);
        assert_eq!(rep[7], 1);
        assert_eq!(rep[9], 0xEE);

        // Corrupt CRC must be rejected
        rx_gain[9] ^= 0xFF;
        assert!(unsafe { hires_ja11_parse_rx_report(rx_gain.as_ptr(), &mut st) } < 0);
    }
}
