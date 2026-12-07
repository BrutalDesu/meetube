use std::sync::atomic::{AtomicBool, Ordering};

const HOP_MS: usize = 10;
const MIN_BPM: f64 = 70.0;
const MAX_BPM: f64 = 180.0;

static GLOBAL_BEATS_ACTIVE: AtomicBool = AtomicBool::new(true);

#[inline]
pub fn set_global_beats_active(active: bool) {
    GLOBAL_BEATS_ACTIVE.store(active, Ordering::Relaxed);
}

#[inline]
pub fn is_global_beats_active() -> bool {
    GLOBAL_BEATS_ACTIVE.load(Ordering::Relaxed)
}

const MAX_ONSET_FRAMES: usize = 4500;
const REANALYZE_STRIDE: usize = 1200;

pub struct OnsetsTracker {
    hop: usize,
    low_alpha: f32,
    low_pass: f32,
    sum: f64,
    low_sum: f64,
    count: usize,
    prev: Option<f64>,
    prev_low: f64,
    active: bool,
    pub values: Vec<f32>,
    pub low: Vec<f32>,
    pub level: Vec<f32>,
    cached_len: usize,
    cached_result: Option<BeatGridResult>,
}

#[derive(Clone)]
pub struct BeatGridResult {
    pub period_ms: f64,
    pub first_ms: f64,
    pub strength: f64,
    pub levels: Vec<f64>,
}

impl OnsetsTracker {
    pub fn new(sample_rate: i32) -> Self {
        let sr = sample_rate.max(1) as f64;
        Self {
            hop: ((sample_rate.max(1) as usize * HOP_MS) / 1000).max(1),
            low_alpha: (1.0 - (-2.0 * std::f64::consts::PI * 150.0 / sr).exp()) as f32,
            low_pass: 0.0,
            sum: 0.0,
            low_sum: 0.0,
            count: 0,
            prev: None,
            prev_low: 0.0,
            active: true,
            values: Vec::with_capacity(4096),
            low: Vec::with_capacity(4096),
            level: Vec::with_capacity(4096),
            cached_len: 0,
            cached_result: None,
        }
    }

    pub fn set_active(&mut self, active: bool) {
        self.active = active;
    }

    #[inline]
    pub fn is_active(&self) -> bool {
        self.active && is_global_beats_active()
    }

    #[inline]
    fn push_sample(&mut self, sample: f32) {
        self.low_pass += self.low_alpha * (sample - self.low_pass);
        self.sum += (sample as f64) * (sample as f64);
        self.low_sum += (self.low_pass as f64) * (self.low_pass as f64);
        self.count += 1;
        if self.count < self.hop {
            return;
        }
        let inv_count = 1.0 / (self.count as f64);
        let level = (self.sum * inv_count + 1e-7).ln();
        let low = (self.low_sum * inv_count + 1e-7).ln();
        if self.values.len() >= MAX_ONSET_FRAMES {
            return;
        }
        if let Some(prev) = self.prev {
            let lo_onset = (low - self.prev_low).max(0.0) as f32;
            let all_onset = (level - prev).max(0.0) as f32 + lo_onset;
            self.low.push(lo_onset);
            self.level.push(level as f32);
            self.values.push(all_onset);
        }
        self.prev = Some(level);
        self.prev_low = low;
        self.sum = 0.0;
        self.low_sum = 0.0;
        self.count = 0;
    }

    pub fn feed_f32(&mut self, samples: &[f32]) {
        if !self.is_active() || self.values.len() >= MAX_ONSET_FRAMES {
            return;
        }
        for &s in samples {
            self.push_sample(s);
            if self.values.len() >= MAX_ONSET_FRAMES {
                break;
            }
        }
    }

    pub fn feed_i16_bytes(&mut self, bytes: &[u8], channels: usize) {
        if !self.is_active() || self.values.len() >= MAX_ONSET_FRAMES {
            return;
        }
        let ch = channels.max(1);
        let frame_bytes = ch * 2;
        let scale = 1.0 / (32768.0 * ch as f32);
        let mut offset = 0usize;
        while offset + frame_bytes <= bytes.len() {
            let mut sum = 0i32;
            for c in 0..ch {
                let idx = offset + c * 2;
                let s = i16::from_le_bytes([bytes[idx], bytes[idx + 1]]);
                sum += s as i32;
            }
            self.push_sample(sum as f32 * scale);
            if self.values.len() >= MAX_ONSET_FRAMES {
                break;
            }
            offset += frame_bytes;
        }
    }

