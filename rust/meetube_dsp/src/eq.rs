use std::f64::consts::PI;

pub const MAX_BANDS: usize = 32;
const DEFAULT_FREQS: [f64; 10] = [
    31.0, 62.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0, 16000.0,
];
const MIN_FREQ_HZ: f64 = 20.0;
const MAX_FREQ_HZ: f64 = 20_000.0;
const MIN_GAIN_DB: f64 = -15.0;
const MAX_GAIN_DB: f64 = 15.0;
const MIN_Q: f64 = 0.1;
const MAX_Q: f64 = 18.0;
const MIN_PREAMP_DB: f64 = -24.0;
const MAX_PREAMP_DB: f64 = 12.0;

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
#[repr(i32)]
pub enum FilterType {
    Peaking = 0,
    LowShelf = 1,
    HighShelf = 2,
    LowPass = 3,
    HighPass = 4,
    Notch = 5,
}

impl FilterType {
    pub fn from_i32(v: i32) -> Self {
        match v {
            1 => Self::LowShelf,
            2 => Self::HighShelf,
            3 => Self::LowPass,
            4 => Self::HighPass,
            5 => Self::Notch,
            _ => Self::Peaking,
        }
    }

    pub fn apo_code(self) -> &'static str {
        match self {
            Self::Peaking => "PK",
            Self::LowShelf => "LSC",
            Self::HighShelf => "HSC",
            Self::LowPass => "LP",
            Self::HighPass => "HP",
            Self::Notch => "NO",
        }
    }

    pub fn from_apo(token: &str) -> Option<Self> {
        match token.to_ascii_uppercase().as_str() {
            "PK" | "PEQ" | "PEAKING" => Some(Self::Peaking),
            "LS" | "LSC" | "LOWSHELF" => Some(Self::LowShelf),
            "HS" | "HSC" | "HIGHSHELF" => Some(Self::HighShelf),
            "LP" | "LPQ" | "LOWPASS" => Some(Self::LowPass),
            "HP" | "HPQ" | "HIGHPASS" => Some(Self::HighPass),
            "NO" | "NOTCH" => Some(Self::Notch),
            _ => None,
        }
    }
}

#[derive(Clone, Copy, Debug)]
pub struct BandSpec {
    pub enabled: bool,
    pub filter_type: FilterType,
    pub freq_hz: f64,
    pub gain_db: f64,
    pub q: f64,
}

impl BandSpec {
    pub fn new(
        enabled: bool,
        filter_type: FilterType,
        freq_hz: f64,
        gain_db: f64,
        q: f64,
    ) -> Self {
        Self {
            enabled,
            filter_type,
            freq_hz: clamp_finite(freq_hz, MIN_FREQ_HZ, MAX_FREQ_HZ, 1000.0),
            gain_db: clamp_finite(gain_db, MIN_GAIN_DB, MAX_GAIN_DB, 0.0),
            q: clamp_finite(q, MIN_Q, MAX_Q, 1.41),
        }
    }
}

#[derive(Clone, Copy, Debug)]
struct BiquadCoeffs {
    b0: f64,
    b1: f64,
    b2: f64,
    a1: f64,
    a2: f64,
}

impl BiquadCoeffs {
    const UNITY: Self = Self {
        b0: 1.0,
        b1: 0.0,
        b2: 0.0,
        a1: 0.0,
        a2: 0.0,
    };

