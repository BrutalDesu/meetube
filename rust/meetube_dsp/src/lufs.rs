use std::f64::consts::PI;

#[derive(Clone, Copy, Default)]
struct Biquad2 {
    b0: f64,
    b1: f64,
    b2: f64,
    a1: f64,
    a2: f64,
    z1: f64,
    z2: f64,
}

impl Biquad2 {
    fn reset(&mut self) {
        self.z1 = 0.0;
        self.z2 = 0.0;
    }

    #[inline]
    fn process(&mut self, x: f64) -> f64 {
        let y = self.b0 * x + self.z1;
        let z1 = self.b1 * x - self.a1 * y + self.z2;
        let z2 = self.b2 * x - self.a2 * y;
        self.z1 = if z1.abs() < 1e-24 { 0.0 } else { z1 };
        self.z2 = if z2.abs() < 1e-24 { 0.0 } else { z2 };
        y
    }
}

/// Real-time ITU-R BS.1770 K-weighted LUFS + True-Peak loudness normalizer.
/// Keeps loudness consistent between hot YouTube mixes (~ -9 LUFS) and dynamic Hi-Res FLAC
/// masters (~ -18 LUFS) without clipping transients prior to the final soft limiter.
pub struct LufsNormalizer {
    sample_rate: i32,
    enabled: bool,
    target_lufs: f64,
    max_boost_db: f64,
    pre: [Biquad2; 2],
    rlb: [Biquad2; 2],
    mean_square: f64,
    tau_energy: f64,
    tau_gain_up: f64,
    tau_gain_down: f64,
    current_gain: f64,
    prev_sample: [f64; 2],
    cached_wanted_linear: f64,
    cached_peak_env: f64,
    control_countdown: u32,
    tau_peak_rel: f64,
}

impl LufsNormalizer {
    pub fn new(sample_rate: i32) -> Self {
        let mut s = Self {
            sample_rate: 0,
            enabled: false,
            target_lufs: -14.0,
            max_boost_db: 9.0,
            pre: [Biquad2::default(); 2],
            rlb: [Biquad2::default(); 2],
            mean_square: 0.0,
            tau_energy: 0.0,
            tau_gain_up: 0.0,
            tau_gain_down: 0.0,
            current_gain: 1.0,
            prev_sample: [0.0; 2],
            cached_wanted_linear: 1.0,
            cached_peak_env: 0.0,
            control_countdown: 0,
            tau_peak_rel: 0.0,
        };
        s.configure(sample_rate);
        s
    }

    pub fn set_enabled(&mut self, enabled: bool) {
        if self.enabled == enabled {
            return;
        }
        self.enabled = enabled;
        if !enabled {
            self.current_gain = 1.0;
        }
    }

    pub fn is_enabled(&self) -> bool {
        self.enabled
    }

    pub fn set_target_lufs(&mut self, target_lufs: f64) {
        self.target_lufs = target_lufs.clamp(-24.0, -6.0);
    }

    pub fn reset(&mut self) {
        for c in 0..2 {
            self.pre[c].reset();
            self.rlb[c].reset();
            self.prev_sample[c] = 0.0;
        }
        self.mean_square = 0.0;
        self.current_gain = 1.0;
        self.cached_wanted_linear = 1.0;
        self.cached_peak_env = 0.0;
        self.control_countdown = 0;
    }

