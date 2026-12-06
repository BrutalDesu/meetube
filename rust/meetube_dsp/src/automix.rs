use std::f64::consts::PI;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
#[repr(i32)]
pub enum MixMode {
    Gapless = 0,
    SmoothCrossfade = 1,
    SmartDjMix = 2,
}

impl MixMode {
    pub fn from_i32(v: i32) -> Self {
        match v {
            0 => MixMode::Gapless,
            1 => MixMode::SmoothCrossfade,
            _ => MixMode::SmartDjMix,
        }
    }
}

/// Stereo 2nd-order TDF-II Butterworth biquad used in pairs to build 4th-order Linkwitz-Riley (LR4).
#[derive(Clone, Copy, Debug)]
struct BiquadStereo {
    b0: f64,
    b1: f64,
    b2: f64,
    a1: f64,
    a2: f64,
    z1: [f64; 2],
    z2: [f64; 2],
}

impl BiquadStereo {
    fn flat() -> Self {
        Self {
            b0: 1.0,
            b1: 0.0,
            b2: 0.0,
            a1: 0.0,
            a2: 0.0,
            z1: [0.0; 2],
            z2: [0.0; 2],
        }
    }

    fn set_butterworth(&mut self, sample_rate: f64, freq_hz: f64, highpass: bool) {
        let nyq = (sample_rate * 0.45).max(100.0);
        let fc = freq_hz.clamp(20.0, nyq);
        let w = 2.0 * PI * fc / sample_rate;
        let cos_w = w.cos();
        let sin_w = w.sin();
        // Q = 1 / sqrt(2) (Butterworth 2nd-order; two in series = Linkwitz-Riley 4th-order)
        let alpha = sin_w / std::f64::consts::SQRT_2;
        let a0 = 1.0 + alpha;
        if highpass {
            let k = (1.0 + cos_w) * 0.5;
            self.b0 = k / a0;
            self.b1 = -(1.0 + cos_w) / a0;
            self.b2 = k / a0;
        } else {
            let k = (1.0 - cos_w) * 0.5;
            self.b0 = k / a0;
            self.b1 = (1.0 - cos_w) / a0;
            self.b2 = k / a0;
        }
        self.a1 = (-2.0 * cos_w) / a0;
        self.a2 = (1.0 - alpha) / a0;
    }

    fn reset(&mut self) {
        self.z1 = [0.0; 2];
        self.z2 = [0.0; 2];
    }

    #[inline]
    fn process(&mut self, ch: usize, x: f64) -> f64 {
        let y = self.b0 * x + self.z1[ch];
        self.z1[ch] = self.b1 * x - self.a1 * y + self.z2[ch];
        self.z2[ch] = self.b2 * x - self.a2 * y;
        y
    }
}

/// 64-bit 4th-order Linkwitz-Riley 3-band DJ isolator (`Low < 250 Hz`, `Mid 250..3500 Hz`, `High > 3500 Hz`).
/// When all gains equal 1.0, short-circuits to bit-transparent passthrough.
#[derive(Clone, Debug)]
pub struct ThreeBandCrossover {
    sample_rate: f64,
    low_a1: BiquadStereo,
    low_a2: BiquadStereo,
    hp_a1: BiquadStereo,
    hp_a2: BiquadStereo,
    mid_a1: BiquadStereo,
    mid_a2: BiquadStereo,
    hi_a1: BiquadStereo,
    hi_a2: BiquadStereo,
}

impl ThreeBandCrossover {
    pub fn new(sample_rate: i32) -> Self {
        let mut s = Self {
            sample_rate: 0.0,
            low_a1: BiquadStereo::flat(),
            low_a2: BiquadStereo::flat(),
            hp_a1: BiquadStereo::flat(),
            hp_a2: BiquadStereo::flat(),
            mid_a1: BiquadStereo::flat(),
            mid_a2: BiquadStereo::flat(),
            hi_a1: BiquadStereo::flat(),
            hi_a2: BiquadStereo::flat(),
        };
        s.configure(sample_rate);
        s
    }

