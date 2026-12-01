//! Bit-Perfect Bypass & Local 5-Band Biquad PEQ DSP + Auto-Preamp Headroom Calculator
//!
//! When `bit_perfect_bypass == true`, audio samples pass through UNMODIFIED at full native
//! 16-bit or 24-bit integer precision (no float rounding, no dithering, no gain scaling).
//! When local PEQ or software volume is active (e.g. Bluetooth / AAudio mode or user-enabled DSP),
//! double-precision (f64) Direct Form II Transposed biquad filters process samples cleanly.

use std::f64::consts::PI;
use crate::ja11_hid::PeqBand;

#[derive(Debug, Clone, Copy, Default)]
struct BiquadCoeffs {
    b0: f64,
    b1: f64,
    b2: f64,
    a1: f64,
    a2: f64,
}

impl BiquadCoeffs {
    fn unity() -> Self {
        Self { b0: 1.0, b1: 0.0, b2: 0.0, a1: 0.0, a2: 0.0 }
    }

    /// RBJ Audio EQ Cookbook coefficients for Peaking (0), Low-Shelf (1), High-Shelf (2).
    fn from_band(band: &PeqBand, sample_rate: f64) -> Self {
        if !band.freq_hz.is_finite()
            || !band.gain_db.is_finite()
            || !band.q_factor.is_finite()
            || !sample_rate.is_finite()
            || band.gain_db.abs() < 0.01
            || sample_rate < 8000.0
        {
            return Self::unity();
        }
        let f0 = (band.freq_hz as f64).clamp(20.0, sample_rate * 0.45);
        let q = (band.q_factor as f64).clamp(0.10, 10.0);
        let gain_db = (band.gain_db as f64).clamp(-12.0, 12.0);

        let a = 10.0_f64.powf(gain_db / 40.0);
        let w0 = 2.0 * PI * f0 / sample_rate;
        let cos_w0 = w0.cos();
        let sin_w0 = w0.sin();
        let alpha = sin_w0 / (2.0 * q);

        let (b0, b1, b2, a0, a1, a2) = match band.filter_type {
            1 => {
                // Low-Shelf
                let two_sqrt_a_alpha = 2.0 * a.sqrt() * alpha;
                (
                    a * ((a + 1.0) - (a - 1.0) * cos_w0 + two_sqrt_a_alpha),
                    2.0 * a * ((a - 1.0) - (a + 1.0) * cos_w0),
                    a * ((a + 1.0) - (a - 1.0) * cos_w0 - two_sqrt_a_alpha),
                    (a + 1.0) + (a - 1.0) * cos_w0 + two_sqrt_a_alpha,
                    -2.0 * ((a - 1.0) + (a + 1.0) * cos_w0),
                    (a + 1.0) + (a - 1.0) * cos_w0 - two_sqrt_a_alpha,
                )
            }
            2 => {
                // High-Shelf
                let two_sqrt_a_alpha = 2.0 * a.sqrt() * alpha;
                (
                    a * ((a + 1.0) + (a - 1.0) * cos_w0 + two_sqrt_a_alpha),
                    -2.0 * a * ((a - 1.0) + (a + 1.0) * cos_w0),
                    a * ((a + 1.0) + (a - 1.0) * cos_w0 - two_sqrt_a_alpha),
                    (a + 1.0) - (a - 1.0) * cos_w0 + two_sqrt_a_alpha,
                    2.0 * ((a - 1.0) - (a + 1.0) * cos_w0),
                    (a + 1.0) - (a - 1.0) * cos_w0 - two_sqrt_a_alpha,
                )
            }
            _ => {
                // Peaking EQ
                (
                    1.0 + alpha * a,
                    -2.0 * cos_w0,
                    1.0 - alpha * a,
                    1.0 + alpha / a,
                    -2.0 * cos_w0,
                    1.0 - alpha / a,
                )
            }
        };

        if a0.abs() < 1e-12 {
            return Self::unity();
        }
        Self {
            b0: b0 / a0,
            b1: b1 / a0,
            b2: b2 / a0,
            a1: a1 / a0,
            a2: a2 / a0,
        }
    }
}