    pub fn configure(&mut self, sample_rate: i32) {
        let rate = sample_rate.max(8_000);
        if self.sample_rate == rate {
            return;
        }
        self.sample_rate = rate;
        let fs = rate as f64;

        // ITU-R BS.1770 Stage 1: +4 dB high-shelf around 1681.97 Hz
        let db = 3.999843853973347f64;
        let f0 = 1681.974450955533f64;
        let q = 0.7071752369554196f64;
        let k = (PI * f0 / fs).tan();
        let vh = 10.0f64.powf(db / 20.0);
        let vb = vh.powf(0.4996667741545416);
        let a0 = 1.0 + k / q + k * k;
        let pre_coef = Biquad2 {
            b0: (vh + vb * k / q + k * k) / a0,
            b1: (2.0 * (k * k - vh)) / a0,
            b2: (vh - vb * k / q + k * k) / a0,
            a1: (2.0 * (k * k - 1.0)) / a0,
            a2: (1.0 - k / q + k * k) / a0,
            z1: 0.0,
            z2: 0.0,
        };

        // ITU-R BS.1770 Stage 2: RLB 2nd-order 38.135 Hz high-pass
        let f1 = 38.13547087602444f64;
        let q1 = 0.5003270373238773f64;
        let k1 = (PI * f1 / fs).tan();
        let a0_1 = 1.0 + k1 / q1 + k1 * k1;
        let rlb_coef = Biquad2 {
            b0: 1.0 / a0_1,
            b1: -2.0 / a0_1,
            b2: 1.0 / a0_1,
            a1: (2.0 * (k1 * k1 - 1.0)) / a0_1,
            a2: (1.0 - k1 / q1 + k1 * k1) / a0_1,
            z1: 0.0,
            z2: 0.0,
        };

        self.pre = [pre_coef, pre_coef];
        self.rlb = [rlb_coef, rlb_coef];
        // ~1.5 s energy integration, smooth upward gain (1.8 s), faster downward safety (180 ms)
        self.tau_energy = 1.0 - (-1.0 / (1.5 * fs)).exp();
        self.tau_gain_up = 1.0 - (-1.0 / (1.8 * fs)).exp();
        self.tau_gain_down = 1.0 - (-1.0 / (0.18 * fs)).exp();
        self.tau_peak_rel = 1.0 - (-1.0 / (0.08 * fs)).exp();
        self.mean_square = 0.0;
        self.current_gain = 1.0;
        self.prev_sample = [0.0; 2];
        self.cached_wanted_linear = 1.0;
        self.cached_peak_env = 0.0;
        self.control_countdown = 0;
    }

    pub fn current_lufs(&self) -> f64 {
        if self.mean_square <= 1e-12 {
            -70.0
        } else {
            -0.691 + 10.0 * self.mean_square.log10()
        }
    }

    pub fn current_gain_db(&self) -> f64 {
        20.0 * self.current_gain.max(1e-6).log10()
    }

    #[inline]
    pub fn process_sample(&mut self, l: f64, r: f64) -> [f64; 2] {
        // Always update K-weighted envelope cleanly so enabling mid-song has zero step shock,
        // or skip when disabled to save CPU.
        if !self.enabled {
            return [l, r];
        }

        let kl = self.rlb[0].process(self.pre[0].process(l));
        let kr = self.rlb[1].process(self.pre[1].process(r));
        let inst_power = kl * kl + kr * kr;

        if inst_power > 1e-9 {
            // Gate near-silence (< -70 dBFS) so silence never pumps noise floor up
            self.mean_square += self.tau_energy * (inst_power - self.mean_square);
        }

        // Update log10/powf gain target once every 64 frames (~1.3 ms) instead of 96k calls/s on the RT thread.
        if self.control_countdown == 0 {
            self.control_countdown = 63;
            let wanted_gain_db = if self.mean_square > 1e-9 {
                let measured_lufs = self.current_lufs();
                (self.target_lufs - measured_lufs).clamp(-18.0, self.max_boost_db)
            } else {
                0.0
            };
            self.cached_wanted_linear = 10.0f64.powf(wanted_gain_db / 20.0);
        } else {
            self.control_countdown -= 1;
        }
        let wanted_linear = self.cached_wanted_linear;

        // Smoothed true-peak envelope (fast attack, 80 ms release) avoids sample-by-sample transient chopping.
        let peak_l = l.abs().max(0.5 * (l + self.prev_sample[0]).abs() * 1.15);
        let peak_r = r.abs().max(0.5 * (r + self.prev_sample[1]).abs() * 1.15);
        self.prev_sample[0] = l;
        self.prev_sample[1] = r;

        let max_peak = peak_l.max(peak_r);
        if max_peak > self.cached_peak_env {
            self.cached_peak_env = max_peak;
        } else {
            self.cached_peak_env += self.tau_peak_rel * (max_peak - self.cached_peak_env);
        }

        let tp_ceil = 0.912; // -0.8 dBTP headroom ceiling before downstream soft limiter
        let safe_gain = if self.cached_peak_env * wanted_linear > tp_ceil && self.cached_peak_env > 1e-9 {
            (tp_ceil / self.cached_peak_env).min(wanted_linear)
        } else {
            wanted_linear
        };

        let coeff = if safe_gain < self.current_gain {
            self.tau_gain_down
        } else {
            self.tau_gain_up
        };
        self.current_gain += coeff * (safe_gain - self.current_gain);
        [l * self.current_gain, r * self.current_gain]
    }
}