    pub fn analyze(&self, first_ms: f64) -> Option<BeatGridResult> {
        if !self.is_active() {
            return None;
        }
        analyze_slices(&self.values, &self.low, &self.level, first_ms)
    }

    /// Cached O(1) beat analysis capped at 45s of onsets so frequent UI/mix polls never stall
    /// the main UI thread or hold the onset lock against audio feeders.
    pub fn analyze_cached(&mut self, first_ms: f64) -> Option<BeatGridResult> {
        if !self.is_active() {
            return None;
        }
        let n = self.values.len().min(self.low.len()).min(self.level.len());
        if n < 1000 {
            return None;
        }
        if let Some(ref res) = self.cached_result {
            if self.cached_len >= MAX_ONSET_FRAMES || n < self.cached_len + REANALYZE_STRIDE {
                return Some(res.clone());
            }
        }
        let capped = n.min(MAX_ONSET_FRAMES);
        let res = analyze_slices(
            &self.values[..capped],
            &self.low[..capped],
            &self.level[..capped],
            first_ms,
        );
        self.cached_len = n;
        self.cached_result = res.clone();
        res
    }
}

#[inline]
fn parabola(left: f64, mid: f64, right: f64) -> f64 {
    let d = left - 2.0 * mid + right;
    if d < 0.0 {
        (0.5 * (left - right) / d).clamp(-0.5, 0.5)
    } else {
        0.0
    }
}