#[derive(Debug, Clone, Copy, Default)]
struct BiquadState {
    z1: f64,
    z2: f64,
}

impl BiquadState {
    #[inline]
    fn process(&mut self, x: f64, c: &BiquadCoeffs) -> f64 {
        let y = c.b0 * x + self.z1;
        self.z1 = c.b1 * x - c.a1 * y + self.z2;
        self.z2 = c.b2 * x - c.a2 * y;
        y
    }

    fn reset(&mut self) {
        self.z1 = 0.0;
        self.z2 = 0.0;
    }
}

/// Computes recommended Auto Preamp attenuation in dB to prevent digital inter-sample clipping.
/// Evaluates the combined peak positive gain of all active PEQ bands plus a 0.5 dB headroom margin.
pub fn compute_auto_preamp_db(bands: &[PeqBand]) -> f32 {
    if bands.is_empty() {
        return 0.0;
    }
    let mut max_boost: f64 = 0.0;
    // Sweep logarithmically across audible frequencies (20 Hz .. 20 kHz) at 64 points
    // using analytical biquad magnitude response at 96 kHz reference so overlapping shelves/peaks
    // are accurately summed!
    let fs = 96_000.0_f64;
    let coeffs: Vec<BiquadCoeffs> = bands.iter().map(|b| BiquadCoeffs::from_band(b, fs)).collect();
    for i in 0..64 {
        let frac = (i as f64) / 63.0;
        let f = 20.0 * (1000.0_f64).powf(frac);
        let w = 2.0 * PI * f / fs;
        let cos_w = w.cos();
        let cos_2w = (2.0 * w).cos();
        let mut total_db = 0.0;
        for c in &coeffs {
            let num = c.b0 * c.b0 + c.b1 * c.b1 + c.b2 * c.b2
                + 2.0 * (c.b0 * c.b1 + c.b1 * c.b2) * cos_w
                + 2.0 * c.b0 * c.b2 * cos_2w;
            let den = 1.0 + c.a1 * c.a1 + c.a2 * c.a2
                + 2.0 * (c.a1 + c.a1 * c.a2) * cos_w
                + 2.0 * c.a2 * cos_2w;
            if num > 1e-18 && den > 1e-18 {
                total_db += 10.0 * (num / den).log10();
            }
        }
        if total_db > max_boost {
            max_boost = total_db;
        }
    }
    if !max_boost.is_finite() || max_boost <= 0.05 {
        0.0
    } else {
        let preamp = -(max_boost + 0.5);
        (preamp as f32).clamp(-12.0, 0.0)
    }
}

pub struct DspChain {
    bit_perfect_bypass: bool,
    sw_volume_linear: f64,
    peq_enabled: bool,
    preamp_linear: f64,
    sample_rate: f64,
    bands: [PeqBand; 5],
    band_count: usize,
    coeffs: [BiquadCoeffs; 5],
    state_l: [BiquadState; 5],
    state_r: [BiquadState; 5],
}

impl Default for DspChain {
    fn default() -> Self {
        Self::new()
    }
}

impl DspChain {
    pub fn new() -> Self {
        Self {
            bit_perfect_bypass: true,
            sw_volume_linear: 1.0,
            peq_enabled: false,
            preamp_linear: 1.0,
            sample_rate: 48_000.0,
            bands: [PeqBand::default(); 5],
            band_count: 0,
            coeffs: [BiquadCoeffs::unity(); 5],
            state_l: [BiquadState::default(); 5],
            state_r: [BiquadState::default(); 5],
        }
    }

    pub fn set_bit_perfect(&mut self, bypass: bool) {
        self.bit_perfect_bypass = bypass;
    }

