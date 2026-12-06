use crate::hrtf_tables::{
    BASS_GAIN, HRTF_TAPS, MID_44100, MID_48000, SIDE_44100, SIDE_48000, TAPS_L_MS, TAPS_R_MS,
    TAP_GAINS,
};

pub struct SpatialProcessor {
    surround: bool,
    wet: f32,
    bass_wet: f32,
    wide_wet: f32,
    delay_l: Vec<f32>,
    delay_r: Vec<f32>,
    delay_pos: usize,
    feed_l: f32,
    feed_r: f32,
    limit: f32,
    hold: i32,
    hold_samples: i32,
    release: f32,
    glide: f32,
    bass_coef: f32,
    low_coef: f32,
    room_coef: f32,
    side_low: f32,
    bass_low: f32,
    room_low: f32,
    use_44100: bool,
    mid_ring: [f32; 2 * HRTF_TAPS],
    side_ring: [f32; 2 * HRTF_TAPS],
    ring_pos: usize,
    history: Vec<f32>,
    history_pos: usize,
    taps_l: [usize; 4],
    taps_r: [usize; 4],
    scratch_in: Vec<f32>,
    scratch_out: Vec<f32>,
}

impl SpatialProcessor {
    pub fn new() -> Self {
        let mut s = Self {
            surround: false,
            wet: 0.0,
            bass_wet: 0.0,
            wide_wet: 0.0,
            delay_l: vec![0.0; 1],
            delay_r: vec![0.0; 1],
            delay_pos: 0,
            feed_l: 0.0,
            feed_r: 0.0,
            limit: 1.0,
            hold: 0,
            hold_samples: 0,
            release: 0.0,
            glide: 0.0,
            bass_coef: 0.0,
            low_coef: 0.0,
            room_coef: 0.0,
            side_low: 0.0,
            bass_low: 0.0,
            room_low: 0.0,
            use_44100: false,
            mid_ring: [0.0; 2 * HRTF_TAPS],
            side_ring: [0.0; 2 * HRTF_TAPS],
            ring_pos: 0,
            history: vec![0.0; 1],
            history_pos: 0,
            taps_l: [0; 4],
            taps_r: [0; 4],
            scratch_in: Vec::with_capacity(4096),
            scratch_out: Vec::with_capacity(4096 * 3),
        };
        s.configure(48_000, false);
        s
    }

    #[inline]
    fn one_pole(rate: f64, hz: f64) -> f32 {
        (-2.0 * std::f64::consts::PI * hz / rate).exp() as f32
    }

    pub fn configure(&mut self, sample_rate: i32, surround: bool) {
        let rate = sample_rate.max(8_000) as f64;
        self.surround = surround;
        self.glide = (1.0 - (-1.0 / (0.05 * rate)).exp()) as f32;
        self.bass_coef = Self::one_pole(rate, 200.0);
        self.low_coef = Self::one_pole(rate, 110.0);
        self.room_coef = Self::one_pole(rate, 4000.0);
        self.use_44100 = sample_rate == 44_100;
        self.mid_ring.fill(0.0);
        self.side_ring.fill(0.0);
        self.ring_pos = 0;
        for i in 0..4 {
            self.taps_l[i] = ((TAPS_L_MS[i] / 1000.0) * rate as f32).round() as usize;
            self.taps_r[i] = ((TAPS_R_MS[i] / 1000.0) * rate as f32).round() as usize;
        }
        let hist_len = self.taps_r[3] + 1;
        self.history.clear();
        self.history.resize(hist_len, 0.0);
        self.history_pos = 0;
        self.side_low = 0.0;
        self.bass_low = 0.0;
        self.room_low = 0.0;
        let delay_len = (0.015 * rate as f32).round().max(1.0) as usize;
        self.delay_l.clear();
        self.delay_l.resize(delay_len, 0.0);
        self.delay_r.clear();
        self.delay_r.resize(delay_len, 0.0);
        self.delay_pos = 0;
        self.feed_l = 0.0;
        self.feed_r = 0.0;
        self.limit = 1.0;
        self.hold = 0;
        self.hold_samples = (0.03 * rate as f32).round() as i32;
        self.release = (1.0 - (-1.0 / (0.15 * rate)).exp()) as f32;
    }

    pub fn reset(&mut self) {
        self.wet = 0.0;
        self.bass_wet = 0.0;
        self.wide_wet = 0.0;
        self.surround = false;
    }

    #[inline]
    pub fn soft(x: f32) -> f32 {
        let a = x.abs();
        if a <= 0.9 {
            return x;
        }
        let over = a - 0.9;
        let y = 0.9 + over / (1.0 + over * 10.0);
        if x < 0.0 {
            -y
        } else {
            y
        }
    }

