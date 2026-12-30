//! Real-time zero-allocation audio DSP routines for Local AI voice engine.
//!
//! Includes PCM16 RMS metering, soft-clipping dynamic loudness gain (prevents harsh
//! digital clipping at 1.5x–2.5x boost), and canonical RIFF WAV packaging.

/// Compute normalized RMS amplitude in [0.0, 1.0] for little-endian signed 16-bit PCM bytes.
pub fn pcm16_rms(pcm: &[u8]) -> f32 {
    let samples = pcm.len() / 2;
    if samples == 0 {
        return 0.0;
    }
    let mut sum_sq: f64 = 0.0;
    for chunk in pcm.chunks_exact(2) {
        let s = i16::from_le_bytes([chunk[0], chunk[1]]) as f64;
        sum_sq += s * s;
    }
    let rms = (sum_sq / samples as f64).sqrt() / 32768.0;
    rms.clamp(0.0, 1.0) as f32
}

/// Apply smooth hyperbolic-tangent soft-clipping gain to little-endian PCM16 audio in-place.
/// Returns the post-gain normalized RMS amplitude.
pub fn apply_soft_gain_in_place(pcm: &mut [u8], gain: f32) -> f32 {
    let g = gain.clamp(0.25, 3.5);
    let samples = pcm.len() / 2;
    if samples == 0 {
        return 0.0;
    }
    let mut sum_sq: f64 = 0.0;
    for chunk in pcm.chunks_exact_mut(2) {
        let raw = i16::from_le_bytes([chunk[0], chunk[1]]) as f32 / 32768.0;
        let boosted = raw * g;
        // Soft limiter knee above 0.72 so loud peaks compress naturally instead of crackling
        let shaped = if boosted.abs() <= 0.72 {
            boosted
        } else {
            let sign = boosted.signum();
            let excess = boosted.abs() - 0.72;
            sign * (0.72 + 0.27 * (excess / 0.27).tanh())
        };
        let out_i16 = (shaped * 32767.0).round().clamp(-32768.0, 32767.0) as i16;
        let bytes = out_i16.to_le_bytes();
        chunk[0] = bytes[0];
        chunk[1] = bytes[1];
        let norm = out_i16 as f64 / 32768.0;
        sum_sq += norm * norm;
    }
    (sum_sq / samples as f64).sqrt().clamp(0.0, 1.0) as f32
}

/// Wrap raw little-endian 16-bit PCM bytes into a standard 44-byte RIFF/WAVE container.
pub fn wrap_pcm16_to_wav(pcm: &[u8], sample_rate: u32, channels: u16) -> Vec<u8> {
    let byte_rate = sample_rate.saturating_mul(channels as u32).saturating_mul(2);
    let block_align = channels.saturating_mul(2);
    let data_len = pcm.len() as u32;
    let riff_len = 36u32.saturating_add(data_len);

    let mut out = Vec::with_capacity(44 + pcm.len());
    out.extend_from_slice(b"RIFF");
    out.extend_from_slice(&riff_len.to_le_bytes());
    out.extend_from_slice(b"WAVE");
    out.extend_from_slice(b"fmt ");
    out.extend_from_slice(&16u32.to_le_bytes()); // PCM fmt chunk size
    out.extend_from_slice(&1u16.to_le_bytes()); // Linear PCM
    out.extend_from_slice(&channels.to_le_bytes());
    out.extend_from_slice(&sample_rate.to_le_bytes());
    out.extend_from_slice(&byte_rate.to_le_bytes());
    out.extend_from_slice(&block_align.to_le_bytes());
    out.extend_from_slice(&16u16.to_le_bytes()); // Bits per sample
    out.extend_from_slice(b"data");
    out.extend_from_slice(&data_len.to_le_bytes());
    out.extend_from_slice(pcm);
    out
}

/// Parse WAV container metadata (sample_rate, channels, pcm_offset, pcm_len).
pub fn parse_wav_header(wav: &[u8]) -> Option<(u32, u16, usize, usize)> {
    if wav.len() < 44 || &wav[0..4] != b"RIFF" || &wav[8..12] != b"WAVE" {
        return None;
    }
    let mut pos = 12usize;
    let mut sample_rate = 24000u32;
    let mut channels = 1u16;
    while pos + 8 <= wav.len() {
        let id = &wav[pos..pos + 4];
        let size = u32::from_le_bytes([wav[pos + 4], wav[pos + 5], wav[pos + 6], wav[pos + 7]]) as usize;
        pos += 8;
        if id == b"fmt " && pos + 16 <= wav.len() {
            channels = u16::from_le_bytes([wav[pos + 2], wav[pos + 3]]);
            sample_rate = u32::from_le_bytes([wav[pos + 4], wav[pos + 5], wav[pos + 6], wav[pos + 7]]);
        } else if id == b"data" {
            let avail = wav.len().saturating_sub(pos);
            let pcm_len = size.min(avail);
            return Some((sample_rate, channels, pos, pcm_len));
        }
        pos = pos.saturating_add(size);
        if size % 2 == 1 {
            pos = pos.saturating_add(1);
        }
    }
    None
}
