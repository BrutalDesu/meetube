use std::cell::UnsafeCell;
use std::sync::atomic::{AtomicBool, AtomicI32, AtomicU64, AtomicUsize, Ordering};

/// Power-of-two capacity in stereo frames (~5.46 s at 48 kHz, ~2.73 s at 96 kHz).
pub const RING_CAPACITY_FRAMES: usize = 262_144;
const RING_MASK: usize = RING_CAPACITY_FRAMES - 1;

/// Lock-free single-producer single-consumer (SPSC) stereo `f32` ring buffer with fractional
/// cubic/linear resampler & varispeed cursor on the consumer side.
///
/// The producer (Symphonia decoder thread or Media3 PCM feeder JNI thread) advances `write_idx`,
/// while the consumer (real-time `AAudio` callback thread) advances `read_idx` and never allocates
/// or takes locks.
pub struct SpscRingBuffer {
    data: Box<[UnsafeCell<[f32; 2]>]>,
    write_idx: AtomicUsize,
    read_idx: AtomicUsize,
    pub source_rate: AtomicI32,
    pub flush_gen: AtomicU64,
    pub eos: AtomicBool,
    // Fractional sub-sample accumulator inside the current read_idx frame [0.0, 1.0)
    frac: UnsafeCell<f64>,
    // Track consumer generation so flushes reset fractional cursor lock-free on the RT thread
    seen_flush_gen: AtomicU64,
    // Total frames emitted/consumed scaled at nominal source rate (for accurate position_ms tracking)
    pub consumed_source_frames: AtomicU64,
    pub seek_base_frames: AtomicU64,
    // write_idx captured before stale frames are discarded. Frames pushed after request_flush()
    // at or after this cursor are preserved; older queued frames are dropped.
    flush_write_idx: AtomicUsize,
}

unsafe impl Sync for SpscRingBuffer {}
unsafe impl Send for SpscRingBuffer {}

#[inline]
fn catmull_rom(p0: f64, p1: f64, p2: f64, p3: f64, t: f64) -> f64 {
    let t2 = t * t;
    let t3 = t2 * t;
    0.5 * (2.0 * p1
        + (-p0 + p2) * t
        + (2.0 * p0 - 5.0 * p1 + 4.0 * p2 - p3) * t2
        + (-p0 + 3.0 * p1 - 3.0 * p2 + p3) * t3)
}

impl SpscRingBuffer {
    pub fn new() -> Self {
        let mut v = Vec::with_capacity(RING_CAPACITY_FRAMES);
        for _ in 0..RING_CAPACITY_FRAMES {
            v.push(UnsafeCell::new([0.0f32; 2]));
        }
        Self {
            data: v.into_boxed_slice(),
            write_idx: AtomicUsize::new(0),
            read_idx: AtomicUsize::new(0),
            source_rate: AtomicI32::new(48_000),
            flush_gen: AtomicU64::new(0),
            eos: AtomicBool::new(false),
            frac: UnsafeCell::new(0.0),
            seen_flush_gen: AtomicU64::new(0),
            consumed_source_frames: AtomicU64::new(0),
            seek_base_frames: AtomicU64::new(0),
            flush_write_idx: AtomicUsize::new(0),
        }
    }

    #[inline]
    pub fn available_frames(&self) -> usize {
        let w = self.write_idx.load(Ordering::Acquire);
        let r = self.read_idx.load(Ordering::Acquire);
        w.wrapping_sub(r)
    }

    #[inline]
    pub fn free_frames(&self) -> usize {
        // Leave 1 slot empty so full != empty without extra flags
        RING_CAPACITY_FRAMES - 1 - self.available_frames().min(RING_CAPACITY_FRAMES - 1)
    }

    /// Producer side: requests flush and sets seek origin in source frames.
    /// The consumer synchronizes its read pointer cleanly on next RT tick or idle reset.
    pub fn request_flush(&self, new_base_frames: u64) {
        self.eos.store(false, Ordering::Release);
        self.seek_base_frames.store(new_base_frames, Ordering::Release);
        self.consumed_source_frames.store(0, Ordering::Release);
        // Capture the producer cursor BEFORE the caller appends post-seek PCM. Consumer-side
        // sync_flush_on_consumer() rewinds to this point rather than read_idx=write_idx-at-sync,
        // which used to discard a first buffer appended before the real-time callback ran.
        self.flush_write_idx
            .store(self.write_idx.load(Ordering::Acquire), Ordering::Release);
        self.flush_gen.fetch_add(1, Ordering::AcqRel);
    }

    /// Safe reset when neither producer nor active stream is reading (or after joining worker).
    pub fn hard_reset(&self, source_rate: i32, base_frames: u64) {
        self.read_idx.store(0, Ordering::Release);
        self.write_idx.store(0, Ordering::Release);
        self.source_rate.store(source_rate.max(8_000), Ordering::Release);
        self.eos.store(false, Ordering::Release);
        self.seek_base_frames.store(base_frames, Ordering::Release);
        self.consumed_source_frames.store(0, Ordering::Release);
        self.flush_write_idx.store(0, Ordering::Release);
        unsafe { *self.frac.get() = 0.0; }
        let gen = self.flush_gen.fetch_add(1, Ordering::AcqRel) + 1;
        self.seen_flush_gen.store(gen, Ordering::Release);
    }

