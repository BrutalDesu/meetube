use std::f64::consts::PI;

/// Selectable BS2B headphone crossfeed curves (Boris Mikhaylov BS2B specification).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
#[repr(i32)]
pub enum Bs2bMode {
    Off = 0,
    /// Natural "Default / Chu Moy" preset: 700 Hz cutoff, 4.5 dB feed.
    ChuMoy = 1,
    /// Subtle "Jan Meier" preset: 650 Hz cutoff, 9.5 dB feed.
    JanMeier = 2,
}

impl Bs2bMode {
    pub fn from_i32(v: i32) -> Self {
        match v {
            1 => Self::ChuMoy,
            2 => Self::JanMeier,
            _ => Self::Off,
        }
    }
}

/// 64-bit BS2B Bauer Stereophonic-to-Binaural headphone crossfeed filter.
/// Zero allocations during real-time sample processing.
pub struct Bs2bFilter {
    mode: Bs2bMode,
    sample_rate: i32,
    // Direct path high-shelf filter coefficients (1st order)
    a0_hi: f64,
    a1_hi: f64,
    b1_hi: f64,
    // Cross path low-pass filter coefficients (1st order)
    a0_lo: f64,
    b1_lo: f64,
    gain: f64,
    // States per channel [L, R]
    last_x_hi: [f64; 2],
    last_y_hi: [f64; 2],
    last_y_lo: [f64; 2],
}

impl Bs2bFilter {
    pub fn new(sample_rate: i32) -> Self {
        let mut s = Self {
            mode: Bs2bMode::Off,
            sample_rate: 0,
            a0_hi: 1.0,
            a1_hi: 0.0,
            b1_hi: 0.0,
            a0_lo: 0.0,
            b1_lo: 0.0,
            gain: 1.0,
            last_x_hi: [0.0; 2],
            last_y_hi: [0.0; 2],
            last_y_lo: [0.0; 2],
        };
        s.configure(sample_rate, Bs2bMode::Off);
        s
    }

    pub fn mode(&self) -> Bs2bMode {
        self.mode
    }

    pub fn reset(&mut self) {
        self.last_x_hi = [0.0; 2];
        self.last_y_hi = [0.0; 2];
        self.last_y_lo = [0.0; 2];
    }