    /// Computes RBJ Audio EQ Cookbook 64-bit normalized biquad coefficients.
    fn compute(band: &BandSpec, sample_rate: f64) -> Self {
        if !band.enabled || sample_rate <= 0.0 || !sample_rate.is_finite() {
            return Self::UNITY;
        }
        let fs = sample_rate.max(8000.0);
        let nyquist_guard = fs * 0.495;
        if band.freq_hz >= nyquist_guard {
            return Self::UNITY;
        }
        let fc = clamp_finite(band.freq_hz, MIN_FREQ_HZ, nyquist_guard, 1000.0);
        let q = clamp_finite(band.q, MIN_Q, MAX_Q, 1.41);
        let gain_db = clamp_finite(band.gain_db, MIN_GAIN_DB, MAX_GAIN_DB, 0.0);

        if matches!(
            band.filter_type,
            FilterType::Peaking | FilterType::LowShelf | FilterType::HighShelf
        ) && gain_db.abs() < 1e-4
        {
            return Self::UNITY;
        }

        let w0 = 2.0 * PI * fc / fs;
        let cos_w0 = w0.cos();
        let sin_w0 = w0.sin();
        let alpha = (sin_w0 / (2.0 * q)).max(1e-9);
        let a = 10.0f64.powf(gain_db / 40.0);
        let sq = 2.0 * a.sqrt() * alpha;

        let (b0, b1, b2, a0, a1, a2) = match band.filter_type {
            FilterType::Peaking => (
                1.0 + alpha * a,
                -2.0 * cos_w0,
                1.0 - alpha * a,
                1.0 + alpha / a,
                -2.0 * cos_w0,
                1.0 - alpha / a,
            ),
            FilterType::LowShelf => (
                a * ((a + 1.0) - (a - 1.0) * cos_w0 + sq),
                2.0 * a * ((a - 1.0) - (a + 1.0) * cos_w0),
                a * ((a + 1.0) - (a - 1.0) * cos_w0 - sq),
                (a + 1.0) + (a - 1.0) * cos_w0 + sq,
                -2.0 * ((a - 1.0) + (a + 1.0) * cos_w0),
                (a + 1.0) + (a - 1.0) * cos_w0 - sq,
            ),
            FilterType::HighShelf => (
                a * ((a + 1.0) + (a - 1.0) * cos_w0 + sq),
                -2.0 * a * ((a - 1.0) + (a + 1.0) * cos_w0),
                a * ((a + 1.0) + (a - 1.0) * cos_w0 - sq),
                (a + 1.0) - (a - 1.0) * cos_w0 + sq,
                2.0 * ((a - 1.0) - (a + 1.0) * cos_w0),
                (a + 1.0) - (a - 1.0) * cos_w0 - sq,
            ),
            FilterType::LowPass => (
                (1.0 - cos_w0) * 0.5,
                1.0 - cos_w0,
                (1.0 - cos_w0) * 0.5,
                1.0 + alpha,
                -2.0 * cos_w0,
                1.0 - alpha,
            ),
            FilterType::HighPass => (
                (1.0 + cos_w0) * 0.5,
                -(1.0 + cos_w0),
                (1.0 + cos_w0) * 0.5,
                1.0 + alpha,
                -2.0 * cos_w0,
                1.0 - alpha,
            ),
            FilterType::Notch => (
                1.0,
                -2.0 * cos_w0,
                1.0,
                1.0 + alpha,
                -2.0 * cos_w0,
                1.0 - alpha,
            ),
        };

        if !a0.is_finite() || a0.abs() < 1e-18 {
            return Self::UNITY;
        }
        let inv_a0 = 1.0 / a0;
        let out = Self {
            b0: b0 * inv_a0,
            b1: b1 * inv_a0,
            b2: b2 * inv_a0,
            a1: a1 * inv_a0,
            a2: a2 * inv_a0,
        };
        if out.b0.is_finite()
            && out.b1.is_finite()
            && out.b2.is_finite()
            && out.a1.is_finite()
            && out.a2.is_finite()
        {
            out
        } else {
            Self::UNITY
        }
    }

    fn magnitude_sq(&self, w0: f64) -> f64 {
        let cos_w = w0.cos();
        let cos_2w = (2.0 * w0).cos();
        let sin_w = w0.sin();
        let sin_2w = (2.0 * w0).sin();

        let num_r = self.b0 + self.b1 * cos_w + self.b2 * cos_2w;
        let num_i = -(self.b1 * sin_w + self.b2 * sin_2w);
        let den_r = 1.0 + self.a1 * cos_w + self.a2 * cos_2w;
        let den_i = -(self.a1 * sin_w + self.a2 * sin_2w);

        let num_mag2 = num_r * num_r + num_i * num_i;
        let den_mag2 = (den_r * den_r + den_i * den_i).max(1e-24);
        (num_mag2 / den_mag2).max(1e-24)
    }
}

#[inline]
fn clamp_finite(value: f64, lo: f64, hi: f64, fallback: f64) -> f64 {
    if value.is_finite() {
        value.clamp(lo, hi)
    } else {
        fallback.clamp(lo, hi)
    }
}

#[inline]
fn flush_denormal(v: f64) -> f64 {
    if !v.is_finite() || v.abs() < 1e-24 {
        0.0
    } else {
        v
    }
}

/// C1-continuous soft-clipping limiter: transparent up to |x| <= 0.90,
/// hyperbolic-tangent saturated over [0.90, +inf) strictly within (-1.0, 1.0).
#[inline]
pub fn soft_limit(x: f64) -> f64 {
    if !x.is_finite() {
        return 0.0;
    }
    let ax = x.abs();
    if ax <= 0.90 {
        return x;
    }
    let over = ax - 0.90;
    let limited = 0.90 + 0.10 * (over * 10.0).tanh();
    let clamped = limited.clamp(0.0, 1.0 - 1e-9);
    if x < 0.0 {
        -clamped
    } else {
        clamped
    }
}

#[derive(Clone, Debug)]
struct SmoothedBandState {
    filter_type: FilterType,
    target_enabled: bool,
    target_log_freq: f64,
    target_gain_db: f64,
    target_q: f64,

    // Smoothed parameter trajectory guarantees RBJ poles stay strictly inside unit circle
    cur_log_freq: f64,
    cur_gain_db: f64,
    cur_q: f64,
    cur_wet: f64,

    coeffs: BiquadCoeffs,
    // Transposed Direct Form II states for up to 8 channels
    z1: [f64; 8],
    z2: [f64; 8],
}