    /// Processes stereo input slice into stereo (`out_channels=2`) or 5.1 (`out_channels=6`) float samples.
    /// Returns output samples written.
    pub fn process_f32(
        &mut self,
        input: &[f32],
        output: &mut [f32],
        amount_goal: f32,
        bass_goal: f32,
        wide_goal: f32,
        music_playing: bool,
    ) -> usize {
        let frames = input.len() / 2;
        if frames == 0 {
            return 0;
        }
        let goal = if music_playing {
            amount_goal.max(0.0)
        } else {
            0.0
        };
        let b_goal = if music_playing { bass_goal } else { 0.0 };
        let w_goal = if music_playing { wide_goal } else { 0.0 };

        let out_stride = if self.surround { 6 } else { 2 };
        let needed = frames * out_stride;
        if output.len() < needed {
            return 0;
        }

        if goal == 0.0
            && self.wet < 1e-4
            && b_goal == 0.0
            && self.bass_wet < 1e-4
            && w_goal == 0.0
            && self.wide_wet < 1e-4
        {
            self.wet = 0.0;
            self.bass_wet = 0.0;
            self.wide_wet = 0.0;
            if !self.surround {
                output[..needed].copy_from_slice(&input[..frames * 2]);
            } else {
                for f in 0..frames {
                    let o = f * 6;
                    output[o] = input[f * 2];
                    output[o + 1] = input[f * 2 + 1];
                    output[o + 2] = 0.0;
                    output[o + 3] = 0.0;
                    output[o + 4] = 0.0;
                    output[o + 5] = 0.0;
                }
            }
            return needed;
        }

        let mid_taps = if self.use_44100 {
            &MID_44100
        } else {
            &MID_48000
        };
        let side_taps = if self.use_44100 {
            &SIDE_44100
        } else {
            &SIDE_48000
        };
        let hist_len = self.history.len();
        let delay_len = self.delay_l.len();

        for f in 0..frames {
            self.wet += (goal - self.wet) * self.glide;
            self.bass_wet += (b_goal - self.bass_wet) * self.glide;
            let w = self.wet;
            let mut l = input[f * 2];
            let mut r = input[f * 2 + 1];

            // Wide crossfeed
            self.wide_wet += (w_goal - self.wide_wet) * self.glide;
            let dp = self.delay_pos;
            self.feed_l += 0.3 * (self.delay_r[dp] - self.feed_l);
            self.feed_r += 0.3 * (self.delay_l[dp] - self.feed_r);
            self.delay_l[dp] = l;
            self.delay_r[dp] = r;
            self.delay_pos = if dp + 1 == delay_len { 0 } else { dp + 1 };
            if self.wide_wet > 0.0 {
                let m = (l + r) * 0.5;
                let s = (l - r) * 1.25;
                l += ((m + s + 0.2 * self.feed_l) * 0.82 - l) * self.wide_wet;
                r += ((m - s + 0.2 * self.feed_r) * 0.82 - r) * self.wide_wet;
            }

            // Stereo widening above bass cutoff
            let mut mid = (l + r) * 0.5;
            let side = (l - r) * 0.5;
            self.side_low = side + (self.side_low - side) * self.bass_coef;
            let mut wide = self.side_low + (side - self.side_low) * (1.0 + 0.9 * w);

            // MIT KEMAR HRTF FIR convolution via doubled contiguous ring window
            let rp = self.ring_pos;
            self.mid_ring[rp] = mid;
            self.mid_ring[rp + HRTF_TAPS] = mid;
            self.side_ring[rp] = wide;
            self.side_ring[rp + HRTF_TAPS] = wide;
            let head = if self.surround {
                0.0
            } else {
                (2.0 * w).min(1.0)
            };
            if head > 0.0 {
                let mut hm = 0.0f32;
                let mut hs = 0.0f32;
                let base = rp + HRTF_TAPS;
                for k in 0..HRTF_TAPS {
                    let idx = base - k;
                    hm += mid_taps[k] * self.mid_ring[idx];
                    hs += side_taps[k] * self.side_ring[idx];
                }
                mid += (hm - mid) * head;
                wide += (hs - wide) * head;
            }
            self.ring_pos = if rp + 1 == HRTF_TAPS { 0 } else { rp + 1 };

            // Cinema bass boost
            self.bass_low = mid + (self.bass_low - mid) * self.low_coef;
            mid += self.bass_low * BASS_GAIN * self.bass_wet;

            // Early reflections room
            self.room_low = mid + (self.room_low - mid) * self.room_coef;
            let hp = self.history_pos;
            self.history[hp] = self.room_low;
            let mut room_l = 0.0f32;
            let mut room_r = 0.0f32;
            for t in 0..4 {
                let il = if hp >= self.taps_l[t] {
                    hp - self.taps_l[t]
                } else {
                    hp + hist_len - self.taps_l[t]
                };
                let ir = if hp >= self.taps_r[t] {
                    hp - self.taps_r[t]
                } else {
                    hp + hist_len - self.taps_r[t]
                };
                room_l += self.history[il] * TAP_GAINS[t];
                room_r += self.history[ir] * TAP_GAINS[t];
            }
            self.history_pos = if hp + 1 == hist_len { 0 } else { hp + 1 };

            let level = 1.0 / (1.0 + 0.3 * w + 0.3 * self.bass_wet);
            if self.surround {
                let o = f * 6;
                output[o] = Self::soft((mid * 0.65 + wide) * level);
                output[o + 1] = Self::soft((mid * 0.65 - wide) * level);
                output[o + 2] = Self::soft(mid * 0.5 * level);
                output[o + 3] = 0.0;
                output[o + 4] = Self::soft(room_l * 0.9 * w * level);
                output[o + 5] = Self::soft(room_r * 0.9 * w * level);
            } else {
                let out_l = (mid + wide + room_l * 0.6 * w) * level;
                let out_r = (mid - wide + room_r * 0.6 * w) * level;
                let peak = out_l.abs().max(out_r.abs()) * self.limit;
                if self.wide_wet > 0.0 && peak > 0.9 {
                    self.limit *= 0.9 / peak;
                    self.hold = self.hold_samples;
                } else if self.hold > 0 {
                    self.hold -= 1;
                } else {
                    self.limit += (1.0 - self.limit) * self.release;
                }
                let o = f * 2;
                output[o] = Self::soft(out_l * self.limit);
                output[o + 1] = Self::soft(out_r * self.limit);
            }
        }
        needed
    }

