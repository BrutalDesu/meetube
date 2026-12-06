use std::sync::Arc;

use rustfft::num_complex::Complex64;
use rustfft::{Fft, FftPlanner};

const PART_SIZE: usize = 512;
const FFT_SIZE: usize = PART_SIZE * 2;
const MAX_PARTITIONS: usize = 64; // Up to ~680 ms IR @ 48 kHz cleanly in real time

/// Partitioned Uniform Overlap-Save FFT Impulse Response (`.wav`) Convolver.
/// Real-time callback does zero heap allocations using pre-allocated frequency delay lines.
pub struct IrConvolver {
    enabled: bool,
    wet_mix: f64,
    fft_fwd: Arc<dyn Fft<f64>>,
    fft_inv: Arc<dyn Fft<f64>>,
    // Partitioned IR spectra for [L, R]
    ir_parts: [Vec<[Complex64; FFT_SIZE]>; 2],
    // Frequency-domain history (FDL) circular index
    fdl: [Vec<[Complex64; FFT_SIZE]>; 2],
    fdl_head: usize,
    // Time-domain overlap input ring [old PART_SIZE | new PART_SIZE]
    in_buf: [[f64; FFT_SIZE]; 2],
    out_buf: [[f64; PART_SIZE]; 2],
    pos_in_block: usize,
    fft_scratch: Vec<Complex64>,
    accum: [Complex64; FFT_SIZE],
    dry_delay: [[f64; PART_SIZE]; 2],
}

impl IrConvolver {
    pub fn new() -> Self {
        let mut planner = FftPlanner::<f64>::new();
        let fft_fwd = planner.plan_fft_forward(FFT_SIZE);
        let fft_inv = planner.plan_fft_inverse(FFT_SIZE);
        let scratch_len = fft_fwd.get_inplace_scratch_len().max(fft_inv.get_inplace_scratch_len());
        Self {
            enabled: false,
            wet_mix: 1.0,
            fft_fwd,
            fft_inv,
            ir_parts: [Vec::new(), Vec::new()],
            fdl: [Vec::new(), Vec::new()],
            fdl_head: 0,
            in_buf: [[0.0; FFT_SIZE]; 2],
            out_buf: [[0.0; PART_SIZE]; 2],
            pos_in_block: 0,
            fft_scratch: vec![Complex64::new(0.0, 0.0); scratch_len.max(FFT_SIZE)],
            accum: [Complex64::new(0.0, 0.0); FFT_SIZE],
            dry_delay: [[0.0; PART_SIZE]; 2],
        }
    }

    pub fn set_enabled(&mut self, enabled: bool) {
        self.enabled = enabled && !self.ir_parts[0].is_empty();
    }

    pub fn is_active(&self) -> bool {
        self.enabled && !self.ir_parts[0].is_empty()
    }

    pub fn set_wet_mix(&mut self, wet: f64) {
        self.wet_mix = wet.clamp(0.0, 1.0);
    }

    pub fn wet_mix(&self) -> f64 {
        self.wet_mix
    }

    pub fn clear_ir(&mut self) {
        self.enabled = false;
        self.ir_parts[0].clear();
        self.ir_parts[1].clear();
        self.fdl[0].clear();
        self.fdl[1].clear();
        self.reset();
    }

    pub fn reset(&mut self) {
        self.in_buf = [[0.0; FFT_SIZE]; 2];
        self.out_buf = [[0.0; PART_SIZE]; 2];
        self.dry_delay = [[0.0; PART_SIZE]; 2];
        self.pos_in_block = 0;
        self.fdl_head = 0;
        for ch in 0..2 {
            for blk in &mut self.fdl[ch] {
                blk.fill(Complex64::new(0.0, 0.0));
            }
        }
    }