impl SmoothedBandState {
    fn from_spec(spec: &BandSpec, sample_rate: f64) -> Self {
        let log_f = clamp_finite(spec.freq_hz, MIN_FREQ_HZ, MAX_FREQ_HZ, 1000.0).ln();
        let gain = clamp_finite(spec.gain_db, MIN_GAIN_DB, MAX_GAIN_DB, 0.0);
        let q = clamp_finite(spec.q, MIN_Q, MAX_Q, 1.41);
        let active_spec = BandSpec {
            enabled: true,
            filter_type: spec.filter_type,
            freq_hz: log_f.exp(),
            gain_db: gain,
            q,
        };
        Self {
            filter_type: spec.filter_type,
            target_enabled: spec.enabled,
            target_log_freq: log_f,
            target_gain_db: gain,
            target_q: q,
            cur_log_freq: log_f,
            cur_gain_db: gain,
            cur_q: q,
            cur_wet: if spec.enabled { 1.0 } else { 0.0 },
            coeffs: BiquadCoeffs::compute(&active_spec, sample_rate),
            z1: [0.0; 8],
            z2: [0.0; 8],
        }
    }

    fn update_target(&mut self, spec: &BandSpec) {
        self.filter_type = spec.filter_type;
        let next_log_f = clamp_finite(spec.freq_hz, MIN_FREQ_HZ, MAX_FREQ_HZ, 1000.0).ln();
        let next_gain = clamp_finite(spec.gain_db, MIN_GAIN_DB, MAX_GAIN_DB, 0.0);
        let next_q = clamp_finite(spec.q, MIN_Q, MAX_Q, 1.41);
        if self.cur_wet <= 1e-5 && spec.enabled {
            self.cur_log_freq = next_log_f;
            self.cur_gain_db = next_gain;
            self.cur_q = next_q;
            self.z1.fill(0.0);
            self.z2.fill(0.0);
        }
        self.target_enabled = spec.enabled;
        self.target_log_freq = next_log_f;
        self.target_gain_db = next_gain;
        self.target_q = next_q;
    }

    fn step_parameters(&mut self, alpha_block: f64, sample_rate: f64) {
        let tgt_wet = if self.target_enabled { 1.0 } else { 0.0 };
        let diff = (self.cur_log_freq - self.target_log_freq).abs()
            + (self.cur_gain_db - self.target_gain_db).abs()
            + (self.cur_q - self.target_q).abs()
            + (self.cur_wet - tgt_wet).abs();
        if diff < 1e-6 {
            self.cur_log_freq = self.target_log_freq;
            self.cur_gain_db = self.target_gain_db;
            self.cur_q = self.target_q;
            self.cur_wet = tgt_wet;
        } else {
            self.cur_log_freq += (self.target_log_freq - self.cur_log_freq) * alpha_block;
            self.cur_gain_db += (self.target_gain_db - self.cur_gain_db) * alpha_block;
            self.cur_q += (self.target_q - self.cur_q) * alpha_block;
            self.cur_wet += (tgt_wet - self.cur_wet) * alpha_block;
        }
        let spec = BandSpec {
            enabled: true,
            filter_type: self.filter_type,
            freq_hz: self.cur_log_freq.exp(),
            gain_db: self.cur_gain_db,
            q: self.cur_q,
        };
        self.coeffs = BiquadCoeffs::compute(&spec, sample_rate);
    }

    #[inline]
    fn process_sample(&mut self, ch: usize, x: f64) -> f64 {
        if self.cur_wet <= 1e-6 {
            return x;
        }
        let c = self.coeffs;
        let s1 = self.z1[ch];
        let y_filt = c.b0 * x + s1;
        let next_z1 = c.b1 * x - c.a1 * y_filt + self.z2[ch];
        let next_z2 = c.b2 * x - c.a2 * y_filt;
        if !y_filt.is_finite() || !next_z1.is_finite() || !next_z2.is_finite() {
            self.z1[ch] = 0.0;
            self.z2[ch] = 0.0;
            return x;
        }
        self.z1[ch] = flush_denormal(next_z1);
        self.z2[ch] = flush_denormal(next_z2);
        if self.cur_wet >= 1.0 - 1e-6 {
            y_filt
        } else {
            x + (y_filt - x) * self.cur_wet
        }
    }
}

#[derive(Clone, Debug)]
pub struct ParametricEqProfile {
    pub preamp_db: f64,
    pub auto_preamp: bool,
    pub bypassed: bool,
    pub bands: Vec<BandSpec>,
}

impl Default for ParametricEqProfile {
    fn default() -> Self {
        Self::preset_flat()
    }
}

impl ParametricEqProfile {
    pub fn preset_flat() -> Self {
        Self {
            preamp_db: 0.0,
            auto_preamp: true,
            bypassed: false,
            bands: DEFAULT_FREQS
                .iter()
                .map(|&f| BandSpec::new(true, FilterType::Peaking, f, 0.0, 1.41))
                .collect(),
        }
    }

    pub fn preset_bass_boost() -> Self {
        let specs = [
            (FilterType::LowShelf, 75.0, 6.5, 0.71),
            (FilterType::Peaking, 140.0, 3.0, 1.2),
            (FilterType::Peaking, 280.0, -1.0, 1.4),
            (FilterType::Peaking, 500.0, 0.0, 1.41),
            (FilterType::Peaking, 1000.0, 0.0, 1.41),
            (FilterType::Peaking, 2000.0, 0.0, 1.41),
            (FilterType::Peaking, 4000.0, 1.0, 1.41),
            (FilterType::Peaking, 8000.0, 1.5, 1.2),
            (FilterType::Peaking, 12000.0, 1.5, 1.0),
            (FilterType::HighShelf, 16000.0, 1.0, 0.71),
        ];
        Self::from_tuples(0.0, true, false, &specs)
    }

