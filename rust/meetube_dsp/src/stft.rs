use std::sync::OnceLock;

pub const NFFT: usize = 6144;
pub const HOP: usize = 1024;
pub const DIMF: usize = 2048;
pub const TRIM: usize = NFFT / 2;
pub const T: usize = 256;
pub const CHUNK: usize = HOP * (T - 1);
const M: usize = NFFT / 3;

struct Tables {
    cos: [f32; NFFT],
    sin: [f32; NFFT],
    reverse: [usize; M],
    window: [f32; NFFT],
    norm: [f32; HOP],
}

static TABLES: OnceLock<Tables> = OnceLock::new();

fn tables() -> &'static Tables {
    TABLES.get_or_init(|| {
        let mut cos = [0.0f32; NFFT];
        let mut sin = [0.0f32; NFFT];
        let mut reverse = [0usize; M];
        let mut window = [0.0f32; NFFT];
        let mut norm = [0.0f32; HOP];
        let two_pi = 2.0 * std::f64::consts::PI;
        for i in 0..NFFT {
            let angle = two_pi * (i as f64) / (NFFT as f64);
            cos[i] = angle.cos() as f32;
            sin[i] = angle.sin() as f32;
            let w = (0.5 - 0.5 * angle.cos()) as f32;
            window[i] = w;
            norm[i % HOP] += w * w;
        }
        let bits = M.trailing_zeros();
        for i in 0..M {
            reverse[i] = (i as u32).reverse_bits().wrapping_shr(32 - bits) as usize;
        }
        Tables {
            cos,
            sin,
            reverse,
            window,
            norm,
        }
    })
}

pub struct FftWorkspace {
    r: [f32; NFFT],
    im: [f32; NFFT],
    frame_r: [f32; NFFT],
    frame_i: [f32; NFFT],
}

impl FftWorkspace {
    pub fn new() -> Self {
        Self {
            r: [0.0; NFFT],
            im: [0.0; NFFT],
            frame_r: [0.0; NFFT],
            frame_i: [0.0; NFFT],
        }
    }

    pub fn transform(&mut self, real: &mut [f32], imag: &mut [f32], inverse: bool) {
        if real.len() < NFFT || imag.len() < NFFT {
            return;
        }
        let t = tables();
        for group in 0..3 {
            let base = group * M;
            for i in 0..M {
                let dest = base + t.reverse[i];
                let src = 3 * i + group;
                self.r[dest] = real[src];
                self.im[dest] = imag[src];
            }
        }
        let sign: f32 = if inverse { 1.0 } else { -1.0 };

        let mut size = 2usize;
        while size <= M {
            let half = size / 2;
            let stride = NFFT / size;
            let mut start = 0usize;
            while start < NFFT {
                for j in 0..half {
                    let a = start + j;
                    let b = a + half;
                    let tw = j * stride;
                    let wr = t.cos[tw];
                    let wi = sign * t.sin[tw];
                    let rb = self.r[b];
                    let ib = self.im[b];
                    let br = wr * rb - wi * ib;
                    let bi = wr * ib + wi * rb;
                    self.r[b] = self.r[a] - br;
                    self.im[b] = self.im[a] - bi;
                    self.r[a] += br;
                    self.im[a] += bi;
                }
                start += size;
            }
            size *= 2;
        }

        let root: f32 = (3.0f64.sqrt() / 2.0) as f32;
        let scale: f32 = if inverse { 1.0 / NFFT as f32 } else { 1.0 };
        for k in 0..M {
            let b = k + M;
            let c = b + M;
            let wr1 = t.cos[k];
            let wi1 = sign * t.sin[k];
            let wr2 = t.cos[2 * k];
            let wi2 = sign * t.sin[2 * k];

            let rb = self.r[b];
            let ib = self.im[b];
            let rc = self.r[c];
            let ic = self.im[c];

            let br = wr1 * rb - wi1 * ib;
            let bi = wr1 * ib + wi1 * rb;
            let cr = wr2 * rc - wi2 * ic;
            let ci = wr2 * ic + wi2 * rc;

            let sum_r = br + cr;
            let sum_i = bi + ci;
            real[k] = scale * (self.r[k] + sum_r);
            imag[k] = scale * (self.im[k] + sum_i);

            let base_r = self.r[k] - 0.5 * sum_r;
            let base_i = self.im[k] - 0.5 * sum_i;
            let delta_r = sign * root * (bi - ci);
            let delta_i = sign * root * (br - cr);
            real[b] = scale * (base_r - delta_r);
            imag[b] = scale * (base_i + delta_i);
            real[c] = scale * (base_r + delta_r);
            imag[c] = scale * (base_i - delta_i);
        }
    }

    pub fn analyze_chunk(&mut self, segment: &[f32], input_out: &mut [f32]) {
        if segment.len() < 2 * CHUNK || input_out.len() < 4 * DIMF * T {
            return;
        }
        let t = tables();
        for frame in 0..T {
            let start = (frame as isize) * (HOP as isize) - (TRIM as isize);
            for ch in 0..2 {
                for i in 0..NFFT {
                    let mut pos = start + (i as isize);
                    if pos < 0 {
                        pos = -pos;
                    } else if pos >= CHUNK as isize {
                        pos = 2 * (CHUNK as isize) - 2 - pos;
                    }
                    self.frame_r[i] = segment[2 * (pos as usize) + ch] * t.window[i];
                }
                self.frame_i.fill(0.0);
                let mut fr = self.frame_r;
                let mut fi = self.frame_i;
                self.transform(&mut fr, &mut fi, false);
                let mut index = 2 * ch * DIMF * T + frame;
                for bin in 0..DIMF {
                    input_out[index] = fr[bin];
                    input_out[index + DIMF * T] = fi[bin];
                    index += T;
                }
            }
        }
    }

    pub fn synthesize_chunk(
        &mut self,
        segment: &[f32],
        vocals: &[f32],
        instrumental_out: &mut [f32],
        count: usize,
    ) {
        if count == 0
            || instrumental_out.len() < 2 * count
            || segment.len() < 2 * (TRIM + count)
            || vocals.len() < 4 * DIMF * T
        {
            return;
        }
        let t = tables();
        instrumental_out[..2 * count].fill(0.0);
        for frame in 0..T {
            let start = (frame as isize) * (HOP as isize) - 2 * (TRIM as isize);
            let first = 0isize.max(-start) as usize;
            let limit = (NFFT as isize).min((count as isize) - start).max(0) as usize;
            if first >= limit {
                continue;
            }
            for ch in 0..2 {
                let mut index = 2 * ch * DIMF * T + frame;
                let mut fr = [0.0f32; NFFT];
                let mut fi = [0.0f32; NFFT];
                fr[0] = vocals[index];
                fi[0] = 0.0;
                for bin in 1..DIMF {
                    index += T;
                    let re = vocals[index];
                    let im = vocals[index + DIMF * T];
                    fr[bin] = re;
                    fr[NFFT - bin] = re;
                    fi[bin] = im;
                    fi[NFFT - bin] = -im;
                }
                self.transform(&mut fr, &mut fi, true);
                let base = start as isize;
                for i in first..limit {
                    let out_idx = 2 * ((base + i as isize) as usize) + ch;
                    instrumental_out[out_idx] += fr[i] * t.window[i];
                }
            }
        }
        for i in 0..count {
            let inv_norm = 1.0 / t.norm[i % HOP];
            for ch in 0..2 {
                let pos = 2 * i + ch;
                instrumental_out[pos] = segment[2 * TRIM + pos] - instrumental_out[pos] * inv_norm;
            }
        }
    }
}