    /// Producer side: pushes interleaved stereo `f32` frames. Returns number of frames written.
    pub fn push_stereo(&self, interleaved: &[f32]) -> usize {
        let frames_in = interleaved.len() / 2;
        if frames_in == 0 {
            return 0;
        }
        // If consumer hasn't drained old pre-flush audio yet and we aren't actively draining, catch up cleanly
        let w = self.write_idx.load(Ordering::Relaxed);
        let r = self.read_idx.load(Ordering::Acquire);
        let avail = w.wrapping_sub(r);
        let free = (RING_CAPACITY_FRAMES - 1).saturating_sub(avail);
        let to_write = frames_in.min(free);
        for i in 0..to_write {
            let idx = (w.wrapping_add(i)) & RING_MASK;
            let sample = [interleaved[i * 2], interleaved[i * 2 + 1]];
            unsafe {
                *self.data[idx].get() = sample;
            }
        }
        self.write_idx.store(w.wrapping_add(to_write), Ordering::Release);
        to_write
    }

    /// Consumer side (RT audio thread): checks if a flush occurred and drops stale queued frames cleanly.
    #[inline]
    pub fn sync_flush_on_consumer(&self) {
        let g = self.flush_gen.load(Ordering::Acquire);
        let seen = self.seen_flush_gen.load(Ordering::Relaxed);
        if g != seen {
            let flushed_w = self.flush_write_idx.load(Ordering::Acquire);
            self.read_idx.store(flushed_w, Ordering::Release);
            unsafe { *self.frac.get() = 0.0; }
            self.consumed_source_frames.store(0, Ordering::Release);
            self.seen_flush_gen.store(g, Ordering::Release);
        }
    }

    /// Consumer side (RT audio thread): reads and resamples `out_frames` stereo `f64` frames at
    /// `step_ratio = (source_rate / output_rate) * speed_multiplier`.
    /// Returns number of output frames filled with valid audio (remainder zeroed if buffer ran dry),
    /// and sets `finished = true` when EOS reached AND ring buffer drained.
    pub fn pull_resampled_f64(
        &self,
        out: &mut [[f64; 2]],
        step_ratio: f64,
        finished: &mut bool,
    ) -> usize {
        self.sync_flush_on_consumer();
        let out_frames = out.len();
        if out_frames == 0 {
            *finished = false;
            return 0;
        }
        let step = step_ratio.clamp(0.25, 4.0);
        let w = self.write_idx.load(Ordering::Acquire);
        let mut r = self.read_idx.load(Ordering::Relaxed);
        let mut frac = unsafe { *self.frac.get() };
        let mut avail = w.wrapping_sub(r);
        let mut generated = 0usize;
        let mut consumed_src = 0u64;
        let stream_start = self.flush_write_idx.load(Ordering::Acquire);

        let read_frame = |idx: usize| -> [f32; 2] { unsafe { *self.data[idx & RING_MASK].get() } };
        let stereo_frame = |v: [f32; 2]| -> [f64; 2] { [v[0] as f64, v[1] as f64] };

        for slot in out.iter_mut() {
            if avail < 2 {
                if avail == 1 && self.eos.load(Ordering::Acquire) {
                    *slot = stereo_frame(read_frame(r));
                    r = r.wrapping_add(1);
                    consumed_src += 1;
                    generated += 1;
                } else {
                    *slot = [0.0, 0.0];
                }
                break;
            }

            // Four-point Catmull-Rom cubic interpolation. The two frames needed to interpolate
            // are guaranteed; boundary samples clamp at stream start/end instead of reading stale
            // pre-flush samples or synthesizing a zero-order hold. This removes linear resampler
            // imaging while retaining aliasing rejection for 22.05/44.1 kHz -> 48 kHz upsampling.
            let p1 = read_frame(r);
            let p2 = read_frame(r.wrapping_add(1));
            let p0 = if r == stream_start {
                p1
            } else {
                read_frame(r.wrapping_sub(1))
            };
            let p3 = if avail >= 3 {
                read_frame(r.wrapping_add(2))
            } else {
                p2
            };
            *slot = [
                catmull_rom(p0[0] as f64, p1[0] as f64, p2[0] as f64, p3[0] as f64, frac),
                catmull_rom(p0[1] as f64, p1[1] as f64, p2[1] as f64, p3[1] as f64, frac),
            ];
            generated += 1;

            frac += step;
            let adv = frac.floor() as usize;
            if adv > 0 {
                let actual = adv.min(avail);
                r = r.wrapping_add(actual);
                avail = avail.saturating_sub(actual);
                consumed_src += actual as u64;
                frac -= adv as f64;
                if actual < adv {
                    frac = 0.0;
                }
            }
        }

        for slot in &mut out[generated..] {
            *slot = [0.0, 0.0];
        }

        self.read_idx.store(r, Ordering::Release);
        unsafe { *self.frac.get() = frac; }
        if consumed_src > 0 {
            self.consumed_source_frames.fetch_add(consumed_src, Ordering::Relaxed);
        }

        let remaining = w.wrapping_sub(r);
        *finished = self.eos.load(Ordering::Acquire) && remaining <= 1;
        generated
    }

