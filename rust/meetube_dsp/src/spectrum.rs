use std::f64::consts::PI;
use std::sync::atomic::{AtomicBool, Ordering};

pub const SPECTRUM_BANDS: usize = 10;

static GLOBAL_SPECTRUM_ACTIVE: AtomicBool = AtomicBool::new(true);

#[inline]
pub fn set_global_spectrum_active(active: bool) {
    GLOBAL_SPECTRUM_ACTIVE.store(active, Ordering::Relaxed);
}

#[inline]
pub fn is_global_spectrum_active() -> bool {
    GLOBAL_SPECTRUM_ACTIVE.load(Ordering::Relaxed)
}

/// Zero-allocation 10-band 64-bit log-spaced bandpass spectrum analyzer (60 Hz .. 10 kHz).
pub struct SpectrumAnalyzer {
    sample_rate: i32,
    active: bool,
    b0: [f64; SPECTRUM_BANDS],
    a1: [f64; SPECTRUM_BANDS],
    a2: [f64; SPECTRUM_BANDS],
    // Per band state: [x1, x2, y1, y2]
    state: [[f64; 4]; SPECTRUM_BANDS],
    bands: [f32; SPECTRUM_BANDS],
    pub(crate) bytes_scratch: Vec<u8>,
}

impl SpectrumAnalyzer {
    pub fn new(sample_rate: i32) -> Self {
        let mut s = Self {
            sample_rate: 0,
            active: true,
            b0: [0.0; SPECTRUM_BANDS],
            a1: [0.0; SPECTRUM_BANDS],
            a2: [0.0; SPECTRUM_BANDS],
            state: [[0.0; 4]; SPECTRUM_BANDS],
            bands: [0.0; SPECTRUM_BANDS],
            bytes_scratch: Vec::new(),
        };
        s.configure(sample_rate);
        s
    }

    pub fn configure(&mut self, sample_rate: i32) {
        let rate = sample_rate.max(8_000);
        if self.sample_rate == rate {
            return;
        }
        self.sample_rate = rate;
        let rate_f = rate as f64;
        for b in 0..SPECTRUM_BANDS {
            let f = 60.0 * (10_000.0 / 60.0f64).powf(b as f64 / (SPECTRUM_BANDS - 1) as f64);
            let clamped_f = f.min(rate_f * 0.45);
            let w = 2.0 * PI * clamped_f / rate_f;
            let alpha = w.sin() / (2.0 * 1.4);
            let a0 = 1.0 + alpha;
            self.b0[b] = alpha / a0;
            self.a1[b] = (-2.0 * w.cos()) / a0;
            self.a2[b] = (1.0 - alpha) / a0;
        }
        self.reset();
    }

    pub fn reset(&mut self) {
        self.state = [[0.0; 4]; SPECTRUM_BANDS];
        self.bands = [0.0; SPECTRUM_BANDS];
    }

    pub fn set_active(&mut self, active: bool) {
        self.active = active;
        if !active {
            self.reset();
        }
    }

    #[inline]
    pub fn is_active(&self) -> bool {
        self.active && is_global_spectrum_active()
    }

    #[inline]
    pub fn bands(&self) -> [f32; SPECTRUM_BANDS] {
        self.bands
    }

    /// Processes a block of stereo 64-bit frames directly inside the RT audio engine with zero heap
    /// allocations and strict idle-DSP gating.
    pub fn push_stereo_f64_block(&mut self, frames: &[[f64; 2]]) {
        if frames.is_empty() {
            return;
        }
        if !self.is_active() {
            self.reset();
            return;
        }
        let mut sum = [0.0f64; SPECTRUM_BANDS];
        for s in frames {
            self.push_frame_sum(0.5 * (s[0] + s[1]), &mut sum);
        }
        let inv_frames = 1.0 / (frames.len() as f64);
        for b in 0..SPECTRUM_BANDS {
            self.bands[b] = (sum[b] * inv_frames).sqrt() as f32;
        }
    }