    pub fn preset_vocal_clarity() -> Self {
        let specs = [
            (FilterType::LowShelf, 70.0, -3.5, 0.71),
            (FilterType::Peaking, 160.0, -1.5, 1.2),
            (FilterType::Peaking, 300.0, -2.0, 1.1),
            (FilterType::Peaking, 800.0, 1.0, 1.41),
            (FilterType::Peaking, 1800.0, 3.5, 1.3),
            (FilterType::Peaking, 3200.0, 4.5, 1.4),
            (FilterType::Peaking, 5500.0, 2.5, 1.6),
            (FilterType::Peaking, 8000.0, 1.0, 1.41),
            (FilterType::Peaking, 12000.0, 1.5, 1.2),
            (FilterType::HighShelf, 15000.0, 2.0, 0.71),
        ];
        Self::from_tuples(0.0, true, false, &specs)
    }

    pub fn preset_studio_monitor() -> Self {
        let specs = [
            (FilterType::LowShelf, 42.0, 1.5, 0.71),
            (FilterType::Peaking, 90.0, 0.5, 1.2),
            (FilterType::Peaking, 210.0, -1.2, 1.3),
            (FilterType::Peaking, 500.0, 0.0, 1.41),
            (FilterType::Peaking, 1000.0, 0.0, 1.41),
            (FilterType::Peaking, 2200.0, 1.0, 1.4),
            (FilterType::Peaking, 3600.0, 1.5, 1.6),
            (FilterType::Peaking, 6500.0, -0.8, 2.0),
            (FilterType::Peaking, 10000.0, 1.5, 1.2),
            (FilterType::HighShelf, 14500.0, 2.0, 0.71),
        ];
        Self::from_tuples(0.0, true, false, &specs)
    }

    pub fn preset_v_shape() -> Self {
        let specs = [
            (FilterType::LowShelf, 65.0, 6.0, 0.71),
            (FilterType::Peaking, 130.0, 3.5, 1.2),
            (FilterType::Peaking, 350.0, -1.5, 1.1),
            (FilterType::Peaking, 800.0, -3.5, 1.0),
            (FilterType::Peaking, 1600.0, -3.0, 1.2),
            (FilterType::Peaking, 3200.0, 1.0, 1.41),
            (FilterType::Peaking, 5500.0, 4.0, 1.4),
            (FilterType::Peaking, 9000.0, 5.0, 1.3),
            (FilterType::Peaking, 13000.0, 4.0, 1.2),
            (FilterType::HighShelf, 16000.0, 4.5, 0.71),
        ];
        Self::from_tuples(0.0, true, false, &specs)
    }

    fn from_tuples(
        preamp_db: f64,
        auto_preamp: bool,
        bypassed: bool,
        specs: &[(FilterType, f64, f64, f64)],
    ) -> Self {
        Self {
            preamp_db: clamp_finite(preamp_db, MIN_PREAMP_DB, MAX_PREAMP_DB, 0.0),
            auto_preamp,
            bypassed,
            bands: specs
                .iter()
                .map(|&(ft, f, g, q)| BandSpec::new(true, ft, f, g, q))
                .collect(),
        }
    }

    /// Computes peak composite boost (dB) above 0 dB across 20 Hz..20 kHz using a reference rate.
    pub fn peak_boost_db(&self, sample_rate: f64) -> f64 {
        let rate = if sample_rate >= 8000.0 {
            sample_rate
        } else {
            48_000.0
        };
        let active: Vec<BiquadCoeffs> = self
            .bands
            .iter()
            .filter(|b| b.enabled)
            .map(|b| BiquadCoeffs::compute(b, rate))
            .collect();
        if active.is_empty() {
            return 0.0;
        }
        let mut max_db = 0.0f64;
        let n = 128usize;
        let ratio = (MAX_FREQ_HZ / MIN_FREQ_HZ).ln();
        for i in 0..n {
            let f = MIN_FREQ_HZ * ((i as f64 / (n - 1) as f64) * ratio).exp();
            if f >= rate * 0.495 {
                continue;
            }
            let w0 = 2.0 * PI * f / rate;
            let mut db = 0.0;
            for c in &active {
                db += 10.0 * c.magnitude_sq(w0).log10();
            }
            if db.is_finite() && db > max_db {
                max_db = db;
            }
        }
        max_db
    }

    /// Effective total preamp in dB including Auto-Preamp headroom compensation.
    pub fn effective_preamp_db(&self, sample_rate: f64) -> f64 {
        let manual = clamp_finite(self.preamp_db, MIN_PREAMP_DB, MAX_PREAMP_DB, 0.0);
        if self.auto_preamp {
            let comp = self.peak_boost_db(sample_rate);
            (manual - comp).clamp(-48.0, MAX_PREAMP_DB)
        } else {
            manual
        }
    }