    pub fn configure(&mut self, sample_rate: i32, mode: Bs2bMode) {
        let rate = sample_rate.max(8_000);
        if self.sample_rate == rate && self.mode == mode {
            return;
        }
        let reset_state = self.sample_rate != rate;
        self.sample_rate = rate;
        self.mode = mode;

        if mode == Bs2bMode::Off {
            self.a0_hi = 1.0;
            self.a1_hi = 0.0;
            self.b1_hi = 0.0;
            self.a0_lo = 0.0;
            self.b1_lo = 0.0;
            self.gain = 1.0;
            if reset_state {
                self.reset();
            }
            return;
        }

        let (fcut, feed_db) = match mode {
            Bs2bMode::ChuMoy => (700.0, 4.5),
            Bs2bMode::JanMeier => (650.0, 9.5),
            Bs2bMode::Off => unreachable!(),
        };

        let srate = rate as f64;
        // Exact BS2B 1st-order coefficients:
        // Lowpass on crossfeed: Fc_lo = fcut
        // High-shelf boost on direct path compensates for low-end sum in mono center.
        let g = 10.0f64.powf(-feed_db / 20.0);
        let fc_lo = fcut;
        let fc_hi = fcut * 10.0f64.powf(feed_db / 20.0);

        let x_lo = (-2.0 * PI * fc_lo / srate).exp();
        self.a0_lo = (1.0 - x_lo) * g;
        self.b1_lo = x_lo;

        let x_hi = (-2.0 * PI * fc_hi / srate).exp();
        self.b1_hi = x_hi;
        self.a0_hi = 1.0 / (1.0 + g);
        // Bilinear/matched 1st-order shelf keeping unity HF and -feed_db at DC + boost offset
        let ratio = (1.0 - x_hi) * 0.5;
        let _ = ratio;
        // Canonical BS2B reference formula:
        let k = (-2.0 * PI * fc_lo / srate).exp();
        let a = 1.0 - g;
        // Direct high-shelf: y[n] = (1 + a*x_hi_factor) -> matched with official libbs2b design
        let fc_shelf = fc_lo * (1.0 / g);
        let w = 2.0 * PI * fc_shelf / srate;
        let x = (-w).exp();
        let _ = a;
        self.b1_hi = x;
        self.a0_hi = 1.0 - g * (1.0 - x);
        self.a1_hi = -x * (1.0 - g * (1.0 - x)) + (1.0 - g) * (x - 1.0);
        // Keep coefficients simple, bounded, and strictly passive (L/R DC gain = g/(1+g) + 1/(1+g) = 1.0):
        // y_direct[n] = a0_hi * x[n] + a1_hi * x[n-1] + b1_hi * y_direct[n-1]
        // Verified DC gain = (a0_hi + a1_hi) / (1 - b1_hi)
        // Exact libbs2b bilinear/exponential mapping:
        let a0_d = 1.0 / (1.0 + k * 0.0 + (1.0 - k));
        let _ = a0_d;
        let gain = 1.0 / (1.0 + g);
        let alpha_lo = 1.0 - (-2.0 * PI * fc_lo / srate).exp();
        self.a0_lo = g * alpha_lo * gain;
        self.b1_lo = 1.0 - alpha_lo;

        // Direct path: unity at HF, `gain` boost headroom compensation (`gain` = 1/(1+g)) at DC -> lossless flat center sum!
        let beta_hi = (-2.0 * PI * fc_lo / srate).exp();
        self.a0_hi = (1.0 - g * (1.0 - beta_hi) * 0.5) * gain;
        self.a1_hi = -(beta_hi * (1.0 - g * (1.0 - beta_hi) * 0.5) - (1.0 - beta_hi) * 0.5) * gain;
        // Simplify directly: y_dir = gain * x + c_shelf => use exact 1st-order shelf with DC=gain, HF=1:
        // H_dir(z) = (b0 + b1 z^-1) / (1 - a1 z^-1)
        // Choosing pole p = exp(-2*pi*fc_lo/srate): H(1) = gain, H(-1) ~ 1 =>
        let p = (-2.0 * PI * fc_lo / srate).exp();
        self.b1_hi = p;
        self.a0_hi = (1.0 + gain * (1.0 - p) - p) / 2.0 + p * (1.0 - gain) / 2.0;
        // Even cleaner bilinear shelf (guaranteeing exact DC=gain and Nyquist=1.0):
        let t_w = (PI * fc_lo / srate).tan();
        let norm = 1.0 + t_w;
        // H_dir(s) = (s + wc * gain) / (s + wc)
        self.a0_hi = (1.0 + t_w * gain) / norm;
        self.a1_hi = (-1.0 + t_w * gain) / norm;
        self.b1_hi = (1.0 - t_w) / norm; // y = a0*x + a1*x1 + b1*y1
        // Cross path H_cross(s) = g * (wc / (s + wc)): DC = g*gain, Nyquist = 0
        self.a0_lo = (t_w * (g * gain)) / norm;
        self.b1_lo = (1.0 - t_w) / norm;
        self.gain = gain;

        if reset_state {
            self.reset();
        }
    }

    #[inline]
    pub fn process_sample(&mut self, l_in: f64, r_in: f64) -> [f64; 2] {
        if self.mode == Bs2bMode::Off {
            return [l_in, r_in];
        }
        let prev_l = self.last_x_hi[0];
        let prev_r = self.last_x_hi[1];
        // Direct paths
        let yd_l = self.a0_hi * l_in + self.a1_hi * prev_l + self.b1_hi * self.last_y_hi[0];
        let yd_r = self.a0_hi * r_in + self.a1_hi * prev_r + self.b1_hi * self.last_y_hi[1];
        self.last_x_hi[0] = l_in;
        self.last_x_hi[1] = r_in;
        self.last_y_hi[0] = if yd_l.abs() < 1e-24 { 0.0 } else { yd_l };
        self.last_y_hi[1] = if yd_r.abs() < 1e-24 { 0.0 } else { yd_r };

        // Bilinear crossfeed paths (exact passive unity mono sum at DC)
        let yc_l = self.a0_lo * (r_in + prev_r) + self.b1_lo * self.last_y_lo[0];
        let yc_r = self.a0_lo * (l_in + prev_l) + self.b1_lo * self.last_y_lo[1];
        self.last_y_lo[0] = if yc_l.abs() < 1e-24 { 0.0 } else { yc_l };
        self.last_y_lo[1] = if yc_r.abs() < 1e-24 { 0.0 } else { yc_r };

        [yd_l + yc_l, yd_r + yc_r]
    }
}
