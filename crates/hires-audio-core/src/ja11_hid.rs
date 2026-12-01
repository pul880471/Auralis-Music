//! FiiO JadeAudio JA11 / JCally JM12 (VID 0x2972, PID 0x0102 / 0x0101) HID Protocol Module
//!
//! Wire format verified live against JA11 Firmware 2.20:
//! - 21-byte HID Report (Report ID = 0x02 at byte 0)
//! - GET : [0x02, 0xBB, 0x0B, 0x00, 0x00, cmd, len, payload..., crc8, 0xEE, 0x00...]
//! - SET : [0x02, 0xAA, 0x0A, 0x00, 0x00, cmd, len, payload..., crc8, 0xEE, 0x00...]
//! - RX  : [0x02, 0xBB, 0x0B, seqH, seqL, cmd, len, payload..., crc8, 0xEE, 0x00...]
//! - CRC : CRC-8/MAXIM (reflected polynomial 0x8C, init 0x00) over bytes [3 .. 7+len)

pub const FIIO_VID: u16 = 0x2972;
pub const JA11_PID_UAC2: u16 = 0x0102;
pub const JA11_PID_UAC1: u16 = 0x0101;
pub const REPORT_ID: u8 = 0x02;
pub const REPORT_LEN: usize = 21;

pub const CMD_VOLUME: u8 = 0x02;
pub const CMD_SAMPLE_RATE: u8 = 0x09;
pub const CMD_FW_VERSION: u8 = 0x0B;
pub const CMD_INLINE_MIC: u8 = 0x12;
pub const CMD_PEQ_BAND: u8 = 0x15;
pub const CMD_EQ_PROGRAM: u8 = 0x16;
pub const CMD_MASTER_GAIN: u8 = 0x17;
pub const CMD_SAVE_FLASH: u8 = 0x19;
pub const CMD_RESET_EQ: u8 = 0x1B;
pub const CMD_UAC_MODE: u8 = 0x20;

#[repr(C)]
#[derive(Debug, Clone, Copy, Default)]
pub struct PeqBand {
    pub band_index: u8,
    pub filter_type: u8, // 0=PK, 1=LSQ, 2=HSQ
    pub freq_hz: f32,
    pub gain_db: f32,
    pub q_factor: f32,
}

#[repr(C)]
#[derive(Debug, Clone, Copy)]
pub struct Ja11Status {
    pub fw_major: u8,
    pub fw_minor: u8,
    pub hw_volume: u8,
    pub eq_program: u8, // 0=Vocal, 1=Classic, 2=Bass, 3=User1, 4=Off
    pub uac_mode: u8,   // 0=UAC1, 1=UAC2
    pub sample_rate_code: u8,
    pub preamp_db: f32,
    pub bands: [PeqBand; 5],
    pub inline_mic: u8, // 0=Off, 1=On
}

impl Default for Ja11Status {
    fn default() -> Self {
        Self {
            fw_major: 0,
            fw_minor: 0,
            hw_volume: 60,
            eq_program: 4, // Bypass / Off
            uac_mode: 1,   // UAC 2.0
            sample_rate_code: 0,
            preamp_db: 0.0,
            bands: [
                PeqBand { band_index: 0, filter_type: 0, freq_hz: 60.0, gain_db: 0.0, q_factor: 1.0 },
                PeqBand { band_index: 1, filter_type: 0, freq_hz: 230.0, gain_db: 0.0, q_factor: 1.0 },
                PeqBand { band_index: 2, filter_type: 0, freq_hz: 910.0, gain_db: 0.0, q_factor: 1.0 },
                PeqBand { band_index: 3, filter_type: 0, freq_hz: 3600.0, gain_db: 0.0, q_factor: 1.0 },
                PeqBand { band_index: 4, filter_type: 2, freq_hz: 11000.0, gain_db: 0.0, q_factor: 0.7 },
            ],
            inline_mic: 0,
        }
    }
}

/// CRC-8/MAXIM (reflected polynomial 0x8C, initial value 0x00).
pub fn crc8_maxim(data: &[u8]) -> u8 {
    let mut crc: u8 = 0x00;
    for &b in data {
        crc ^= b;
        for _ in 0..8 {
            if (crc & 0x01) != 0 {
                crc = (crc >> 1) ^ 0x8C;
            } else {
                crc >>= 1;
            }
        }
    }
    crc
}

/// Builds a 21-byte Report ID 0x02 packet (GET if `is_set == false`, SET if `is_set == true`).
pub fn build_frame(is_set: bool, cmd: u8, payload: &[u8]) -> Result<[u8; REPORT_LEN], i32> {
    if payload.len() > 12 {
        return Err(-1);
    }
    let mut out = [0u8; REPORT_LEN];
    out[0] = REPORT_ID;
    if is_set {
        out[1] = 0xAA;
        out[2] = 0x0A;
    } else {
        out[1] = 0xBB;
        out[2] = 0x0B;
    }
    out[3] = 0x00;
    out[4] = 0x00;
    out[5] = cmd;
    out[6] = payload.len() as u8;
    let end = 7 + payload.len();
    out[7..end].copy_from_slice(payload);
    out[end] = crc8_maxim(&out[3..end]);
    out[end + 1] = 0xEE;
    Ok(out)
}

pub fn build_get_cmd(cmd: u8, payload: &[u8]) -> Result<[u8; REPORT_LEN], i32> {
    build_frame(false, cmd, payload)
}

pub fn build_set_volume(volume: u8) -> [u8; REPORT_LEN] {
    let clamped = volume.min(60);
    build_frame(true, CMD_VOLUME, &[clamped]).unwrap_or([0u8; REPORT_LEN])
}