    /// Evaluates the composite frequency response (in dB) at `freqs_hz`.
    pub fn evaluate_response_db(&self, sample_rate: f64, freqs_hz: &[f64]) -> Vec<f64> {
        let rate = if sample_rate >= 8000.0 {
            sample_rate
        } else {
            48_000.0
        };
        if self.bypassed {
            return vec![0.0; freqs_hz.len()];
        }
        let active: Vec<BiquadCoeffs> = self
            .bands
            .iter()
            .filter(|b| b.enabled)
            .map(|b| BiquadCoeffs::compute(b, rate))
            .collect();
        let preamp = self.effective_preamp_db(rate);
        freqs_hz
            .iter()
            .map(|&f| {
                let fc = clamp_finite(f, MIN_FREQ_HZ, MAX_FREQ_HZ, 1000.0);
                let w0 = 2.0 * PI * fc.min(rate * 0.495) / rate;
                let mut db = preamp;
                for c in &active {
                    db += 10.0 * c.magnitude_sq(w0).log10();
                }
                if db.is_finite() {
                    db
                } else {
                    0.0
                }
            })
            .collect()
    }

    /// Evaluates one band's isolated frequency response (in dB, without preamp).
    pub fn evaluate_band_db(band: &BandSpec, sample_rate: f64, freqs_hz: &[f64]) -> Vec<f64> {
        let rate = if sample_rate >= 8000.0 {
            sample_rate
        } else {
            48_000.0
        };
        if !band.enabled {
            return vec![0.0; freqs_hz.len()];
        }
        let c = BiquadCoeffs::compute(band, rate);
        freqs_hz
            .iter()
            .map(|&f| {
                let fc = clamp_finite(f, MIN_FREQ_HZ, MAX_FREQ_HZ, 1000.0);
                let w0 = 2.0 * PI * fc.min(rate * 0.495) / rate;
                let db = 10.0 * c.magnitude_sq(w0).log10();
                if db.is_finite() {
                    db
                } else {
                    0.0
                }
            })
            .collect()
    }

    /// Parses EqualizerAPO `ParametricEQ.txt` profiles safely, tolerating comments,
    /// OFF filters, missing Gain on LP/HP/NO filters, and malformed lines.
    /// Returns None only if no valid filter lines and no Preamp line were found.
    pub fn parse_apo_txt(text: &str) -> Option<Self> {
        let mut preamp_db = 0.0f64;
        let mut saw_preamp = false;
        let mut bands = Vec::new();

        for raw in text.lines() {
            let line = raw.split('#').next().unwrap_or("").trim();
            if line.is_empty() {
                continue;
            }
            if line.to_ascii_lowercase().starts_with("preamp:") {
                let rest = &line[7..];
                for tok in rest.split_whitespace() {
                    let clean = tok.trim_end_matches(|c: char| !c.is_ascii_digit() && c != '.' && c != '-' && c != '+');
                    if let Ok(val) = clean.parse::<f64>() {
                        if val.is_finite() {
                            preamp_db = clamp_finite(val, MIN_PREAMP_DB, MAX_PREAMP_DB, 0.0);
                            saw_preamp = true;
                            break;
                        }
                    }
                }
                continue;
            }

            if !line.to_ascii_lowercase().starts_with("filter") {
                continue;
            }
            let Some(colon) = line.find(':') else {
                continue;
            };
            let rhs = &line[colon + 1..];
            let tokens: Vec<&str> = rhs.split_whitespace().collect();
            if tokens.len() < 4 {
                continue;
            }
            let enabled = match tokens[0].to_ascii_uppercase().as_str() {
                "ON" => true,
                "OFF" => false,
                _ => continue,
            };
            let Some(filter_type) = FilterType::from_apo(tokens[1]) else {
                continue;
            };

            let mut fc_opt: Option<f64> = None;
            let mut gain_db = 0.0f64;
            let mut q = 0.707f64;
            let mut idx = 2usize;
            while idx < tokens.len() {
                let key = tokens[idx].to_ascii_uppercase();
                match key.as_str() {
                    "FC" if idx + 1 < tokens.len() => {
                        let raw_fc = tokens[idx + 1].trim_end_matches(|c: char| !c.is_ascii_digit() && c != '.' && c != '-');
                        if let Ok(v) = raw_fc.parse::<f64>() {
                            if v.is_finite() && v > 0.0 {
                                fc_opt = Some(v);
                            }
                        }
                        idx += 2;
                    }
                    "GAIN" if idx + 1 < tokens.len() => {
                        let raw_g = tokens[idx + 1].trim_end_matches(|c: char| !c.is_ascii_digit() && c != '.' && c != '-' && c != '+');
                        if let Ok(v) = raw_g.parse::<f64>() {
                            if v.is_finite() {
                                gain_db = v;
                            }
                        }
                        idx += 2;
                    }
                    "Q" if idx + 1 < tokens.len() => {
                        let raw_q = tokens[idx + 1];
                        if let Ok(v) = raw_q.parse::<f64>() {
                            if v.is_finite() && v > 0.0 {
                                q = v;
                            }
                        }
                        idx += 2;
                    }
                    _ => idx += 1,
                }
            }
            if let Some(fc) = fc_opt {
                if q > 0.0 && bands.len() < MAX_BANDS {
                    bands.push(BandSpec::new(enabled, filter_type, fc, gain_db, q));
                }
            }
        }

        if bands.is_empty() && !saw_preamp {
            None
        } else {
            Some(Self {
                preamp_db,
                auto_preamp: false,
                bypassed: false,
                bands,
            })
        }
    }