    pub fn is_bit_perfect_active(&self) -> bool {
        self.bit_perfect_bypass
            || (!self.peq_enabled && (self.sw_volume_linear - 1.0).abs() < 1e-6)
    }

    pub fn set_sw_volume(&mut self, linear_gain: f32) {
        if linear_gain.is_finite() {
            self.sw_volume_linear = (linear_gain as f64).clamp(0.0, 1.0);
        }
    }

    pub fn set_sample_rate(&mut self, sr: u32) {
        let new_sr = sr.max(8000) as f64;
        if (new_sr - self.sample_rate).abs() > 0.5 {
            self.sample_rate = new_sr;
            self.recompute_coeffs();
            self.reset_states();
        }
    }

    pub fn set_peq(&mut self, enabled: bool, preamp_db: f32, bands: &[PeqBand]) {
        self.peq_enabled = enabled;
        let safe_preamp = if preamp_db.is_finite() {
            preamp_db.clamp(-12.0, 12.0)
        } else {
            0.0
        };
        self.preamp_linear = 10.0_f64.powf((safe_preamp as f64) / 20.0);
        let n = bands.len().min(5);
        self.band_count = n;
        for i in 0..n {
            self.bands[i] = bands[i];
        }
        for i in n..5 {
            self.state_l[i].reset();
            self.state_r[i].reset();
        }
        self.recompute_coeffs();
    }

    pub fn reset_states(&mut self) {
        for s in &mut self.state_l {
            s.reset();
        }
        for s in &mut self.state_r {
            s.reset();
        }
    }

    fn recompute_coeffs(&mut self) {
        for i in 0..5 {
            if i < self.band_count {
                self.coeffs[i] = BiquadCoeffs::from_band(&self.bands[i], self.sample_rate);
            } else {
                self.coeffs[i] = BiquadCoeffs::unity();
            }
        }
    }

    /// Processes interleaved MSB-aligned S32LE stereo samples in-place.
    /// Completely NO-OP when bit-perfect bypass is enabled!
    #[inline]
    pub fn process_interleaved_s32(&mut self, samples: &mut [i32], channels: usize) {
        if self.is_bit_perfect_active() || channels == 0 {
            return;
        }
        const SCALE_TO_F64: f64 = 1.0 / 2147483648.0;
        const SCALE_TO_I32: f64 = 2147483647.0;
        let total_gain = self.sw_volume_linear * if self.peq_enabled { self.preamp_linear } else { 1.0 };

        if channels == 1 {
            for s in samples.iter_mut() {
                let mut x = (*s as f64) * SCALE_TO_F64 * total_gain;
                if self.peq_enabled {
                    for b in 0..self.band_count {
                        x = self.state_l[b].process(x, &self.coeffs[b]);
                    }
                }
                *s = (x.clamp(-1.0, 1.0) * SCALE_TO_I32).round() as i32;
            }
        } else {
            for frame in samples.chunks_exact_mut(channels) {
                let mut l = (frame[0] as f64) * SCALE_TO_F64 * total_gain;
                let mut r = (frame[1] as f64) * SCALE_TO_F64 * total_gain;
                if self.peq_enabled {
                    for b in 0..self.band_count {
                        l = self.state_l[b].process(l, &self.coeffs[b]);
                        r = self.state_r[b].process(r, &self.coeffs[b]);
                    }
                }
                frame[0] = (l.clamp(-1.0, 1.0) * SCALE_TO_I32).round() as i32;
                frame[1] = (r.clamp(-1.0, 1.0) * SCALE_TO_I32).round() as i32;
            }
        }
    }
}


/// High-precision 4-point Catmull-Rom / Hermite cubic resampler for user-selected fixed output sample rates.
/// Completely bypassed (zero overhead, bit-exact) whenever `target_sr == 0 || target_sr == source_sr`!
pub struct CubicResampler {
    source_sr: u32,
    target_sr: u32,
    channels: usize,
    phase: f64,
    // 4-frame history ring for cubic interpolation (channels <= 2)
    hist_l: [f64; 4],
    hist_r: [f64; 4],
    primed: bool,
}