    #[inline]
    fn push_frame_sum(&mut self, mix: f64, sum: &mut [f64; SPECTRUM_BANDS]) {
        for b in 0..SPECTRUM_BANDS {
            let s = &mut self.state[b];
            // b1 = 0, b2 = -b0 for RBJ constant 0-dB-peak bandpass.
            let y = self.b0[b] * (mix - s[1]) - self.a1[b] * s[2] - self.a2[b] * s[3];
            s[1] = s[0];
            s[0] = mix;
            s[3] = s[2];
            s[2] = y;
            sum[b] += y * y;
        }
    }

    /// Processes interleaved `f32` PCM samples and writes the 10 band RMS magnitudes into `out`.
    /// Returns `false` and clears `out` with zero DSP work when idle-gated off.
    pub fn process_f32_samples(
        &mut self,
        interleaved: &[f32],
        channels: usize,
        out: &mut [f32; SPECTRUM_BANDS],
    ) -> bool {
        if !self.is_active() {
            self.reset();
            *out = [0.0; SPECTRUM_BANDS];
            return false;
        }
        let ch = channels.max(1);
        let frames = interleaved.len() / ch;
        if frames == 0 {
            *out = self.bands;
            return true;
        }
        let inv_ch = 1.0 / (ch as f64);
        let mut sum = [0.0f64; SPECTRUM_BANDS];
        for frame in interleaved.chunks_exact(ch) {
            let mut mix = 0.0f64;
            for &sample in frame {
                mix += sample as f64;
            }
            self.push_frame_sum(mix * inv_ch, &mut sum);
        }
        let inv_frames = 1.0 / (frames as f64);
        for b in 0..SPECTRUM_BANDS {
            self.bands[b] = (sum[b] * inv_frames).sqrt() as f32;
        }
        *out = self.bands;
        true
    }

    /// Processes raw interleaved little-endian `f32` PCM bytes into `out`.
    pub fn process_f32_bytes(
        &mut self,
        bytes: &[u8],
        channels: usize,
        out: &mut [f32; SPECTRUM_BANDS],
    ) -> bool {
        if !self.is_active() {
            self.reset();
            *out = [0.0; SPECTRUM_BANDS];
            return false;
        }
        let ch = channels.max(1);
        let frame_bytes = ch * 4;
        let frames = bytes.len() / frame_bytes;
        if frames == 0 {
            *out = self.bands;
            return true;
        }
        let inv_ch = 1.0 / (ch as f64);
        let mut sum = [0.0f64; SPECTRUM_BANDS];
        for frame in bytes.chunks_exact(frame_bytes) {
            let mut mix = 0.0f64;
            for c in 0..ch {
                let i = c * 4;
                let s = f32::from_le_bytes([frame[i], frame[i + 1], frame[i + 2], frame[i + 3]]);
                mix += s as f64;
            }
            self.push_frame_sum(mix * inv_ch, &mut sum);
        }
        let inv_frames = 1.0 / (frames as f64);
        for b in 0..SPECTRUM_BANDS {
            self.bands[b] = (sum[b] * inv_frames).sqrt() as f32;
        }
        *out = self.bands;
        true
    }

    /// Processes raw interleaved little-endian `i16` PCM bytes into `out`.
    pub fn process_i16_bytes(
        &mut self,
        bytes: &[u8],
        channels: usize,
        out: &mut [f32; SPECTRUM_BANDS],
    ) -> bool {
        if !self.is_active() {
            self.reset();
            *out = [0.0; SPECTRUM_BANDS];
            return false;
        }
        let ch = channels.max(1);
        let frame_bytes = ch * 2;
        let frames = bytes.len() / frame_bytes;
        if frames == 0 {
            *out = self.bands;
            return true;
        }
        let scale = 1.0 / (32768.0 * ch as f64);
        let mut sum = [0.0f64; SPECTRUM_BANDS];
        for frame in bytes.chunks_exact(frame_bytes) {
            let mut mix = 0i32;
            for c in 0..ch {
                let i = c * 2;
                mix += i16::from_le_bytes([frame[i], frame[i + 1]]) as i32;
            }
            self.push_frame_sum((mix as f64) * scale, &mut sum);
        }
        let inv_frames = 1.0 / (frames as f64);
        for b in 0..SPECTRUM_BANDS {
            self.bands[b] = (sum[b] * inv_frames).sqrt() as f32;
        }
        *out = self.bands;
        true
    }
}