pub fn analyze_slices(
    raw: &[f32],
    low: &[f32],
    level: &[f32],
    first_ms: f64,
) -> Option<BeatGridResult> {
    let n = raw.len().min(low.len()).min(level.len());
    if n < 1000 {
        return None;
    }

    let mut o = vec![0.0f32; n];
    let w = 50usize;
    let mut run = 0.0f64;
    for i in 0..n.min(w) {
        run += raw[i] as f64;
    }
    let mut total = 0.0f64;
    for i in 0..n {
        if i + w < n {
            run += raw[i + w] as f64;
        }
        if i >= w + 1 {
            run -= raw[i - w - 1] as f64;
        }
        let hi = (n - 1).min(i + w);
        let lo = i.saturating_sub(w);
        let count = (hi - lo + 1) as f64;
        let val = ((raw[i] as f64) - run / count).max(0.0) as f32;
        o[i] = val;
        total += val as f64;
    }
    if total <= 0.0 {
        return None;
    }

    let min_lag = (60_000.0 / MAX_BPM / HOP_MS as f64).floor() as usize;
    let max_lag = (60_000.0 / MIN_BPM / HOP_MS as f64).ceil() as usize;
    let ac_len = (2 * max_lag + 3).min(n);
    let mut ac = vec![0.0f64; ac_len];
    for lag in (min_lag.saturating_sub(1))..ac_len {
        let mut s = 0.0f64;
        for i in lag..n {
            s += (o[i] as f64) * (o[i - lag] as f64);
        }
        ac[lag] = s / ((n - lag).max(1) as f64);
    }

    let mut score = vec![0.0f64; max_lag + 2];
    let mut best: isize = -1;
    let ln2 = 2.0f64.ln();
    for lag in (min_lag.saturating_sub(1))..=(max_lag + 1).min(score.len().saturating_sub(1)) {
        if lag == 0 || lag >= ac.len() {
            continue;
        }
        let bpm = 60_000.0 / ((lag * HOP_MS) as f64);
        let octaves = (bpm / 120.0).ln() / ln2;
        let harmonic = ac.get(2 * lag).copied().unwrap_or(0.0);
        score[lag] = (ac[lag] + 0.5 * harmonic) * (-0.5 * octaves * octaves).exp();
        if lag >= min_lag && lag <= max_lag && (best < 0 || score[lag] > score[best as usize]) {
            best = lag as isize;
        }
    }
    if best < 1 {
        return None;
    }
    let best_u = (best as usize).clamp(1, score.len().saturating_sub(2));
    let mut period = best_u as f64 + parabola(score[best_u - 1], score[best_u], score[best_u + 1]);
    if !period.is_finite() || period < 2.0 {
        return None;
    }

    let mut best_phase = 0.0f64;
    let mut best_sum = -1.0f64;
    let mut all_sums = 0.0f64;
    let phases = (period.ceil() as usize).max(1);
    for phase in 0..phases {
        let mut s = 0.0f64;
        let mut t = phase as f64;
        while t < n as f64 {
            let idx = (t.round().max(0.0) as usize).min(n - 1);
            s += o.get(idx).copied().unwrap_or(0.0) as f64;
            t += period;
        }
        all_sums += s;
        if s > best_sum {
            best_sum = s;
            best_phase = phase as f64;
        }
    }
    let strength = if all_sums > 0.0 {
        best_sum / (all_sums / phases as f64)
    } else {
        0.0
    };

    let mut sw = 0.0f64;
    let mut sk = 0.0f64;
    let mut sj = 0.0f64;
    let mut skk = 0.0f64;
    let mut skj = 0.0f64;
    let mut k = 0usize;
    while best_phase + (k as f64) * period < n as f64 {
        let center = best_phase + (k as f64) * period;
        let from = 1isize.max((center - period / 6.0).round() as isize) as usize;
        let to = ((n as isize) - 2).min((center + period / 6.0).round() as isize);
        if to >= from as isize && (to as usize) + 1 < n {
            let to_u = (to as usize).min(n - 2);
            let mut peak = from.min(to_u);
            for j in (from + 1)..=to_u {
                if o.get(j).copied().unwrap_or(0.0) > o.get(peak).copied().unwrap_or(0.0) {
                    peak = j;
                }
            }
            let p_val = o.get(peak).copied().unwrap_or(0.0);
            if p_val > 0.0 && peak >= 1 && peak + 1 < n {
                let j_ref = peak as f64 + parabola(o[peak - 1] as f64, p_val as f64, o[peak + 1] as f64);
                let wk = p_val as f64;
                let kf = k as f64;
                sw += wk;
                sk += wk * kf;
                sj += wk * j_ref;
                skk += wk * kf * kf;
                skj += wk * kf * j_ref;
            }
        }
        k += 1;
    }
    let denom = sw * skk - sk * sk;
    if denom > 0.0 && sw > 0.0 {
        let slope = (sw * skj - sk * sj) / denom;
        if slope.is_finite() && (slope / period - 1.0).abs() < 0.03 && slope >= 2.0 {
            let cand_phase = (sj - slope * sk) / sw;
            if cand_phase.is_finite() {
                period = slope;
                best_phase = cand_phase;
            }
        }
    }

    let mut bar = [0.0f64; 4];
    let mut kb = 0usize;
    while best_phase + (kb as f64) * period < n as f64 {
        let pos = best_phase + (kb as f64) * period;
        if pos >= -2.0 && pos.is_finite() {
            let at = pos.round() as isize;
            let j_lo = 0isize.max(at - 2).min((n as isize) - 1) as usize;
            let j_hi = 0isize.max(((n as isize) - 1).min(at + 2)) as usize;
            if j_lo <= j_hi {
                let mut peak = 0.0f32;
                if let Some(win) = low.get(j_lo..=j_hi) {
                    for &v in win {
                        peak = peak.max(v);
                    }
                }
                bar[kb % 4] += peak as f64;
            }
        }
        kb += 1;
    }
    let mut down = 0usize;
    for r in 1..4 {
        if bar[r] > bar[down] {
            down = r;
        }
    }
    let first = best_phase + (down as f64) * period;

    let beats = (((n as f64) - first) / period).floor().max(0.0).min(8192.0) as usize;
    let mut levels = Vec::with_capacity(beats);
    for b in 0..beats {
        let f_pos = (first + (b as f64) * period).round();
        let t_pos = (first + ((b + 1) as f64) * period).round();
        let from = (0isize.max(f_pos as isize) as usize).min(n);
        let to = ((n as isize).min(t_pos as isize).max(0) as usize).min(n);
        let mut power = 0.0f64;
        if from < to {
            if let Some(win) = level.get(from..to) {
                for &v in win {
                    power += (v as f64).exp();
                }
            }
        }
        levels.push(if to > from && power > 0.0 {
            (power / ((to - from) as f64)).ln()
        } else {
            -16.0
        });
    }

    Some(BeatGridResult {
        period_ms: period * HOP_MS as f64,
        first_ms: first_ms + (first + 1.0) * HOP_MS as f64,
        strength,
        levels,
    })
}