    pub fn configure(&mut self, sample_rate: i32) {
        let sr = sample_rate.max(8_000) as f64;
        if (self.sample_rate - sr).abs() < 0.5 {
            return;
        }
        self.sample_rate = sr;
        self.low_a1.set_butterworth(sr, 250.0, false);
        self.low_a2.set_butterworth(sr, 250.0, false);
        self.hp_a1.set_butterworth(sr, 250.0, true);
        self.hp_a2.set_butterworth(sr, 250.0, true);
        self.mid_a1.set_butterworth(sr, 3_500.0, false);
        self.mid_a2.set_butterworth(sr, 3_500.0, false);
        self.hi_a1.set_butterworth(sr, 3_500.0, true);
        self.hi_a2.set_butterworth(sr, 3_500.0, true);
        self.reset();
    }

    pub fn reset(&mut self) {
        self.low_a1.reset();
        self.low_a2.reset();
        self.hp_a1.reset();
        self.hp_a2.reset();
        self.mid_a1.reset();
        self.mid_a2.reset();
        self.hi_a1.reset();
        self.hi_a2.reset();
    }

    #[inline]
    pub fn process_sample(&mut self, l: f64, r: f64, gains: [f64; 3]) -> [f64; 2] {
        let is_unity = (gains[0] - 1.0).abs() < 1e-6
            && (gains[1] - 1.0).abs() < 1e-6
            && (gains[2] - 1.0).abs() < 1e-6;
        if is_unity {
            return [l, r];
        }
        let mut out = [0.0f64; 2];
        let inputs = [l, r];
        for ch in 0..2 {
            let x = inputs[ch];
            let lo = self.low_a2.process(ch, self.low_a1.process(ch, x));
            let hp250 = self.hp_a2.process(ch, self.hp_a1.process(ch, x));
            let mid = self.mid_a2.process(ch, self.mid_a1.process(ch, hp250));
            let hi = self.hi_a2.process(ch, self.hi_a1.process(ch, hp250));
            out[ch] = lo * gains[0] + mid * gains[1] + hi * gains[2];
        }
        out
    }
}

#[derive(Clone, Copy, Debug, Default)]
pub struct DeckBeatInfo {
    pub bpm: f64,
    pub first_beat_ms: f64,
    pub strength: f64,
    pub silence_start_ms: u64,
    pub silence_end_ms: u64,
    pub duration_ms: u64,
}

#[derive(Clone, Copy, Debug)]
pub struct BeatmatchPlan {
    pub use_smart_dj: bool,
    pub matched_bpm: f64,
    pub tempo_ratio: f64,
    pub in_cue_ms: u64,
}

/// Evaluates whether two decks qualify for Beatmatched Smart DJ Mix within ±12% tempo range
/// and ±8% pitch-safe varispeed cap. Otherwise degrades gracefully to Smooth Crossfade.
pub fn plan_beatmatch(out_info: DeckBeatInfo, in_info: DeckBeatInfo, mode: MixMode) -> BeatmatchPlan {
    let base_cue = in_info.silence_start_ms.min(20_000);
    if mode != MixMode::SmartDjMix
        || out_info.strength < 0.25
        || in_info.strength < 0.25
        || out_info.bpm < 65.0
        || out_info.bpm > 185.0
        || in_info.bpm < 65.0
        || in_info.bpm > 185.0
    {
        return BeatmatchPlan {
            use_smart_dj: false,
            matched_bpm: if out_info.bpm > 0.0 { out_info.bpm } else { in_info.bpm },
            tempo_ratio: 1.0,
            in_cue_ms: base_cue,
        };
    }

    // Check octave relationships (e.g. 85 BPM vs 170 BPM) before falling back.
    let candidates = [in_info.bpm, in_info.bpm * 0.5, in_info.bpm * 2.0];
    let mut best_in_bpm = in_info.bpm;
    let mut best_rel_diff = ((in_info.bpm - out_info.bpm) / out_info.bpm).abs();
    for &c in &candidates[1..] {
        if (65.0..=185.0).contains(&c) {
            let d = ((c - out_info.bpm) / out_info.bpm).abs();
            if d < best_rel_diff {
                best_rel_diff = d;
                best_in_bpm = c;
            }
        }
    }

    if best_rel_diff > 0.12 {
        return BeatmatchPlan {
            use_smart_dj: false,
            matched_bpm: out_info.bpm,
            tempo_ratio: 1.0,
            in_cue_ms: base_cue,
        };
    }

    let ratio = (out_info.bpm / best_in_bpm).clamp(0.92, 1.08);
    // Align incoming track to its first audible beat past leading dead silence.
    let beat_period = 60_000.0 / best_in_bpm;
    let mut cue = in_info.first_beat_ms.max(0.0);
    while cue + 50.0 < base_cue as f64 && cue + beat_period < 20_000.0 {
        cue += beat_period;
    }

    BeatmatchPlan {
        use_smart_dj: true,
        matched_bpm: out_info.bpm,
        tempo_ratio: ratio,
        in_cue_ms: cue.round().max(0.0) as u64,
    }
}

