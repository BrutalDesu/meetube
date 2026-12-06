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
}

unsafe impl Sync for SpscRingBuffer {}
unsafe impl Send for SpscRingBuffer {}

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
            let w = self.write_idx.load(Ordering::Acquire);
            self.read_idx.store(w, Ordering::Release);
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

        for slot in out.iter_mut() {
            if avail < 2 {
                if avail == 1 && self.eos.load(Ordering::Acquire) {
                    let s0 = unsafe { *self.data[r & RING_MASK].get() };
                    *slot = [s0[0] as f64, s0[1] as f64];
                    r = r.wrapping_add(1);
                    consumed_src += 1;
                    generated += 1;
                } else {
                    *slot = [0.0, 0.0];
                }
                break;
            }
            let idx0 = r & RING_MASK;
            let idx1 = (r.wrapping_add(1)) & RING_MASK;
            let s0 = unsafe { *self.data[idx0].get() };
            let s1 = unsafe { *self.data[idx1].get() };
            let l = (s0[0] as f64) + ((s1[0] - s0[0]) as f64) * frac;
            let rr = (s0[1] as f64) + ((s1[1] - s0[1]) as f64) * frac;
            *slot = [l, rr];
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