    pub fn export_apo_txt(&self) -> String {
        let mut out = String::new();
        out.push_str(&format!("Preamp: {:.2} dB\n", clamp_finite(self.preamp_db, MIN_PREAMP_DB, MAX_PREAMP_DB, 0.0)));
        for (idx, b) in self.bands.iter().enumerate() {
            let state = if b.enabled { "ON" } else { "OFF" };
            let code = b.filter_type.apo_code();
            if matches!(
                b.filter_type,
                FilterType::LowPass | FilterType::HighPass | FilterType::Notch
            ) {
                out.push_str(&format!(
                    "Filter {}: {} {} Fc {:.2} Hz Q {:.3}\n",
                    idx + 1,
                    state,
                    code,
                    b.freq_hz,
                    b.q
                ));
            } else {
                out.push_str(&format!(
                    "Filter {}: {} {} Fc {:.2} Hz Gain {:.2} dB Q {:.3}\n",
                    idx + 1,
                    state,
                    code,
                    b.freq_hz,
                    b.gain_db,
                    b.q
                ));
            }
        }
        out
    }
}

pub struct ParametricEqProcessor {
    sample_rate: f64,
    channels: usize,
    bands: Vec<SmoothedBandState>,
    last_profile: ParametricEqProfile,
    target_preamp_lin: f64,
    cur_preamp_lin: f64,
    target_bypass_wet: f64,
    cur_bypass_wet: f64,
    alpha_sample: f64,
    alpha_block: f64,
    block_counter: usize,
    scratch_f64: Vec<f64>,
}

const SUBBLOCK_FRAMES: usize = 16;

impl ParametricEqProcessor {
    pub fn new(sample_rate: i32, channels: i32) -> Self {
        let sr = sample_rate.max(8000) as f64;
        let ch = channels.clamp(1, 8) as usize;
        let profile = ParametricEqProfile::default();
        let mut proc = Self {
            sample_rate: sr,
            channels: ch,
            bands: Vec::new(),
            last_profile: ParametricEqProfile::default(),
            target_preamp_lin: 1.0,
            cur_preamp_lin: 1.0,
            target_bypass_wet: 1.0,
            cur_bypass_wet: 1.0,
            alpha_sample: 0.0,
            alpha_block: 0.0,
            block_counter: 0,
            scratch_f64: Vec::with_capacity(4096),
        };
        proc.configure(sample_rate, channels);
        proc.apply_profile(&profile);
        proc.snap_smoothing();
        proc
    }

    pub fn configure(&mut self, sample_rate: i32, channels: i32) {
        let sr = sample_rate.max(8000) as f64;
        let ch = channels.clamp(1, 8) as usize;
        let rate_changed = (self.sample_rate - sr).abs() > 0.5 || self.channels != ch;
        self.sample_rate = sr;
        self.channels = ch;
        // 10 ms smoothing time constant (inside 5-15 ms spec)
        self.alpha_sample = 1.0 - (-1.0 / (0.010 * sr)).exp();
        self.alpha_block = 1.0 - (-(SUBBLOCK_FRAMES as f64) / (0.010 * sr)).exp();
        if rate_changed {
            for b in &mut self.bands {
                b.z1.fill(0.0);
                b.z2.fill(0.0);
                let spec = BandSpec {
                    enabled: true,
                    filter_type: b.filter_type,
                    freq_hz: b.cur_log_freq.exp(),
                    gain_db: b.cur_gain_db,
                    q: b.cur_q,
                };
                b.coeffs = BiquadCoeffs::compute(&spec, sr);
            }
            // Auto-Preamp is computed against the actual render rate, not merely against the
            // previously configured rate. Biquad re-computation alone would otherwise leave a
            // source-rate (e.g. 22.05/44.1 kHz) headroom value on a 48 kHz HAL output.
            let preamp_db = self.last_profile.effective_preamp_db(sr);
            self.target_preamp_lin = 10.0f64.powf(preamp_db / 20.0);
        }
    }

    pub fn reset_states(&mut self) {
        for b in &mut self.bands {
            b.z1.fill(0.0);
            b.z2.fill(0.0);
        }
    }

    #[inline]
    pub fn is_quiet_bypass(&mut self) -> bool {
        if self.target_bypass_wet == 0.0 && self.cur_bypass_wet < 1e-6 {
            self.cur_bypass_wet = 0.0;
            true
        } else {
            false
        }
    }

    /// Advances parameter smoothing once per stereo/multichannel frame.
    #[inline]
    pub fn step_frame(&mut self) {
        let num_bands = self.bands.len();
        if self.block_counter == 0 {
            let ab = self.alpha_block;
            let sr = self.sample_rate;
            for b in &mut self.bands[..num_bands] {
                b.step_parameters(ab, sr);
            }
        }
        self.block_counter += 1;
        if self.block_counter >= SUBBLOCK_FRAMES {
            self.block_counter = 0;
        }
        self.cur_preamp_lin += (self.target_preamp_lin - self.cur_preamp_lin) * self.alpha_sample;
        self.cur_bypass_wet += (self.target_bypass_wet - self.cur_bypass_wet) * self.alpha_sample;
    }

