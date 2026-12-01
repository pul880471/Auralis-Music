//! Lock-Free SPSC Ring Buffer for Real-Time Hi-Res PCM Streaming (`rtrb`)
//!
//! Stores interleaved MSB-aligned `i32` PCM samples:
//! - 16-bit FLAC samples are shifted left by 16 bits (`sample << 16`)
//! - 24-bit FLAC samples are shifted left by 8 bits (`sample << 8`)
//!
//! On the real-time consumer thread (USB isochronous URB feeder or AAudio/Oboe callback),
//! popping directly converts to S32LE, packed S24_3LE (3 bytes/sample), S16LE, or F32
//! with ZERO heap allocations and ZERO mutex locking!

use std::sync::atomic::{AtomicU64, Ordering};
use rtrb::{Consumer, Producer, RingBuffer};

pub struct PcmRingProducer {
    tx: Producer<i32>,
}

pub struct PcmRingConsumer {
    rx: Consumer<i32>,
    capacity_samples: usize,
    underruns: AtomicU64,
}

pub fn create_pcm_ring(capacity_frames: usize, max_channels: usize) -> (PcmRingProducer, PcmRingConsumer) {
    let cap_samples = capacity_frames.max(2048) * max_channels.max(2);
    let (tx, rx) = RingBuffer::<i32>::new(cap_samples);
    (
        PcmRingProducer { tx },
        PcmRingConsumer {
            rx,
            capacity_samples: cap_samples,
            underruns: AtomicU64::new(0),
        },
    )
}

impl PcmRingProducer {
    #[inline]
    pub fn free_slots(&self) -> usize {
        self.tx.slots()
    }

    /// Pushes as many samples as fit without blocking; returns count written.
    pub fn push_slice(&mut self, data: &[i32]) -> usize {
        let avail = self.tx.slots();
        let to_write = data.len().min(avail);
        if to_write == 0 {
            return 0;
        }
        if let Ok(mut chunk) = self.tx.write_chunk_uninit(to_write) {
            let (first, second) = chunk.as_mut_slices();
            let n1 = first.len();
            for (dst, &src) in first.iter_mut().zip(data[..n1].iter()) {
                dst.write(src);
            }
            for (dst, &src) in second.iter_mut().zip(data[n1..to_write].iter()) {
                dst.write(src);
            }
            unsafe {
                chunk.commit_all();
            }
            to_write
        } else {
            0
        }
    }
}

impl PcmRingConsumer {
    #[inline]
    pub fn buffered_samples(&self) -> usize {
        self.rx.slots()
    }

    #[inline]
    pub fn capacity_samples(&self) -> usize {
        self.capacity_samples
    }

    #[inline]
    pub fn underrun_count(&self) -> u64 {
        self.underruns.load(Ordering::Relaxed)
    }

    #[inline]
    pub fn reset_underruns(&self) {
        self.underruns.store(0, Ordering::Relaxed);
    }

    /// Discards all currently queued samples (used on seek/stop).
    pub fn drain_all(&mut self) {
        let n = self.rx.slots();
        if n > 0 {
            if let Ok(chunk) = self.rx.read_chunk(n) {
                chunk.commit_all();
            }
        }
    }

    /// Pops interleaved S32LE frames (MSB-aligned). Zero-fills tail on underrun.
    pub fn pop_s32(&mut self, out: &mut [i32], channels: usize) -> usize {
        let ch = channels.max(1);
        let want = (out.len() / ch) * ch;
        let avail = self.rx.slots();
        let to_read = (avail.min(want) / ch) * ch;
        if to_read > 0 {
            if let Ok(chunk) = self.rx.read_chunk(to_read) {
                let (s1, s2) = chunk.as_slices();
                out[..s1.len()].copy_from_slice(s1);
                out[s1.len()..to_read].copy_from_slice(s2);
                chunk.commit_all();
            }
        }
        if to_read < out.len() {
            out[to_read..].fill(0);
        }
        if to_read < want {
            self.underruns.fetch_add(1, Ordering::Relaxed);
        }
        to_read / ch
    }

    /// Pops packed 24-bit little-endian (S24_3LE, 3 bytes per sample) bit-perfect frames for USB UAC DACs.
    pub fn pop_s24_packed(&mut self, out_bytes: &mut [u8], frames: usize, channels: usize) -> usize {
        let ch = channels.max(1);
        let Some(want_samples) = frames.checked_mul(ch) else {
            return 0;
        };
        let Some(req_bytes) = want_samples.checked_mul(3) else {
            return 0;
        };
        if out_bytes.len() < req_bytes {
            return 0;
        }
        let avail = self.rx.slots();
        let to_read = (avail.min(want_samples) / ch) * ch;
        let mut byte_pos = 0usize;

        if to_read > 0 {
            if let Ok(chunk) = self.rx.read_chunk(to_read) {
                let (s1, s2) = chunk.as_slices();
                for &sample in s1.iter().chain(s2.iter()) {
                    // Upper 24 bits of MSB-aligned S32LE = exact original 24-bit signed sample!
                    let le = sample.to_le_bytes();
                    out_bytes[byte_pos] = le[1];
                    out_bytes[byte_pos + 1] = le[2];
                    out_bytes[byte_pos + 2] = le[3];
                    byte_pos += 3;
                }
                chunk.commit_all();
            }
        }
        if to_read < want_samples {
            out_bytes[byte_pos..req_bytes].fill(0);
            self.underruns.fetch_add(1, Ordering::Relaxed);
        }
        to_read / ch
    }

    /// Pops 16-bit little-endian (S16LE) bit-perfect frames for 16-bit USB UAC modes.
    pub fn pop_s16(&mut self, out: &mut [i16], channels: usize) -> usize {
        let ch = channels.max(1);
        let want = (out.len() / ch) * ch;
        let avail = self.rx.slots();
        let to_read = (avail.min(want) / ch) * ch;
        let mut idx = 0usize;
        if to_read > 0 {
            if let Ok(chunk) = self.rx.read_chunk(to_read) {
                let (s1, s2) = chunk.as_slices();
                for &sample in s1.iter().chain(s2.iter()) {
                    out[idx] = (sample >> 16) as i16;
                    idx += 1;
                }
                chunk.commit_all();
            }
        }
        if idx < out.len() {
            out[idx..].fill(0);
        }
        if to_read < want {
            self.underruns.fetch_add(1, Ordering::Relaxed);
        }
        to_read / ch
    }

    /// Pops normalized float32 (-1.0..+1.0) frames for Google Oboe / AAudio fallback.
    pub fn pop_f32(&mut self, out: &mut [f32], channels: usize) -> usize {
        const INV_I32: f32 = 1.0 / 2147483648.0;
        let ch = channels.max(1);
        let want = (out.len() / ch) * ch;
        let avail = self.rx.slots();
        let to_read = (avail.min(want) / ch) * ch;
        let mut idx = 0usize;
        if to_read > 0 {
            if let Ok(chunk) = self.rx.read_chunk(to_read) {
                let (s1, s2) = chunk.as_slices();
                for &sample in s1.iter().chain(s2.iter()) {
                    out[idx] = (sample as f32) * INV_I32;
                    idx += 1;
                }
                chunk.commit_all();
            }
        }
        if idx < out.len() {
            out[idx..].fill(0.0);
        }
        if to_read < want {
            self.underruns.fetch_add(1, Ordering::Relaxed);
        }
        to_read / ch
    }
}