    /// Processes a single stereo sample in the 64-bit dual-deck master DSP bus without premature
    /// output clipping (the master bus applies LUFS normalization and soft limiting downstream).
    #[inline]
    pub fn process_stereo_f64(
        &mut self,
        l_in: f64,
        r_in: f64,
        amount_goal: f32,
        bass_goal: f32,
        wide_goal: f32,
        music_playing: bool,
    ) -> [f64; 2] {
        let goal = if music_playing { amount_goal.max(0.0) } else { 0.0 };
        let b_goal = if music_playing { bass_goal } else { 0.0 };
        let w_goal = if music_playing { wide_goal } else { 0.0 };
        if goal == 0.0
            && self.wet < 1e-4
            && b_goal == 0.0
            && self.bass_wet < 1e-4
            && w_goal == 0.0
            && self.wide_wet < 1e-4
        {
            self.wet = 0.0;
            self.bass_wet = 0.0;
            self.wide_wet = 0.0;
            return [l_in, r_in];
        }

        self.wet += (goal - self.wet) * self.glide;
        self.bass_wet += (b_goal - self.bass_wet) * self.glide;
        self.wide_wet += (w_goal - self.wide_wet) * self.glide;

        let mid_taps = if self.use_44100 { &MID_44100 } else { &MID_48000 };
        let side_taps = if self.use_44100 { &SIDE_44100 } else { &SIDE_48000 };
        let delay_len = self.delay_l.len().max(1);
        let hist_len = self.history.len().max(1);

        let w = self.wet;
        let mut l = l_in as f32;
        let mut r = r_in as f32;

        let dp = self.delay_pos % delay_len;
        self.feed_l += 0.3 * (self.delay_r[dp] - self.feed_l);
        self.feed_r += 0.3 * (self.delay_l[dp] - self.feed_r);
        self.delay_l[dp] = l;
        self.delay_r[dp] = r;
        self.delay_pos = if dp + 1 >= delay_len { 0 } else { dp + 1 };
        if self.wide_wet > 0.0 {
            let m = (l + r) * 0.5;
            let s = (l - r) * 1.25;
            l += ((m + s + 0.2 * self.feed_l) * 0.82 - l) * self.wide_wet;
            r += ((m - s + 0.2 * self.feed_r) * 0.82 - r) * self.wide_wet;
        }

        let mut mid = (l + r) * 0.5;
        let side = (l - r) * 0.5;
        self.side_low = side + (self.side_low - side) * self.bass_coef;
        let mut wide = self.side_low + (side - self.side_low) * (1.0 + 0.9 * w);

        let rp = self.ring_pos % HRTF_TAPS;
        self.mid_ring[rp] = mid;
        self.mid_ring[rp + HRTF_TAPS] = mid;
        self.side_ring[rp] = wide;
        self.side_ring[rp + HRTF_TAPS] = wide;
        let head = (2.0 * w).min(1.0);
        if head > 0.0 {
            let mut hm = 0.0f32;
            let mut hs = 0.0f32;
            let base = rp + HRTF_TAPS;
            for k in 0..HRTF_TAPS {
                let idx = base - k;
                hm += mid_taps[k] * self.mid_ring[idx];
                hs += side_taps[k] * self.side_ring[idx];
            }
            mid += (hm - mid) * head;
            wide += (hs - wide) * head;
        }
        self.ring_pos = if rp + 1 >= HRTF_TAPS { 0 } else { rp + 1 };

        self.bass_low = mid + (self.bass_low - mid) * self.low_coef;
        mid += self.bass_low * BASS_GAIN * self.bass_wet;

        self.room_low = mid + (self.room_low - mid) * self.room_coef;
        let hp = self.history_pos % hist_len;
        self.history[hp] = self.room_low;
        let mut room_l = 0.0f32;
        let mut room_r = 0.0f32;
        for t in 0..4 {
            let il = if hp >= self.taps_l[t] { hp - self.taps_l[t] } else { hp + hist_len - self.taps_l[t] };
            let ir = if hp >= self.taps_r[t] { hp - self.taps_r[t] } else { hp + hist_len - self.taps_r[t] };
            room_l += self.history[il] * TAP_GAINS[t];
            room_r += self.history[ir] * TAP_GAINS[t];
        }
        self.history_pos = if hp + 1 >= hist_len { 0 } else { hp + 1 };

        let level = 1.0 / (1.0 + 0.3 * w + 0.3 * self.bass_wet);
        let out_l = (mid + wide + room_l * 0.6 * w) * level;
        let out_r = (mid - wide + room_r * 0.6 * w) * level;
        [out_l as f64, out_r as f64]
    }