    /// Loads interleaved or dual-channel IR impulse samples (`ir_l`, `ir_r`) into uniform partitions.
    pub fn load_impulse_channels(&mut self, ir_l: &[f64], ir_r: &[f64]) {
        self.clear_ir();
        let len = ir_l.len().min(PART_SIZE * MAX_PARTITIONS);
        if len == 0 {
            return;
        }
        let num_parts = (len + PART_SIZE - 1) / PART_SIZE;
        let inv_n = 1.0 / (FFT_SIZE as f64);

        for (ch_idx, ir) in [ir_l, ir_r].iter().enumerate() {
            let mut parts = Vec::with_capacity(num_parts);
            let mut fdl = Vec::with_capacity(num_parts);
            for p in 0..num_parts {
                let start = p * PART_SIZE;
                let end = (start + PART_SIZE).min(ir.len());
                let mut spec = [Complex64::new(0.0, 0.0); FFT_SIZE];
                for i in start..end {
                    spec[i - start] = Complex64::new(ir[i], 0.0);
                }
                self.fft_fwd.process_with_scratch(&mut spec, &mut self.fft_scratch);
                for c in &mut spec {
                    *c *= inv_n;
                }
                parts.push(spec);
                fdl.push([Complex64::new(0.0, 0.0); FFT_SIZE]);
            }
            self.ir_parts[ch_idx] = parts;
            self.fdl[ch_idx] = fdl;
        }
        self.enabled = true;
    }

    /// Loads a raw `.wav` file byte slice (mono or stereo PCM 16/24/32 or IEEE float32) via Symphonia
    /// and initializes partitioned FFT spectra cleanly.
    pub fn load_wav_bytes(&mut self, bytes: &[u8]) -> bool {
        let Some((_info, stereo)) = crate::symphonia_decoder::decode_bytes_sync(bytes, "wav") else {
            return false;
        };
        if stereo.len() < 2 {
            return false;
        }
        let frames = stereo.len() / 2;
        let mut l = Vec::with_capacity(frames);
        let mut r = Vec::with_capacity(frames);
        for i in 0..frames {
            l.push(stereo[i * 2] as f64);
            r.push(stereo[i * 2 + 1] as f64);
        }
        self.load_impulse_channels(&l, &r);
        self.is_active()
    }

    #[inline]
    pub fn process_sample(&mut self, l_in: f64, r_in: f64) -> [f64; 2] {
        if !self.is_active() {
            return [l_in, r_in];
        }

        let p = self.pos_in_block;
        // Shift input into second half of overlap-save buffer
        self.in_buf[0][PART_SIZE + p] = l_in;
        self.in_buf[1][PART_SIZE + p] = r_in;

        let wet_l = self.out_buf[0][p];
        let wet_r = self.out_buf[1][p];

        // in_buf[ch][p] holds the exact PART_SIZE-delayed input matching overlap-save block latency.
        let dry_l = self.in_buf[0][p];
        let dry_r = self.in_buf[1][p];

        let out_l = dry_l * (1.0 - self.wet_mix) + wet_l * self.wet_mix;
        let out_r = dry_r * (1.0 - self.wet_mix) + wet_r * self.wet_mix;

        self.pos_in_block += 1;
        if self.pos_in_block >= PART_SIZE {
            self.convolve_block();
            self.pos_in_block = 0;
        }
        [out_l, out_r]
    }

    fn convolve_block(&mut self) {
        let num_parts = self.ir_parts[0].len();
        if num_parts == 0 {
            return;
        }
        let head = (self.fdl_head + num_parts - 1) % num_parts;
        self.fdl_head = head;

        for ch in 0..2 {
            // Prepare FFT of [prev PART_SIZE | cur PART_SIZE] -> fdl[ch][head]
            for i in 0..FFT_SIZE {
                self.fdl[ch][head][i] = Complex64::new(self.in_buf[ch][i], 0.0);
            }
            self.fft_fwd
                .process_with_scratch(&mut self.fdl[ch][head], &mut self.fft_scratch);

            // Slide input window left by PART_SIZE
            self.in_buf[ch].copy_within(PART_SIZE..FFT_SIZE, 0);

            // Accumulate complex products across all partitions
            self.accum.fill(Complex64::new(0.0, 0.0));
            for p_idx in 0..num_parts {
                let fdl_idx = (head + p_idx) % num_parts;
                let x = &self.fdl[ch][fdl_idx];
                let h = &self.ir_parts[ch][p_idx];
                for k in 0..FFT_SIZE {
                    self.accum[k] += x[k] * h[k];
                }
            }
            self.fft_inv
                .process_with_scratch(&mut self.accum, &mut self.fft_scratch);

            // Discard first PART_SIZE alias samples (overlap-save), emit valid PART_SIZE output
            for i in 0..PART_SIZE {
                self.out_buf[ch][i] = self.accum[PART_SIZE + i].re;
            }
        }
    }
}