    #[inline]
    pub fn position_ms(&self) -> u64 {
        let rate = self.source_rate.load(Ordering::Relaxed).max(1) as u64;
        let frames = self
            .seek_base_frames
            .load(Ordering::Relaxed)
            .saturating_add(self.consumed_source_frames.load(Ordering::Relaxed));
        frames.saturating_mul(1000) / rate
    }

    #[inline]
    pub fn buffered_ms(&self) -> u64 {
        let rate = self.source_rate.load(Ordering::Relaxed).max(1) as u64;
        (self.available_frames() as u64).saturating_mul(1000) / rate
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn flush_preserves_frames_written_after_flush_request() {
        let ring = SpscRingBuffer::new();
        ring.push_stereo(&[99.0, 99.0]);
        ring.request_flush(0);

        let fresh = [[1.0f32, 1.0f32], [2.0, 2.0], [3.0, 3.0]];
        let mut interleaved = Vec::new();
        for frame in fresh {
            interleaved.push(frame[0]);
            interleaved.push(frame[1]);
        }
        assert_eq!(3, ring.push_stereo(&interleaved));

        let mut out = vec![[0.0f64; 2]; 1];
        let mut finished = false;
        assert_eq!(1, ring.pull_resampled_f64(&mut out, 1.0, &mut finished));
        assert!((out[0][0] - 1.0).abs() < 1e-5, "{out:?}");
        assert!((out[0][1] - 1.0).abs() < 1e-5, "{out:?}");
    }

    #[test]
    fn catmull_rom_cubic_interpolation_matches_cubic_polynomials() {
        assert!((catmull_rom(0.0, 1.0, 2.0, 3.0, 0.5) - 1.5).abs() < 1e-12);
        assert!((catmull_rom(1.0, 2.0, 3.0, 4.0, 0.5) - 2.5).abs() < 1e-12);
        // p(t)=t^3 over samples at integer nodes: p(1.5)=3.375.
        assert!((catmull_rom(0.0, 1.0, 8.0, 27.0, 0.5) - 3.375).abs() < 1e-12);
    }

    #[test]
    fn sine_resampling_22050_and_44100_to_48000_is_accurate_and_alias_free() {
        for src_rate in [22_050i32, 44_100] {
            let out_rate = 48_000i32;
            let freq = 440.0f64;
            let src_len = src_rate as usize; // one second, ample boundary lead-in/out
            let mut input = Vec::with_capacity(src_len * 2);
            for n in 0..src_len {
                let phase = 2.0 * std::f64::consts::PI * freq * n as f64 / src_rate as f64;
                let s = phase.sin() as f32 * 0.25;
                input.push(s);
                input.push(s);
            }
            let ring = SpscRingBuffer::new();
            ring.source_rate.store(src_rate, Ordering::Release);
            // Pre-fill only after hard reset; push in chunks as the producer would.
            for chunk in input.chunks(2048) {
                let mut off = 0;
                while off < chunk.len() {
                    let pushed = ring.push_stereo(&chunk[off..]);
                    if pushed == 0 { break; }
                    off += pushed * 2;
                }
            }

            let out_len = out_rate as usize;
            let mut output = vec![[0.0f64; 2]; out_len];
            let mut rendered = 0usize;
            let step = src_rate as f64 / out_rate as f64;
            let mut finished = false;
            while rendered < out_len {
                let block = (out_len - rendered).min(256);
                ring.pull_resampled_f64(&mut output[rendered..rendered + block], step, &mut finished);
                rendered += block;
            }

            let start = 480usize;
            let end = out_len - 480;
            let mut err = 0.0;
            let mut signal = 0.0;
            let mut sub_bass = 0.0;
            let mut count = 0usize;
            for k in start..end {
                let expected = (2.0 * std::f64::consts::PI * freq * k as f64 / out_rate as f64).sin() * 0.25;
                let got = output[k][0];
                assert!(got.is_finite());
                err += (got - expected).powi(2);
                signal += expected.powi(2);
                sub_bass += got * (2.0 * std::f64::consts::PI * 30.0 * k as f64 / out_rate as f64).cos();
                count += 1;
            }
            let rel_rms = (err / count as f64).sqrt() / (signal / count as f64).sqrt();
            assert!(rel_rms < 0.03, "src={src_rate} rel_rms={rel_rms}");
            // No sub-bass rumble introduced by aliasing / zero-order hold.
            let sub_bass_rms = (sub_bass / count as f64).abs() * 2.0;
            assert!(sub_bass_rms < 0.01, "src={src_rate} sub_bass={sub_bass_rms}");
            assert!(output.iter().all(|f| f[0].abs() <= 1.0 && f[1].abs() <= 1.0));
        }
    }
}
