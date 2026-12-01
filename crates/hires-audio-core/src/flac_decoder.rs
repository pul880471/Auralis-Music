//! Strict FLAC-Only Validator, Metadata/Cover Art Extractor, and 16/24-bit Streaming Decoder
//!
//! Enforces strict FLAC-only playback:
//! 1. Verifies the 4-byte `fLaC` magic header (`0x66, 0x4C, 0x61, 0x43`) + valid STREAMINFO block.
//! 2. Rejects MP3 (ID3 / sync), M4A/AAC, OGG, Opus, WAV (RIFF), WMA, or any non-FLAC container.
//! 3. Decodes native 16-bit and 24-bit PCM samples via `claxon` without resampling.
//! 4. Supports both local filesystem paths AND detached Android SAF file descriptors (`#[cfg(unix)]`).

use std::fs::File;
use std::io::{BufReader, Read, Seek, SeekFrom};
use std::path::Path;
use claxon::FlacReader;
use thiserror::Error;

pub const FLAC_MAGIC: [u8; 4] = [b'f', b'L', b'a', b'C'];

#[derive(Debug, Error)]
pub enum FlacError {
    #[error("not a valid FLAC stream (missing fLaC magic marker)")]
    NotFlac,
    #[error("unsupported FLAC bit depth {0} (supported: 16 or 24 bit)")]
    UnsupportedBitDepth(u32),
    #[error("unsupported FLAC channel count {0}")]
    UnsupportedChannels(u32),
    #[error("invalid FLAC sample rate {0}")]
    InvalidSampleRate(u32),
    #[error("I/O error: {0}")]
    Io(#[from] std::io::Error),
    #[error("FLAC decode error: {0}")]
    Decode(#[from] claxon::Error),
}

#[derive(Debug, Clone)]
pub struct FlacTrackInfo {
    pub sample_rate: u32,
    pub channels: u32,
    pub bit_depth: u32,
    pub total_samples: u64,
    pub duration_ms: u32,
    pub bitrate_kbps: u32,
    pub title: String,
    pub artist: String,
    pub album: String,
    pub cover_art_size: u32,
}

/// Fast header check: verifies exact 4-byte `fLaC` stream marker and STREAMINFO block type (0).
pub fn validate_flac_header_bytes(bytes: &[u8]) -> bool {
    if bytes.len() < 8 {
        return false;
    }
    if bytes[0..4] != FLAC_MAGIC {
        return false;
    }
    // First metadata block after "fLaC" MUST be STREAMINFO (type == 0, length == 34 bytes)
    let block_type = bytes[4] & 0x7F;
    let block_len = ((bytes[5] as u32) << 16) | ((bytes[6] as u32) << 8) | (bytes[7] as u32);
    block_type == 0 && block_len == 34
}

/// Scans the raw FLAC metadata block chain for an embedded PICTURE block (type 6) and returns
/// its compressed image payload (JPEG/PNG). Rewinds the reader back to byte 0 before returning.
pub fn extract_embedded_cover_art<R: Read + Seek>(reader: &mut R) -> Result<Option<Vec<u8>>, FlacError> {
    reader.seek(SeekFrom::Start(0))?;
    let mut magic = [0u8; 4];
    if reader.read_exact(&mut magic).is_err() || magic != FLAC_MAGIC {
        let _ = reader.seek(SeekFrom::Start(0));
        return Err(FlacError::NotFlac);
    }

    let mut found: Option<Vec<u8>> = None;
    loop {
        let mut hdr = [0u8; 4];
        if reader.read_exact(&mut hdr).is_err() {
            break;
        }
        let is_last = (hdr[0] & 0x80) != 0;
        let block_type = hdr[0] & 0x7F;
        let block_len = ((hdr[1] as usize) << 16) | ((hdr[2] as usize) << 8) | (hdr[3] as usize);

        // Cap picture scan at 12 MB for mobile RAM safety
        if block_type == 6 && block_len > 32 && block_len <= 12 * 1024 * 1024 && found.is_none() {
            let mut block = vec![0u8; block_len];
            if reader.read_exact(&mut block).is_ok() {
                if let Some(img) = parse_flac_picture_block(&block) {
                    found = Some(img);
                }
            } else {
                break;
            }
        } else {
            if reader.seek(SeekFrom::Current(block_len as i64)).is_err() {
                break;
            }
        }
        if is_last {
            break;
        }
    }

    let _ = reader.seek(SeekFrom::Start(0));
    Ok(found)
}

fn parse_flac_picture_block(block: &[u8]) -> Option<Vec<u8>> {
    // FLAC PICTURE block layout (RFC 9639 §8.8):
    // u32 picture_type, u32 mime_len, [mime], u32 desc_len, [desc], u32 w, h, depth, colors, u32 data_len, [data]
    let mut off = 0usize;
    let read_u32 = |buf: &[u8], pos: &mut usize| -> Option<u32> {
        if *pos + 4 > buf.len() {
            return None;
        }
        let v = u32::from_be_bytes([buf[*pos], buf[*pos + 1], buf[*pos + 2], buf[*pos + 3]]);
        *pos += 4;
        Some(v)
    };
    let _pic_type = read_u32(block, &mut off)?;
    let mime_len = read_u32(block, &mut off)? as usize;
    off = off.checked_add(mime_len)?;
    let desc_len = read_u32(block, &mut off)? as usize;
    off = off.checked_add(desc_len)?;
    off = off.checked_add(16)?; // width, height, depth, indexed colors
    let data_len = read_u32(block, &mut off)? as usize;
    let end = off.checked_add(data_len)?;
    if end > block.len() || data_len == 0 {
        return None;
    }
    Some(block[off..end].to_vec())
}

/// Validates and probes metadata from any `Read + Seek` source.
pub fn probe_flac_reader<R: Read + Seek>(mut reader: R, file_size_bytes: u64) -> Result<FlacTrackInfo, FlacError> {
    reader.seek(SeekFrom::Start(0))?;
    let mut hdr = [0u8; 8];
    reader.read_exact(&mut hdr).map_err(|_| FlacError::NotFlac)?;
    if !validate_flac_header_bytes(&hdr) {
        return Err(FlacError::NotFlac);
    }

    let cover_art_size = extract_embedded_cover_art(&mut reader)
        .ok()
        .flatten()
        .map(|v| v.len() as u32)
        .unwrap_or(0);

    reader.seek(SeekFrom::Start(0))?;
    let flac = FlacReader::new(BufReader::new(reader))?;
    let info = flac.streaminfo();
    if info.sample_rate == 0 {
        return Err(FlacError::InvalidSampleRate(info.sample_rate));
    }
    if info.bits_per_sample != 16 && info.bits_per_sample != 24 {
        return Err(FlacError::UnsupportedBitDepth(info.bits_per_sample));
    }
    if info.channels == 0 || info.channels > 2 {
        return Err(FlacError::UnsupportedChannels(info.channels));
    }

    let total_samples = info.samples.unwrap_or(0);
    let duration_ms = if info.sample_rate > 0 {
        ((total_samples as u128 * 1000) / (info.sample_rate as u128)) as u32
    } else {
        0
    };
    let bitrate_kbps = if duration_ms > 0 && file_size_bytes > 0 {
        ((file_size_bytes as u128 * 8) / (duration_ms as u128)) as u32
    } else {
        (info.sample_rate * info.channels * info.bits_per_sample) / 1000
    };

    let title = flac.get_tag("TITLE").next().unwrap_or("").trim().to_string();
    let artist = flac.get_tag("ARTIST").next().unwrap_or("").trim().to_string();
    let album = flac.get_tag("ALBUM").next().unwrap_or("").trim().to_string();

    Ok(FlacTrackInfo {
        sample_rate: info.sample_rate,
        channels: info.channels,
        bit_depth: info.bits_per_sample,
        total_samples,
        duration_ms,
        bitrate_kbps,
        title,
        artist,
        album,
        cover_art_size,
    })
}

pub fn probe_flac_path(path: &Path) -> Result<FlacTrackInfo, FlacError> {
    let f = File::open(path)?;
    let size = f.metadata().map(|m| m.len()).unwrap_or(0);
    probe_flac_reader(f, size)
}

pub fn extract_cover_path(path: &Path) -> Result<Option<Vec<u8>>, FlacError> {
    let mut f = File::open(path)?;
    extract_embedded_cover_art(&mut f)
}

#[cfg(unix)]
fn dup_borrowed_fd(raw_fd: i32) -> Result<File, FlacError> {
    use std::os::fd::BorrowedFd;
    if raw_fd < 0 {
        return Err(FlacError::Io(std::io::Error::new(
            std::io::ErrorKind::InvalidInput,
            "negative file descriptor",
        )));
    }
    // SAFETY: Caller guarantees raw_fd is a valid open FD for the duration of this call.
    // try_clone_to_owned() duplicates via fcntl(F_DUPFD_CLOEXEC), so dropping the returned
    // File closes only the duplicate and leaves the caller's FD open.
    let borrowed = unsafe { BorrowedFd::borrow_raw(raw_fd) };
    let owned = borrowed.try_clone_to_owned()?;
    Ok(File::from(owned))
}

/// Probes FLAC metadata from a borrowed Unix FD without taking ownership or closing caller's FD.
pub unsafe fn probe_flac_fd(fd: i32, file_size_bytes: u64) -> Result<FlacTrackInfo, FlacError> {
    #[cfg(unix)]
    {
        let f = dup_borrowed_fd(fd)?;
        let size = if file_size_bytes > 0 {
            file_size_bytes
        } else {
            f.metadata().map(|m| m.len()).unwrap_or(0)
        };
        probe_flac_reader(f, size)
    }
    #[cfg(not(unix))]
    {
        let _ = (fd, file_size_bytes);
        Err(FlacError::Io(std::io::Error::new(
            std::io::ErrorKind::Unsupported,
            "FD probing requires Unix",
        )))
    }
}

/// Extracts embedded PICTURE cover art from a borrowed Unix FD without closing caller's FD.
pub unsafe fn extract_cover_fd(fd: i32) -> Result<Option<Vec<u8>>, FlacError> {
    #[cfg(unix)]
    {
        let mut f = dup_borrowed_fd(fd)?;
        extract_embedded_cover_art(&mut f)
    }
    #[cfg(not(unix))]
    {
        let _ = fd;
        Err(FlacError::Io(std::io::Error::new(
            std::io::ErrorKind::Unsupported,
            "FD cover extraction requires Unix",
        )))
    }
}

/// Active FLAC frame decoder wrapping `claxon::FlacReader<BufReader<File>>`.
pub struct FlacStreamDecoder {
    file: File,
    reader: Option<FlacReader<BufReader<File>>>,
    pub info: FlacTrackInfo,
    decoded_samples: u64,
    scratch_block_buf: Vec<i32>,
    pending_interleaved: Vec<i32>,
    pending_offset: usize,
    eof: bool,
}

impl FlacStreamDecoder {
    pub fn open_file(mut file: File, file_size_bytes: u64) -> Result<Self, FlacError> {
        file.seek(SeekFrom::Start(0))?;
        let mut hdr = [0u8; 8];
        file.read_exact(&mut hdr).map_err(|_| FlacError::NotFlac)?;
        if !validate_flac_header_bytes(&hdr) {
            return Err(FlacError::NotFlac);
        }
        let size = if file_size_bytes > 0 {
            file_size_bytes
        } else {
            file.metadata().map(|m| m.len()).unwrap_or(0)
        };
        let cover_art_size = extract_embedded_cover_art(&mut file)
            .ok()
            .flatten()
            .map(|v| v.len() as u32)
            .unwrap_or(0);

        file.seek(SeekFrom::Start(0))?;
        let reader_file = file.try_clone()?;
        let reader = FlacReader::new(BufReader::with_capacity(64 * 1024, reader_file))?;
        let si = reader.streaminfo();
        if si.sample_rate == 0 {
            return Err(FlacError::InvalidSampleRate(si.sample_rate));
        }
        if si.bits_per_sample != 16 && si.bits_per_sample != 24 {
            return Err(FlacError::UnsupportedBitDepth(si.bits_per_sample));
        }
        if si.channels == 0 || si.channels > 2 {
            return Err(FlacError::UnsupportedChannels(si.channels));
        }

        let total_samples = si.samples.unwrap_or(0);
        let duration_ms = ((total_samples as u128 * 1000) / (si.sample_rate as u128)) as u32;
        let bitrate_kbps = if duration_ms > 0 && size > 0 {
            ((size as u128 * 8) / (duration_ms as u128)) as u32
        } else {
            (si.sample_rate * si.channels * si.bits_per_sample) / 1000
        };
        let info = FlacTrackInfo {
            sample_rate: si.sample_rate,
            channels: si.channels,
            bit_depth: si.bits_per_sample,
            total_samples,
            duration_ms,
            bitrate_kbps,
            title: reader.get_tag("TITLE").next().unwrap_or("").trim().to_string(),
            artist: reader.get_tag("ARTIST").next().unwrap_or("").trim().to_string(),
            album: reader.get_tag("ALBUM").next().unwrap_or("").trim().to_string(),
            cover_art_size,
        };

        Ok(Self {
            file,
            reader: Some(reader),
            info,
            decoded_samples: 0,
            scratch_block_buf: Vec::with_capacity(16384),
            pending_interleaved: Vec::with_capacity(16384),
            pending_offset: 0,
            eof: false,
        })
    }

    pub fn open_path(path: &Path) -> Result<Self, FlacError> {
        let file = File::open(path)?;
        let size = file.metadata().map(|m| m.len()).unwrap_or(0);
        Self::open_file(file, size)
    }

    pub unsafe fn open_detached_fd(fd: i32, file_size_bytes: u64) -> Result<Self, FlacError> {
        #[cfg(unix)]
        {
            use std::os::unix::io::FromRawFd;
            if fd < 0 {
                return Err(FlacError::Io(std::io::Error::new(
                    std::io::ErrorKind::InvalidInput,
                    "negative file descriptor",
                )));
            }
            let file = File::from_raw_fd(fd);
            Self::open_file(file, file_size_bytes)
        }
        #[cfg(not(unix))]
        {
            let _ = (fd, file_size_bytes);
            Err(FlacError::Io(std::io::Error::new(
                std::io::ErrorKind::Unsupported,
                "Detached FD loading requires Unix",
            )))
        }
    }

    pub fn is_eof(&self) -> bool {
        self.eof && self.pending_offset >= self.pending_interleaved.len()
    }

    #[inline]
    pub fn decoded_frames(&self) -> u64 {
        self.decoded_samples / (self.info.channels.max(1) as u64)
    }

    pub fn position_ms(&self) -> u64 {
        if self.info.sample_rate == 0 {
            return 0;
        }
        (self.decoded_frames() as u128 * 1000 / self.info.sample_rate as u128) as u64
    }

    /// Reads the next chunk of interleaved MSB-aligned S32LE samples (exact 16-bit<<16 or 24-bit<<8).
    /// Returns `Ok(slice)` (empty slice indicates EOF).
    pub fn next_interleaved_s32(&mut self) -> Result<&[i32], FlacError> {
        if self.pending_offset < self.pending_interleaved.len() {
            return Ok(&self.pending_interleaved[self.pending_offset..]);
        }
        if self.eof {
            return Ok(&[]);
        }

        self.pending_interleaved.clear();
        self.pending_offset = 0;

        let Some(reader) = self.reader.as_mut() else {
            self.eof = true;
            return Ok(&[]);
        };

        let buf = std::mem::take(&mut self.scratch_block_buf);
        let mut blocks = reader.blocks();
        match blocks.read_next_or_eof(buf) {
            Ok(Some(block)) => {
                if block.channels() != self.info.channels {
                    self.eof = true;
                    self.reader.take();
                    return Err(FlacError::UnsupportedChannels(block.channels()));
                }
                let n_frames = block.duration() as usize;
                let ch = self.info.channels as usize;
                let shift: u32 = 32 - self.info.bit_depth; // 16 for 16-bit, 8 for 24-bit
                if ch == 1 {
                    let c0 = block.channel(0);
                    let count = n_frames.min(c0.len());
                    self.pending_interleaved.reserve(count);
                    for &s in &c0[..count] {
                        self.pending_interleaved.push(s.wrapping_shl(shift));
                    }
                } else {
                    let c0 = block.channel(0);
                    let c1 = block.channel(1);
                    let count = n_frames.min(c0.len()).min(c1.len());
                    self.pending_interleaved.reserve(count * 2);
                    for i in 0..count {
                        self.pending_interleaved.push(c0[i].wrapping_shl(shift));
                        self.pending_interleaved.push(c1[i].wrapping_shl(shift));
                    }
                }
                self.scratch_block_buf = block.into_buffer();
                Ok(&self.pending_interleaved[..])
            }
            Ok(None) => {
                self.eof = true;
                Ok(&[])
            }
            Err(e) => {
                self.eof = true;
                self.reader.take();
                Err(FlacError::Decode(e))
            }
        }
    }

    pub fn consume_interleaved(&mut self, samples_consumed: usize) {
        let remaining = self.pending_interleaved.len().saturating_sub(self.pending_offset);
        let actual = samples_consumed.min(remaining);
        self.pending_offset += actual;
        self.decoded_samples += actual as u64;
    }

    /// Rewinds and seeks cleanly to target millisecond by skipping FLAC frames without audio output.
    pub fn seek_ms(&mut self, target_ms: u64) -> Result<(), FlacError> {
        let target_frame = if self.info.sample_rate > 0 {
            ((target_ms as u128 * self.info.sample_rate as u128) / 1000) as u64
        } else {
            0
        };

        // Drop old reader first, reset state to safe EOF before fallible I/O, then rewind & rebuild.
        self.reader.take();
        self.pending_interleaved.clear();
        self.pending_offset = 0;
        self.decoded_samples = 0;
        self.eof = true;

        self.file.seek(SeekFrom::Start(0))?;
        let cloned = self.file.try_clone()?;
        let new_reader = FlacReader::new(BufReader::with_capacity(64 * 1024, cloned))?;
        self.reader = Some(new_reader);
        self.eof = false;

        if target_frame == 0 {
            return Ok(());
        }

        // Skip blocks rapidly until reaching target_frame
        while self.decoded_frames() < target_frame {
            let Some(reader) = self.reader.as_mut() else {
                self.eof = true;
                return Err(FlacError::NotFlac);
            };
            let buf = std::mem::take(&mut self.scratch_block_buf);
            let mut blocks = reader.blocks();
            match blocks.read_next_or_eof(buf) {
                Ok(Some(block)) => {
                    if block.channels() != self.info.channels {
                        self.eof = true;
                        self.reader.take();
                        return Err(FlacError::UnsupportedChannels(block.channels()));
                    }
                    let cur_frames = self.decoded_frames();
                    let dur = block.duration() as u64;
                    let ch = self.info.channels as usize;
                    if cur_frames + dur > target_frame {
                        // Decode partial remainder of this block for sample-accurate seek!
                        let skip = (target_frame - cur_frames) as usize;
                        let n_frames = block.duration() as usize;
                        let shift = 32 - self.info.bit_depth;
                        self.pending_interleaved.clear();
                        if ch == 1 {
                            let c0 = block.channel(0);
                            let end = n_frames.min(c0.len());
                            if skip < end {
                                self.pending_interleaved.reserve(end - skip);
                                for &s in &c0[skip..end] {
                                    self.pending_interleaved.push(s.wrapping_shl(shift));
                                }
                            }
                        } else {
                            let c0 = block.channel(0);
                            let c1 = block.channel(1);
                            let end = n_frames.min(c0.len()).min(c1.len());
                            if skip < end {
                                self.pending_interleaved.reserve((end - skip) * 2);
                                for i in skip..end {
                                    self.pending_interleaved.push(c0[i].wrapping_shl(shift));
                                    self.pending_interleaved.push(c1[i].wrapping_shl(shift));
                                }
                            }
                        }
                        self.decoded_samples = target_frame * (ch as u64);
                        self.scratch_block_buf = block.into_buffer();
                        break;
                    } else {
                        self.decoded_samples += dur * (ch as u64);
                        self.scratch_block_buf = block.into_buffer();
                    }
                }
                Ok(None) => {
                    self.eof = true;
                    break;
                }
                Err(e) => {
                    self.eof = true;
                    self.reader.take();
                    return Err(FlacError::Decode(e));
                }
            }
        }
        Ok(())
    }
}