    /// Processes a single channel sample in full 64-bit floating-point headroom without soft-limiting.
    /// Call [`Self::step_frame`] once per frame before calling this per channel.
    #[inline]
    pub fn process_sample_f64_raw(&mut self, channel: usize, raw: f64) -> f64 {
        let dry = if raw.is_finite() { raw } else { 0.0 };
        if self.cur_bypass_wet == 0.0 && self.target_bypass_wet == 0.0 {
            return dry;
        }
        let mut x = dry * self.cur_preamp_lin;
        for b in &mut self.bands {
            x = b.process_sample(channel, x);
        }
        dry + (x - dry) * self.cur_bypass_wet
    }

    /// Snaps smoother state directly to target (useful on initial creation or tests).
    pub fn snap_smoothing(&mut self) {
        self.cur_preamp_lin = self.target_preamp_lin;
        self.cur_bypass_wet = self.target_bypass_wet;
        for b in &mut self.bands {
            b.cur_log_freq = b.target_log_freq;
            b.cur_gain_db = b.target_gain_db;
            b.cur_q = b.target_q;
            b.cur_wet = if b.target_enabled { 1.0 } else { 0.0 };
            let spec = BandSpec {
                enabled: true,
                filter_type: b.filter_type,
                freq_hz: b.cur_log_freq.exp(),
                gain_db: b.cur_gain_db,
                q: b.cur_q,
            };
            b.coeffs = BiquadCoeffs::compute(&spec, self.sample_rate);
        }
    }

    pub fn apply_profile(&mut self, profile: &ParametricEqProfile) {
        let count = profile.bands.len().min(MAX_BANDS);
        if self.bands.len() > count {
            self.bands.truncate(count);
        }
        let mut stored_profile = profile.clone();
        stored_profile.bands.truncate(MAX_BANDS);
        self.last_profile = stored_profile;
        for i in 0..count {
            let spec = &profile.bands[i];
            if i < self.bands.len() {
                self.bands[i].update_target(spec);
            } else {
                self.bands.push(SmoothedBandState::from_spec(spec, self.sample_rate));
            }
        }
        let preamp_db = profile.effective_preamp_db(self.sample_rate);
        self.target_preamp_lin = 10.0f64.powf(preamp_db / 20.0);
        self.target_bypass_wet = if profile.bypassed { 0.0 } else { 1.0 };
    }

    pub fn process_f32(&mut self, interleaved: &mut [f32]) {
        let ch = self.channels;
        if ch == 0 {
            return;
        }
        let frames = interleaved.len() / ch;
        if frames == 0 {
            return;
        }
        // Fast pure bypass check only when completely settled dry AND states already quiescent
        if self.target_bypass_wet == 0.0 && self.cur_bypass_wet < 1e-6 {
            self.cur_bypass_wet = 0.0;
            for x in interleaved.iter_mut() {
                let d = *x as f64;
                if !d.is_finite() {
                    *x = 0.0;
                }
            }
            return;
        }

        let num_bands = self.bands.len();
        for f in 0..frames {
            if self.block_counter == 0 {
                let ab = self.alpha_block;
                let sr = self.sample_rate;
                for b in &mut self.bands[..num_bands] {
                    b.step_parameters(ab, sr);
                }
            }
            self.block_counter += 1;
            if self.block_counter >= SUBBLOCK_FRAMES {
                self.block_counter = 0;
            }

            self.cur_preamp_lin += (self.target_preamp_lin - self.cur_preamp_lin) * self.alpha_sample;
            self.cur_bypass_wet += (self.target_bypass_wet - self.cur_bypass_wet) * self.alpha_sample;
            let preamp = self.cur_preamp_lin;
            let wet = self.cur_bypass_wet;

            let base = f * ch;
            for c in 0..ch {
                let raw = interleaved[base + c] as f64;
                let dry = if raw.is_finite() { raw } else { 0.0 };
                let mut x = dry * preamp;
                for b in &mut self.bands[..num_bands] {
                    x = b.process_sample(c, x);
                }
                let mixed = dry + (x - dry) * wet;
                interleaved[base + c] = soft_limit(mixed) as f32;
            }
        }
    }