impl CubicResampler {
    pub fn new() -> Self {
        Self {
            source_sr: 48_000,
            target_sr: 48_000,
            channels: 2,
            phase: 0.0,
            hist_l: [0.0; 4],
            hist_r: [0.0; 4],
            primed: false,
        }
    }

    pub fn configure(&mut self, source_sr: u32, target_sr: u32, channels: usize) {
        let eff_target = if target_sr == 0 { source_sr } else { target_sr };
        if self.source_sr != source_sr || self.target_sr != eff_target || self.channels != channels {
            self.source_sr = source_sr.max(8000);
            self.target_sr = eff_target.max(8000);
            self.channels = channels.clamp(1, 2);
            self.reset();
        }
    }

    pub fn reset(&mut self) {
        self.phase = 0.0;
        self.hist_l = [0.0; 4];
        self.hist_r = [0.0; 4];
        self.primed = false;
    }

    #[inline]
    pub fn is_active(&self) -> bool {
        self.target_sr != self.source_sr
    }

    #[inline]
    fn hermite(y0: f64, y1: f64, y2: f64, y3: f64, t: f64) -> f64 {
        let c0 = y1;
        let c1 = 0.5 * (y2 - y0);
        let c2 = y0 - 2.5 * y1 + 2.0 * y2 - 0.5 * y3;
        let c3 = 0.5 * (y3 - y0) + 1.5 * (y1 - y2);
        ((c3 * t + c2) * t + c1) * t + c0
    }

    /// Resamples interleaved MSB-aligned S32LE input frames into `out` up to `max_out_frames`.
    /// Returns `(input_frames_consumed, output_frames_written)`.
    pub fn process_interleaved_s32(
        &mut self,
        input: &[i32],
        out: &mut Vec<i32>,
        max_out_frames: usize,
    ) -> (usize, usize) {
        out.clear();
        let ch = self.channels;
        let in_frames = input.len() / ch;
        if in_frames == 0 || max_out_frames == 0 {
            return (0, 0);
        }

        let step = (self.source_sr as f64) / (self.target_sr as f64);
        let mut in_idx = 0usize;

        if !self.primed {
            let l0 = input[0] as f64;
            let r0 = if ch > 1 { input[1] as f64 } else { l0 };
            self.hist_l = [l0; 4];
            self.hist_r = [r0; 4];
            self.primed = true;
            in_idx = 1;
        }

        let mut written_frames = 0usize;
        while written_frames < max_out_frames {
            while self.phase >= 1.0 {
                if in_idx >= in_frames {
                    return (in_idx, written_frames);
                }
                let l = input[in_idx * ch] as f64;
                let r = if ch > 1 { input[in_idx * ch + 1] as f64 } else { l };
                self.hist_l[0] = self.hist_l[1];
                self.hist_l[1] = self.hist_l[2];
                self.hist_l[2] = self.hist_l[3];
                self.hist_l[3] = l;
                self.hist_r[0] = self.hist_r[1];
                self.hist_r[1] = self.hist_r[2];
                self.hist_r[2] = self.hist_r[3];
                self.hist_r[3] = r;
                self.phase -= 1.0;
                in_idx += 1;
            }
            let t = self.phase;
            let ol = Self::hermite(self.hist_l[0], self.hist_l[1], self.hist_l[2], self.hist_l[3], t)
                .clamp(-2147483648.0, 2147483647.0) as i32;
            out.push(ol);
            if ch > 1 {
                let or = Self::hermite(self.hist_r[0], self.hist_r[1], self.hist_r[2], self.hist_r[3], t)
                    .clamp(-2147483648.0, 2147483647.0) as i32;
                out.push(or);
            }
            written_frames += 1;
            self.phase += step;
        }
        (in_idx, written_frames)
    }
}