    pub fn process_f32_bytes(
        &mut self,
        input_bytes: &[u8],
        output_bytes: &mut [u8],
        amount_goal: f32,
        bass_goal: f32,
        wide_goal: f32,
        music_playing: bool,
    ) -> usize {
        let frames = input_bytes.len() / 8;
        if frames == 0 {
            return 0;
        }
        let in_samples = frames * 2;
        let out_stride = if self.surround { 6 } else { 2 };
        let out_samples = frames * out_stride;
        if output_bytes.len() < out_samples * 4 {
            return 0;
        }
        let mut in_buf = std::mem::take(&mut self.scratch_in);
        let mut out_buf = std::mem::take(&mut self.scratch_out);
        in_buf.resize(in_samples, 0.0);
        out_buf.resize(out_samples, 0.0);
        for (i, dst) in in_buf.iter_mut().enumerate() {
            let b = &input_bytes[i * 4..i * 4 + 4];
            *dst = f32::from_le_bytes([b[0], b[1], b[2], b[3]]);
        }
        let written = self.process_f32(
            &in_buf,
            &mut out_buf,
            amount_goal,
            bass_goal,
            wide_goal,
            music_playing,
        );
        for (i, &sample) in out_buf[..written].iter().enumerate() {
            let b = sample.to_le_bytes();
            output_bytes[i * 4..i * 4 + 4].copy_from_slice(&b);
        }
        self.scratch_in = in_buf;
        self.scratch_out = out_buf;
        written * 4
    }

    pub fn process_i16_bytes(
        &mut self,
        input_bytes: &[u8],
        output_bytes: &mut [u8],
        amount_goal: f32,
        bass_goal: f32,
        wide_goal: f32,
        music_playing: bool,
    ) -> usize {
        let frames = input_bytes.len() / 4;
        if frames == 0 {
            return 0;
        }
        let in_samples = frames * 2;
        let out_stride = if self.surround { 6 } else { 2 };
        let out_samples = frames * out_stride;
        if output_bytes.len() < out_samples * 2 {
            return 0;
        }
        let mut in_buf = std::mem::take(&mut self.scratch_in);
        let mut out_buf = std::mem::take(&mut self.scratch_out);
        in_buf.resize(in_samples, 0.0);
        out_buf.resize(out_samples, 0.0);
        for (i, dst) in in_buf.iter_mut().enumerate() {
            let s = i16::from_le_bytes([input_bytes[i * 2], input_bytes[i * 2 + 1]]);
            *dst = s as f32 / 32768.0;
        }
        let written = self.process_f32(
            &in_buf,
            &mut out_buf,
            amount_goal,
            bass_goal,
            wide_goal,
            music_playing,
        );
        for (i, &sample) in out_buf[..written].iter().enumerate() {
            let scaled = (sample * 32767.0).round().clamp(-32768.0, 32767.0) as i16;
            let b = scaled.to_le_bytes();
            output_bytes[i * 2] = b[0];
            output_bytes[i * 2 + 1] = b[1];
        }
        self.scratch_in = in_buf;
        self.scratch_out = out_buf;
        written * 2
    }
}