#[derive(Clone, Debug)]
pub struct MixProgress {
    pub active: bool,
    pub outgoing_deck: usize, // 0 or 1
    pub incoming_deck: usize,
    pub mode: MixMode,
    pub smart_dj_active: bool,
    pub beatmatched: bool,
    pub matched_bpm: f64,
    pub total_frames: u64,
    pub elapsed_frames: u64,
    pub tempo_ratio: f64,
    pub restoring_tempo: bool,
    pub restore_frames: u64,
    pub restore_elapsed: u64,
    pub bass_swapped: bool,
}

impl MixProgress {
    pub fn idle() -> Self {
        Self {
            active: false,
            outgoing_deck: 0,
            incoming_deck: 1,
            mode: MixMode::SmartDjMix,
            smart_dj_active: false,
            beatmatched: false,
            matched_bpm: 0.0,
            total_frames: 0,
            elapsed_frames: 0,
            tempo_ratio: 1.0,
            restoring_tempo: false,
            restore_frames: 0,
            restore_elapsed: 0,
            bass_swapped: false,
        }
    }

    #[inline]
    pub fn progress(&self) -> f64 {
        if self.total_frames == 0 {
            1.0
        } else {
            (self.elapsed_frames as f64 / self.total_frames as f64).clamp(0.0, 1.0)
        }
    }

    /// Computes equal-power blend gains + 3-band DJ bass-swap isolator curves for outgoing & incoming decks.
    #[inline]
    pub fn compute_gains(&self) -> (f64, [f64; 3], f64, [f64; 3]) {
        if !self.active {
            return (1.0, [1.0; 3], 1.0, [1.0; 3]);
        }
        let p = self.progress();
        if !self.smart_dj_active {
            let angle = p * std::f64::consts::FRAC_PI_2;
            return (angle.cos(), [1.0; 3], angle.sin(), [1.0; 3]);
        }

        // Smart DJ Mix:
        // Phase 1 (0.00..0.42): Incoming highs/mids rise smoothly, outgoing holds groove, incoming bass stays suppressed (0.0).
        // Phase 2 (0.42..0.58): Bar-boundary 3-band bass swap (outgoing low 1.0 -> 0.0, incoming low 0.0 -> 1.0).
        // Phase 3 (0.58..1.00): Incoming dominates, outgoing mids/highs glide down cleanly.
        let in_mid_hi = ((p / 0.58).clamp(0.0, 1.0) * std::f64::consts::FRAC_PI_2).sin();
        let out_mid_hi = if p < 0.42 {
            1.0 - 0.12 * (p / 0.42)
        } else {
            let t = ((p - 0.42) / 0.58).clamp(0.0, 1.0);
            (t * std::f64::consts::FRAC_PI_2).cos() * 0.88
        };
        let (out_low, in_low) = if p < 0.42 {
            (1.0, 0.0)
        } else if p <= 0.58 {
            let b = ((p - 0.42) / 0.16).clamp(0.0, 1.0);
            let angle = b * std::f64::consts::FRAC_PI_2;
            (angle.cos(), angle.sin())
        } else {
            (0.0, 1.0)
        };
        (
            1.0,
            [out_low, out_mid_hi, out_mid_hi],
            1.0,
            [in_low, in_mid_hi, in_mid_hi],
        )
    }
}