    pub fn process_f32_bytes(&mut self, input_bytes: &[u8], output_bytes: &mut [u8]) -> usize {
        let samples = input_bytes.len() / 4;
        if samples == 0 || output_bytes.len() < samples * 4 {
            return 0;
        }
        let ch = self.channels;
        if ch == 0 {
            return 0;
        }
        let frames = samples / ch;
        if frames == 0 {
            return 0;
        }
        let byte_len = frames * ch * 4;
        if self.target_bypass_wet == 0.0 && self.cur_bypass_wet < 1e-6 {
            self.cur_bypass_wet = 0.0;
            for i in 0..(frames * ch) {
                let raw = f32::from_le_bytes([
                    input_bytes[i * 4],
                    input_bytes[i * 4 + 1],
                    input_bytes[i * 4 + 2],
                    input_bytes[i * 4 + 3],
                ]);
                let out_s = if raw.is_finite() { raw } else { 0.0 };
                output_bytes[i * 4..i * 4 + 4].copy_from_slice(&out_s.to_le_bytes());
            }
            return byte_len;
        }

        let mut buf = std::mem::take(&mut self.scratch_f64);
        buf.resize(frames * ch, 0.0);
        for (i, dst) in buf.iter_mut().enumerate() {
            let b = &input_bytes[i * 4..i * 4 + 4];
            let s = f32::from_le_bytes([b[0], b[1], b[2], b[3]]) as f64;
            *dst = if s.is_finite() { s } else { 0.0 };
        }

        let num_bands = self.bands.len();
        for f in 0..frames {
            if self.block_counter == 0 {
                let ab = self.alpha_block;
                let sr = self.sample_rate;
                for b in &mut self.bands[..num_bands] {
                    b.step_parameters(ab, sr);
                }
            }
            self.block_counter += 1;
            if self.block_counter >= SUBBLOCK_FRAMES {
                self.block_counter = 0;
            }
            self.cur_preamp_lin += (self.target_preamp_lin - self.cur_preamp_lin) * self.alpha_sample;
            self.cur_bypass_wet += (self.target_bypass_wet - self.cur_bypass_wet) * self.alpha_sample;
            let preamp = self.cur_preamp_lin;
            let wet = self.cur_bypass_wet;
            let base = f * ch;
            for c in 0..ch {
                let dry = buf[base + c];
                let mut x = dry * preamp;
                for b in &mut self.bands[..num_bands] {
                    x = b.process_sample(c, x);
                }
                let out_s = soft_limit(dry + (x - dry) * wet) as f32;
                output_bytes[(base + c) * 4..(base + c) * 4 + 4].copy_from_slice(&out_s.to_le_bytes());
            }
        }
        self.scratch_f64 = buf;
        byte_len
    }

    pub fn process_i16_bytes(&mut self, input_bytes: &[u8], output_bytes: &mut [u8]) -> usize {
        let samples = input_bytes.len() / 2;
        if samples == 0 || output_bytes.len() < samples * 2 {
            return 0;
        }
        let mut buf = std::mem::take(&mut self.scratch_f64);
        let ch = self.channels;
        let frames = samples / ch;
        if frames == 0 {
            self.scratch_f64 = buf;
            return 0;
        }

        if self.target_bypass_wet == 0.0 && self.cur_bypass_wet < 1e-6 {
            self.cur_bypass_wet = 0.0;
            let len = frames * ch * 2;
            output_bytes[..len].copy_from_slice(&input_bytes[..len]);
            self.scratch_f64 = buf;
            return len;
        }

        buf.resize(frames * ch, 0.0);
        for (i, dst) in buf.iter_mut().enumerate() {
            let s = i16::from_le_bytes([input_bytes[i * 2], input_bytes[i * 2 + 1]]);
            *dst = (s as f64) / 32768.0;
        }

        let num_bands = self.bands.len();
        for f in 0..frames {
            if self.block_counter == 0 {
                let ab = self.alpha_block;
                let sr = self.sample_rate;
                for b in &mut self.bands[..num_bands] {
                    b.step_parameters(ab, sr);
                }
            }
            self.block_counter += 1;
            if self.block_counter >= SUBBLOCK_FRAMES {
                self.block_counter = 0;
            }
            self.cur_preamp_lin += (self.target_preamp_lin - self.cur_preamp_lin) * self.alpha_sample;
            self.cur_bypass_wet += (self.target_bypass_wet - self.cur_bypass_wet) * self.alpha_sample;
            let preamp = self.cur_preamp_lin;
            let wet = self.cur_bypass_wet;
            let base = f * ch;
            for c in 0..ch {
                let dry = buf[base + c];
                let mut x = dry * preamp;
                for b in &mut self.bands[..num_bands] {
                    x = b.process_sample(c, x);
                }
                let out_s = soft_limit(dry + (x - dry) * wet);
                let pcm = (out_s * 32767.0).round().clamp(-32768.0, 32767.0) as i16;
                let le = pcm.to_le_bytes();
                let idx = (base + c) * 2;
                output_bytes[idx] = le[0];
                output_bytes[idx + 1] = le[1];
            }
        }
        self.scratch_f64 = buf;
        frames * ch * 2
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn auto_preamp_recomputes_when_actual_output_rate_changes() {
        let mut profile = ParametricEqProfile::default();
        profile.auto_preamp = true;
        profile.bypassed = false;
        profile.bands = vec![BandSpec::new(true, FilterType::Peaking, 1_000.0, 12.0, 2.0)];

        let mut proc = ParametricEqProcessor::new(22_050, 2);
        proc.apply_profile(&profile);
        let source_rate_preamp = proc.target_preamp_lin;
        proc.configure(48_000, 2);
        let output_rate_preamp = proc.target_preamp_lin;

        let expected = 10.0f64.powf(profile.effective_preamp_db(48_000.0) / 20.0);
        assert!((output_rate_preamp - expected).abs() < 1e-9);
        assert!((output_rate_preamp - source_rate_preamp).abs() > 1e-6);
    }
}