pub fn build_set_eq_program(program: u8) -> [u8; REPORT_LEN] {
    let clamped = program.min(4);
    build_frame(true, CMD_EQ_PROGRAM, &[clamped]).unwrap_or([0u8; REPORT_LEN])
}

/// Encodes Master Gain / Auto Preamp as i16 Big-Endian * 10 (-12.0..+12.0 dB).
pub fn build_set_preamp(preamp_db: f32) -> [u8; REPORT_LEN] {
    let safe = if preamp_db.is_finite() { preamp_db } else { 0.0 };
    let clamped = safe.clamp(-12.0, 12.0);
    let raw = (clamped * 10.0).round() as i16;
    let be = raw.to_be_bytes();
    build_frame(true, CMD_MASTER_GAIN, &be).unwrap_or([0u8; REPORT_LEN])
}

/// Encodes a single 5-band PEQ filter into 8-byte wire payload.
pub fn build_set_peq_band(band: &PeqBand) -> [u8; REPORT_LEN] {
    let idx = band.band_index.min(4);
    let safe_gain = if band.gain_db.is_finite() { band.gain_db } else { 0.0 };
    let safe_freq = if band.freq_hz.is_finite() { band.freq_hz } else { 1000.0 };
    let safe_q = if band.q_factor.is_finite() { band.q_factor } else { 1.0 };

    let gain_raw = (safe_gain.clamp(-12.0, 12.0) * 10.0).round() as i16;
    let freq_raw = safe_freq.clamp(20.0, 20000.0).round() as u16;
    let q_raw = (safe_q.clamp(0.10, 10.00) * 100.0).round() as u16;
    let ftype = band.filter_type.min(2);

    let g = gain_raw.to_be_bytes();
    let f = freq_raw.to_be_bytes();
    let q = q_raw.to_be_bytes();
    let payload = [idx, g[0], g[1], f[0], f[1], q[0], q[1], ftype];
    build_frame(true, CMD_PEQ_BAND, &payload).unwrap_or([0u8; REPORT_LEN])
}

pub fn build_save_flash() -> [u8; REPORT_LEN] {
    build_frame(true, CMD_SAVE_FLASH, &[0x03]).unwrap_or([0u8; REPORT_LEN])
}

pub fn build_reset_eq() -> [u8; REPORT_LEN] {
    build_frame(true, CMD_RESET_EQ, &[]).unwrap_or([0u8; REPORT_LEN])
}

pub fn build_set_uac_mode(uac_mode: u8) -> [u8; REPORT_LEN] {
    let clamped = uac_mode.min(1);
    build_frame(true, CMD_UAC_MODE, &[clamped]).unwrap_or([0u8; REPORT_LEN])
}

pub fn build_set_inline_mic(enabled: u8) -> [u8; REPORT_LEN] {
    let val = if enabled != 0 { 1 } else { 0 };
    build_frame(true, CMD_INLINE_MIC, &[val]).unwrap_or([0u8; REPORT_LEN])
}

/// Parses an incoming 21-byte JA11 HID response report and updates `status`.
/// Returns `Ok(cmd)` on valid CRC-8/MAXIM + 0xEE footer, or `Err(code)`.
pub fn parse_rx_report(report: &[u8; REPORT_LEN], status: &mut Ja11Status) -> Result<u8, i32> {
    if report[0] != REPORT_ID {
        return Err(-10);
    }
    if report[1] != 0xBB || report[2] != 0x0B {
        return Err(-11);
    }
    let cmd = report[5];
    let len = report[6] as usize;
    if len > 12 || 7 + len + 1 >= REPORT_LEN {
        return Err(-12);
    }
    let end = 7 + len;
    let expected_crc = crc8_maxim(&report[3..end]);
    if report[end] != expected_crc {
        return Err(-13);
    }
    if report[end + 1] != 0xEE {
        return Err(-14);
    }

    let payload = &report[7..end];
    match cmd {
        CMD_VOLUME if !payload.is_empty() => {
            status.hw_volume = payload[0].min(60);
        }
        CMD_SAMPLE_RATE if !payload.is_empty() => {
            status.sample_rate_code = payload[0];
        }
        CMD_FW_VERSION if payload.len() >= 2 => {
            status.fw_major = payload[0];
            status.fw_minor = payload[1];
        }
        CMD_INLINE_MIC if !payload.is_empty() => {
            status.inline_mic = payload[0].min(1);
        }
        CMD_EQ_PROGRAM if !payload.is_empty() => {
            status.eq_program = payload[0].min(4);
        }
        CMD_MASTER_GAIN if payload.len() >= 2 => {
            let raw = i16::from_be_bytes([payload[0], payload[1]]);
            status.preamp_db = (raw as f32) / 10.0;
        }
        CMD_UAC_MODE if !payload.is_empty() => {
            status.uac_mode = payload[0].min(1);
        }
        CMD_PEQ_BAND if payload.len() >= 8 => {
            let idx = payload[0] as usize;
            if idx < 5 {
                let gain = i16::from_be_bytes([payload[1], payload[2]]) as f32 / 10.0;
                let freq = u16::from_be_bytes([payload[3], payload[4]]) as f32;
                let q = u16::from_be_bytes([payload[5], payload[6]]) as f32 / 100.0;
                let ftype = payload[7].min(2);
                status.bands[idx] = PeqBand {
                    band_index: idx as u8,
                    filter_type: ftype,
                    freq_hz: freq,
                    gain_db: gain,
                    q_factor: q,
                };
            }
        }
        _ => {}
    }

    Ok(cmd)
}
