use std::sync::atomic::{AtomicBool, AtomicI32, AtomicI64, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::thread::{self, JoinHandle};

use crate::aaudio::{AAudioOutput, RenderTarget};
use crate::automix::{plan_beatmatch, DeckBeatInfo, MixMode, MixProgress, ThreeBandCrossover};
use crate::beats::OnsetsTracker;
use crate::bs2b::{Bs2bFilter, Bs2bMode};
use crate::convolver::IrConvolver;
use crate::eq::{soft_limit, ParametricEqProcessor, ParametricEqProfile};
use crate::lufs::LufsNormalizer;
use crate::ringbuf::SpscRingBuffer;
use crate::spatial::SpatialProcessor;
use crate::spectrum::{SpectrumAnalyzer, SPECTRUM_BANDS};
use crate::symphonia_decoder::{decode_to_ring, CompressedPipe, DecoderInput, DeckMetadata};

pub const MAX_RENDER_BLOCK_FRAMES: usize = 8192;

pub struct DeckSlot {
    pub ring: Arc<SpscRingBuffer>,
    pub meta: Arc<DeckMetadata>,
    pub onsets: Arc<Mutex<OnsetsTracker>>,
    pub cached_beats: Mutex<Option<DeckBeatInfo>>,
    pub playing: AtomicBool,
    pub tempo_ratio_bits: AtomicU64,
    decoder_ctrl: Mutex<Option<DecoderHandle>>,
    pcm_mono_scratch: Mutex<Vec<f32>>,
    pcm_stereo_scratch: Mutex<Vec<f32>>,
}

struct DecoderHandle {
    stop: Arc<AtomicBool>,
    seek_ms: Arc<AtomicI64>,
    wake: Arc<(Mutex<()>, Condvar)>,
    pipe: Option<Arc<CompressedPipe>>,
    join: Option<JoinHandle<()>>,
}

impl DecoderHandle {
    fn abort_and_join(&mut self) {
        self.stop.store(true, Ordering::Release);
        if let Some(ref p) = self.pipe {
            p.abort();
        }
        let &(ref mu, ref cv) = &*self.wake;
        if let Ok(_g) = mu.lock() {
            cv.notify_all();
        }
        if let Some(j) = self.join.take() {
            let _ = j.join();
        }
    }
}

impl Drop for DecoderHandle {
    fn drop(&mut self) {
        self.abort_and_join();
    }
}

impl DeckSlot {
    fn new() -> Self {
        Self {
            ring: Arc::new(SpscRingBuffer::new()),
            meta: Arc::new(DeckMetadata::new()),
            onsets: Arc::new(Mutex::new(OnsetsTracker::new(48_000))),
            cached_beats: Mutex::new(None),
            playing: AtomicBool::new(false),
            tempo_ratio_bits: AtomicU64::new(1.0f64.to_bits()),
            decoder_ctrl: Mutex::new(None),
            pcm_mono_scratch: Mutex::new(Vec::with_capacity(2048)),
            pcm_stereo_scratch: Mutex::new(Vec::with_capacity(4096)),
        }
    }

    fn stop_decoder(&self) {
        let old = {
            let mut g = self.decoder_ctrl.lock().unwrap_or_else(|e| e.into_inner());
            g.take()
        };
        if let Some(mut handle) = old {
            handle.abort_and_join();
        }
    }

    fn spawn_symphonia(
        &self,
        input: DecoderInput,
        ext_hint: String,
        pipe: Option<Arc<CompressedPipe>>,
    ) {
        self.stop_decoder();
        self.meta.reset();
        self.ring.hard_reset(48_000, 0);
        if let Ok(mut t) = self.onsets.lock() {
            *t = OnsetsTracker::new(48_000);
        }
        if let Ok(mut cb) = self.cached_beats.lock() {
            *cb = None;
        }

        let stop = Arc::new(AtomicBool::new(false));
        let seek_ms = Arc::new(AtomicI64::new(-1));
        let wake = Arc::new((Mutex::new(()), Condvar::new()));

        let ring = self.ring.clone();
        let meta = self.meta.clone();
        let onsets = self.onsets.clone();
        let stop_c = stop.clone();
        let seek_c = seek_ms.clone();
        let wake_c = wake.clone();

        let join = thread::Builder::new()
            .name("meetube-symphonia".to_string())
            .spawn(move || {
                decode_to_ring(
                    input,
                    &ext_hint,
                    ring,
                    meta,
                    stop_c,
                    seek_c,
                    wake_c,
                    Some(onsets),
                );
            })
            .ok();

        let mut g = self.decoder_ctrl.lock().unwrap_or_else(|e| e.into_inner());
        *g = Some(DecoderHandle {
            stop,
            seek_ms,
            wake,
            pipe,
            join,
        });
    }

    fn push_pipe(&self, bytes: &[u8]) {
        let pipe = {
            let g = self.decoder_ctrl.lock().unwrap_or_else(|e| e.into_inner());
            g.as_ref().and_then(|h| h.pipe.clone())
        };
        if let Some(p) = pipe {
            p.push(bytes);
        }
    }

    fn finish_pipe(&self) {
        let pipe = {
            let g = self.decoder_ctrl.lock().unwrap_or_else(|e| e.into_inner());
            g.as_ref().and_then(|h| h.pipe.clone())
        };
        if let Some(p) = pipe {
            p.finish();
        }
    }

    fn wake_decoder(&self) {
        if let Ok(g) = self.decoder_ctrl.try_lock() {
            if let Some(ref h) = *g {
                if let Ok(_wg) = h.wake.0.try_lock() {
                    h.wake.1.notify_all();
                }
            }
        }
    }

    fn request_seek(&self, pos_ms: u64) -> bool {
        let g = self.decoder_ctrl.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(ref h) = *g {
            h.seek_ms.store(pos_ms as i64, Ordering::Release);
            if let Ok(_wg) = h.wake.0.lock() {
                h.wake.1.notify_all();
            }
            return true;
        }
        false
    }

    fn has_symphonia_decoder(&self) -> bool {
        let g = self.decoder_ctrl.lock().unwrap_or_else(|e| e.into_inner());
        g.is_some()
    }

    fn beat_info(&self) -> DeckBeatInfo {
        let dur = self.meta.duration_ms.load(Ordering::Acquire);
        let sil_start = self.meta.silence_start_ms.load(Ordering::Acquire);
        let sil_end = self.meta.silence_end_ms.load(Ordering::Acquire);

        let mut info = DeckBeatInfo {
            bpm: 0.0,
            first_beat_ms: sil_start as f64,
            strength: 0.0,
            silence_start_ms: sil_start,
            silence_end_ms: if sil_end > 0 { sil_end } else { dur },
            duration_ms: dur,
        };
        if let Ok(mut t) = self.onsets.try_lock() {
            if let Some(res) = t.analyze_cached(0.0) {
                if res.period_ms > 0.0 {
                    info.bpm = 60_000.0 / res.period_ms;
                    info.first_beat_ms = res.first_ms;
                    info.strength = res.strength;
                }
            }
            if let Ok(mut cb) = self.cached_beats.try_lock() {
                *cb = Some(info);
            }
            return info;
        }
        if let Ok(cb) = self.cached_beats.try_lock() {
            if let Some(prev) = *cb {
                return prev;
            }
        }
        info
    }
}

struct MasterDspState {
    sample_rate: i32,
    headphone_eq: ParametricEqProcessor,
    user_peq: ParametricEqProcessor,
    bs2b: Bs2bFilter,
    convolver: IrConvolver,
    spatial: SpatialProcessor,
    lufs: LufsNormalizer,
    spectrum: SpectrumAnalyzer,
    crossover0: ThreeBandCrossover,
    crossover1: ThreeBandCrossover,
    mix: MixProgress,
    mix_mode: MixMode,
    mix_window_ms: u64,
    master_playing: bool,
    master_volume: f64,
    balance: f64,
    spatial_amount: f32,
    spatial_bass: f32,
    spatial_wide: f32,
    spatial_enabled: bool,
    // Pre-allocated RT scratch buffers (zero heap allocations inside audio callback)
    deck_buf0: Vec<[f64; 2]>,
    deck_buf1: Vec<[f64; 2]>,
    mix_buf: Vec<[f64; 2]>,
    handoff_seq: u64,
}

impl MasterDspState {
    fn new() -> Self {
        let sr = 48_000;
        let mut headphone_eq = ParametricEqProcessor::new(sr, 2);
        let mut bypassed = ParametricEqProfile::default();
        bypassed.bypassed = true;
        headphone_eq.apply_profile(&bypassed);
        headphone_eq.snap_smoothing();

        let mut user_peq = ParametricEqProcessor::new(sr, 2);
        user_peq.apply_profile(&bypassed);
        user_peq.snap_smoothing();

        Self {
            sample_rate: sr,
            headphone_eq,
            user_peq,
            bs2b: Bs2bFilter::new(sr),
            convolver: IrConvolver::new(),
            spatial: SpatialProcessor::new(),
            lufs: LufsNormalizer::new(sr),
            spectrum: SpectrumAnalyzer::new(sr),
            crossover0: ThreeBandCrossover::new(sr),
            crossover1: ThreeBandCrossover::new(sr),
            mix: MixProgress::idle(),
            mix_mode: MixMode::SmartDjMix,
            mix_window_ms: 8_000,
            master_playing: true,
            master_volume: 1.0,
            balance: 0.0,
            spatial_amount: 0.0,
            spatial_bass: 0.0,
            spatial_wide: 0.0,
            spatial_enabled: false,
            deck_buf0: vec![[0.0; 2]; MAX_RENDER_BLOCK_FRAMES],
            deck_buf1: vec![[0.0; 2]; MAX_RENDER_BLOCK_FRAMES],
            mix_buf: vec![[0.0; 2]; MAX_RENDER_BLOCK_FRAMES],
            handoff_seq: 0,
        }
    }

    fn ensure_sample_rate(&mut self, sr: i32) {
        let clamped = sr.clamp(8_000, 384_000);
        if self.sample_rate == clamped {
            return;
        }
        self.sample_rate = clamped;
        self.headphone_eq.configure(clamped, 2);
        self.user_peq.configure(clamped, 2);
        self.bs2b.configure(clamped, self.bs2b.mode());
        self.spatial.configure(clamped, false);
        self.lufs.configure(clamped);
        self.spectrum.configure(clamped);
        self.crossover0.configure(clamped);
        self.crossover1.configure(clamped);
    }

    fn apply_master_chain_and_write_out(&mut self, n: usize, out: &mut [f32]) {
        let bal = self.balance.clamp(-1.0, 1.0);
        let vol = self.master_volume.clamp(0.0, 2.0);
        let gain_l = vol * (1.0 - bal.max(0.0));
        let gain_r = vol * (1.0 + bal.min(0.0));

        let sp_amt = self.spatial_amount;
        let sp_bass = self.spatial_bass;
        let sp_wide = self.spatial_wide;
        let sp_on = self.spatial_enabled;

        for i in 0..n {
            let [in_l, in_r] = self.mix_buf[i];

            // 1. Headphone EQ (AutoEq / Target Curve)
            self.headphone_eq.step_frame();
            let h_l = self.headphone_eq.process_sample_f64_raw(0, in_l);
            let h_r = self.headphone_eq.process_sample_f64_raw(1, in_r);

            // 2. Parametric EQ (User 10-band PEQ)
            self.user_peq.step_frame();
            let p_l = self.user_peq.process_sample_f64_raw(0, h_l);
            let p_r = self.user_peq.process_sample_f64_raw(1, h_r);

            // 3. BS2B Headphone Crossfeed
            let [b_l, b_r] = self.bs2b.process_sample(p_l, p_r);

            // 4. Partitioned FFT Impulse Response Convolver
            let [c_l, c_r] = self.convolver.process_sample(b_l, b_r);

            // 5. MIT KEMAR HRTF Spatializer
            let [s_l, s_r] = self
                .spatial
                .process_stereo_f64(c_l, c_r, sp_amt, sp_bass, sp_wide, sp_on);

            // 6. True-Peak ITU-R BS.1770 LUFS Normalizer
            let [n_l, n_r] = self.lufs.process_sample(s_l, s_r);

            // 7. Volume, Balance & 8. Soft Limiter
            let o_l = soft_limit(n_l * gain_l);
            let o_r = soft_limit(n_r * gain_r);

            self.mix_buf[i] = [o_l, o_r];
            out[i * 2] = o_l as f32;
            out[i * 2 + 1] = o_r as f32;
        }

        // Feed lock-free / zero-alloc 10-band spectrum analyzer from post-DSP signal (strictly idle-gated)
        self.spectrum.push_stereo_f64_block(&self.mix_buf[..n]);
    }
}

#[derive(Clone, Copy, Debug)]
pub struct MixStatusSnapshot {
    pub active_deck: usize,
    pub is_playing: bool,
    pub mix_active: bool,
    pub beatmatched: bool,
    pub matched_bpm: f64,
    pub mix_progress: f32,
    pub mix_mode: i32,
    pub handoff_seq: u64,
    pub sample_rate: i32,
    pub deck_sample_rate: i32,
    pub deck_bits: i32,
    pub deck_codec_code: u32,
    pub pos_ms: u64,
    pub dur_ms: u64,
    pub buffered_ms: u64,
    pub lufs_db: f64,
    pub lufs_gain_db: f64,
    pub aaudio_open: bool,
}

pub struct EngineCore {
    decks: [DeckSlot; 2],
    active_deck: AtomicUsize,
    master: Mutex<MasterDspState>,
    render_rate_hz: AtomicI32,
    spectrum_cache: Mutex<[f32; SPECTRUM_BANDS]>,
}

impl EngineCore {
    fn new() -> Self {
        Self {
            decks: [DeckSlot::new(), DeckSlot::new()],
            active_deck: AtomicUsize::new(0),
            master: Mutex::new(MasterDspState::new()),
            render_rate_hz: AtomicI32::new(48_000),
            spectrum_cache: Mutex::new([0.0; SPECTRUM_BANDS]),
        }
    }

    pub fn render_block_f32_internal(&self, out: &mut [f32], frames: usize, out_rate: i32) {
        let mut offset = 0usize;
        while offset < frames {
            let chunk = (frames - offset).min(MAX_RENDER_BLOCK_FRAMES);
            self.render_subblock_f32(&mut out[offset * 2..(offset + chunk) * 2], chunk, out_rate);
            offset += chunk;
        }
    }

    fn render_subblock_f32(&self, out: &mut [f32], n: usize, out_rate: i32) {
        if n == 0 || out.len() < n * 2 {
            return;
        }
        self.render_rate_hz
            .store(out_rate.max(8_000), Ordering::Relaxed);

        let Ok(mut m) = self.master.try_lock() else {
            out[..n * 2].fill(0.0);
            return;
        };
        m.ensure_sample_rate(out_rate);

        if !m.master_playing {
            out[..n * 2].fill(0.0);
            if m.spectrum.is_active() {
                m.spectrum.reset();
                if let Ok(mut cache) = self.spectrum_cache.try_lock() {
                    *cache = [0.0; SPECTRUM_BANDS];
                }
            }
            return;
        }

        let active = self.active_deck.load(Ordering::Acquire).min(1);
        let rate_f = m.sample_rate as f64;

        if !m.mix.active {
            let mut tempo_ratio = 1.0;
            if m.mix.restoring_tempo && m.mix.restore_frames > 0 {
                let p = (m.mix.restore_elapsed as f64 / m.mix.restore_frames as f64).clamp(0.0, 1.0);
                tempo_ratio = m.mix.tempo_ratio + (1.0 - m.mix.tempo_ratio) * p;
                m.mix.restore_elapsed += n as u64;
                if m.mix.restore_elapsed >= m.mix.restore_frames {
                    m.mix.restoring_tempo = false;
                    m.mix.tempo_ratio = 1.0;
                }
            }
            self.decks[active]
                .tempo_ratio_bits
                .store(tempo_ratio.to_bits(), Ordering::Release);

            if self.decks[active].playing.load(Ordering::Acquire) {
                let src_sr = self.decks[active]
                    .ring
                    .source_rate
                    .load(Ordering::Acquire)
                    .max(8_000) as f64;
                let step = (src_sr / rate_f) * tempo_ratio;
                let mut finished = false;
                let pulled = self.decks[active].ring.pull_resampled_f64(
                    &mut m.mix_buf[..n],
                    step,
                    &mut finished,
                );
                if pulled < n {
                    m.mix_buf[pulled..n].fill([0.0; 2]);
                }
                self.decks[active].wake_decoder();
            } else {
                m.mix_buf[..n].fill([0.0; 2]);
            }
        } else {
            let out_idx = m.mix.outgoing_deck.min(1);
            let in_idx = m.mix.incoming_deck.min(1);
            let (out_gain, out_eq, in_gain, in_eq) = m.mix.compute_gains();

            let sr0 = self.decks[out_idx]
                .ring
                .source_rate
                .load(Ordering::Acquire)
                .max(8_000) as f64;
            let sr1 = self.decks[in_idx]
                .ring
                .source_rate
                .load(Ordering::Acquire)
                .max(8_000) as f64;

            let mut out_finished = false;
            let mut in_finished = false;
            let n_out = if self.decks[out_idx].playing.load(Ordering::Acquire) {
                self.decks[out_idx].ring.pull_resampled_f64(
                    &mut m.deck_buf0[..n],
                    sr0 / rate_f,
                    &mut out_finished,
                )
            } else {
                0
            };
            if n_out < n {
                m.deck_buf0[n_out..n].fill([0.0; 2]);
            }

            let in_step = (sr1 / rate_f) * m.mix.tempo_ratio;
            let n_in = if self.decks[in_idx].playing.load(Ordering::Acquire) {
                self.decks[in_idx].ring.pull_resampled_f64(
                    &mut m.deck_buf1[..n],
                    in_step,
                    &mut in_finished,
                )
            } else {
                0
            };
            if n_in < n {
                m.deck_buf1[n_in..n].fill([0.0; 2]);
            }
            self.decks[out_idx].wake_decoder();
            self.decks[in_idx].wake_decoder();

            let MasterDspState {
                ref mut crossover0,
                ref mut crossover1,
                ref deck_buf0,
                ref deck_buf1,
                ref mut mix_buf,
                ..
            } = *m;

            let (xo_out, xo_in) = if out_idx == 0 {
                (crossover0, crossover1)
            } else {
                (crossover1, crossover0)
            };

            for i in 0..n {
                let s0 = deck_buf0[i];
                let s1 = deck_buf1[i];
                let [o0_l, o0_r] = xo_out.process_sample(s0[0], s0[1], out_eq);
                let [o1_l, o1_r] = xo_in.process_sample(s1[0], s1[1], in_eq);
                mix_buf[i] = [
                    o0_l * out_gain + o1_l * in_gain,
                    o0_r * out_gain + o1_r * in_gain,
                ];
            }

            m.mix.elapsed_frames = m.mix.elapsed_frames.saturating_add(n as u64);
            if m.mix.smart_dj_active && m.mix.progress() >= 0.50 {
                m.mix.bass_swapped = true;
            }
            if m.mix.elapsed_frames >= m.mix.total_frames || (out_finished && n_out == 0) {
                self.decks[out_idx].playing.store(false, Ordering::Release);
                self.active_deck.store(in_idx, Ordering::Release);
                m.mix.active = false;
                if m.mix.beatmatched && (m.mix.tempo_ratio - 1.0).abs() > 1e-4 {
                    m.mix.restoring_tempo = true;
                    m.mix.restore_frames = (m.sample_rate as u64).saturating_mul(4);
                    m.mix.restore_elapsed = 0;
                } else {
                    m.mix.tempo_ratio = 1.0;
                    m.mix.restoring_tempo = false;
                }
                m.handoff_seq = m.handoff_seq.saturating_add(1);
            }
        }

        m.apply_master_chain_and_write_out(n, out);
        if let Ok(mut cache) = self.spectrum_cache.try_lock() {
            *cache = m.spectrum.bands();
        }
    }
}

impl RenderTarget for EngineCore {
    fn on_stream_config(&self, sample_rate: i32, _channels: i32, _device_id: i32) {
        self.render_rate_hz
            .store(sample_rate.max(8_000), Ordering::Release);
    }

    fn render_interleaved_f32(&self, out: &mut [f32]) -> bool {
        let rate = self.render_rate_hz.load(Ordering::Relaxed);
        let frames = out.len() / 2;
        self.render_block_f32_internal(out, frames, rate);
        true
    }
}

pub struct DualDeckEngine {
    core: Arc<EngineCore>,
    aaudio: AAudioOutput,
}

impl DualDeckEngine {
    pub fn new() -> Self {
        let core = Arc::new(EngineCore::new());
        let aaudio = AAudioOutput::new(core.clone());
        Self { core, aaudio }
    }

    pub fn render_block_f32(&self, out: &mut [f32], sample_rate: i32) {
        let frames = out.len() / 2;
        self.core.render_block_f32_internal(out, frames, sample_rate);
    }

    pub fn start_output(&self, sample_rate: i32, device_id: i32) -> bool {
        {
            let mut m = self.core.master.lock().unwrap_or_else(|e| e.into_inner());
            m.master_playing = true;
        }
        self.aaudio.start(sample_rate, device_id)
    }

    pub fn pause_output(&self) {
        {
            let mut m = self.core.master.lock().unwrap_or_else(|e| e.into_inner());
            m.master_playing = false;
        }
        self.aaudio.pause();
    }

    pub fn route_device(&self, sample_rate: i32, device_id: i32) -> bool {
        self.aaudio.route_device(sample_rate, device_id);
        self.aaudio.is_open()
    }

    pub fn is_aaudio_open(&self) -> bool {
        self.aaudio.is_open()
    }

    pub fn is_aaudio_playing(&self) -> bool {
        self.aaudio.is_playing()
    }

    pub fn output_sample_rate(&self) -> i32 {
        let sr = self.aaudio.sample_rate();
        if sr > 0 {
            sr
        } else {
            self.core.render_rate_hz.load(Ordering::Relaxed)
        }
    }

    pub fn active_deck(&self) -> usize {
        self.core.active_deck.load(Ordering::Acquire).min(1)
    }

    pub fn set_active_deck(&self, deck: usize, play_immediately: bool) {
        let idx = deck.min(1);
        let other = 1 - idx;
        {
            let mut m = self.core.master.lock().unwrap_or_else(|e| e.into_inner());
            m.mix = MixProgress::idle();
        }
        self.core.decks[other].playing.store(false, Ordering::Release);
        self.core.decks[idx]
            .playing
            .store(play_immediately, Ordering::Release);
        self.core.active_deck.store(idx, Ordering::Release);
    }

    #[cfg(unix)]
    pub fn load_deck_fd(&self, deck: usize, fd: i32, ext_hint: &str, auto_play: bool) {
        let idx = deck.min(1);
        if auto_play {
            let mut m = self.core.master.lock().unwrap_or_else(|e| e.into_inner());
            m.mix = MixProgress::idle();
            self.core.decks[1 - idx].playing.store(false, Ordering::Release);
            self.core.active_deck.store(idx, Ordering::Release);
        }
        self.core.decks[idx]
            .playing
            .store(auto_play, Ordering::Release);
        self.core.decks[idx].spawn_symphonia(
            DecoderInput::Fd(fd),
            ext_hint.to_string(),
            None,
        );
    }

    pub fn load_deck_path(&self, deck: usize, path: &str, ext_hint: &str, auto_play: bool) {
        let idx = deck.min(1);
        if auto_play {
            let mut m = self.core.master.lock().unwrap_or_else(|e| e.into_inner());
            m.mix = MixProgress::idle();
            self.core.decks[1 - idx].playing.store(false, Ordering::Release);
            self.core.active_deck.store(idx, Ordering::Release);
        }
        self.core.decks[idx]
            .playing
            .store(auto_play, Ordering::Release);
        self.core.decks[idx].spawn_symphonia(
            DecoderInput::Path(path.to_string()),
            ext_hint.to_string(),
            None,
        );
    }

    pub fn open_deck_pipe(&self, deck: usize, ext_hint: &str, auto_play: bool) {
        let idx = deck.min(1);
        if auto_play {
            let mut m = self.core.master.lock().unwrap_or_else(|e| e.into_inner());
            m.mix = MixProgress::idle();
            self.core.decks[1 - idx].playing.store(false, Ordering::Release);
            self.core.active_deck.store(idx, Ordering::Release);
        }
        self.core.decks[idx]
            .playing
            .store(auto_play, Ordering::Release);
        let pipe = Arc::new(CompressedPipe::new());
        self.core.decks[idx].spawn_symphonia(
            DecoderInput::Pipe(pipe.clone(), ext_hint.to_string()),
            ext_hint.to_string(),
            Some(pipe),
        );
    }

    pub fn push_pipe_bytes(&self, deck: usize, bytes: &[u8]) {
        self.core.decks[deck.min(1)].push_pipe(bytes);
    }

    pub fn finish_pipe(&self, deck: usize) {
        self.core.decks[deck.min(1)].finish_pipe();
    }

    pub fn open_pcm_feeder(
        &self,
        deck: usize,
        sample_rate: i32,
        channels: i32,
        duration_ms: u64,
        auto_play: bool,
    ) {
        let idx = deck.min(1);
        let slot = &self.core.decks[idx];
        slot.stop_decoder();
        slot.meta.reset();
        let sr = sample_rate.max(8_000);
        slot.meta.sample_rate.store(sr, Ordering::Release);
        slot.meta
            .channels
            .store(channels.clamp(1, 8), Ordering::Release);
        slot.meta.bits_per_sample.store(32, Ordering::Release);
        slot.meta.duration_ms.store(duration_ms, Ordering::Release);
        slot.meta.codec_code.store(7, Ordering::Release);
        slot.meta.ready.store(true, Ordering::Release);
        slot.ring.hard_reset(sr, 0);
        if let Ok(mut t) = slot.onsets.lock() {
            *t = OnsetsTracker::new(sr);
        }
        if let Ok(mut cb) = slot.cached_beats.lock() {
            *cb = None;
        }
        if auto_play {
            let mut m = self.core.master.lock().unwrap_or_else(|e| e.into_inner());
            m.mix = MixProgress::idle();
            self.core.decks[1 - idx].playing.store(false, Ordering::Release);
            self.core.active_deck.store(idx, Ordering::Release);
        }
        slot.playing.store(auto_play, Ordering::Release);
    }

    pub fn push_pcm_f32(&self, deck: usize, samples: &[f32], channels: usize) -> usize {
        let slot = &self.core.decks[deck.min(1)];
        let ch = channels.max(1);
        let frames = samples.len() / ch;
        if frames == 0 {
            return 0;
        }
        let free = slot.ring.free_frames();
        let take_frames = frames.min(free);
        if take_frames == 0 {
            return 0;
        }

        let mut mono = slot
            .pcm_mono_scratch
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        mono.clear();
        if ch == 2 {
            let pushed = slot.ring.push_stereo(&samples[..take_frames * 2]);
            for f in 0..pushed {
                mono.push(0.5 * (samples[f * 2] + samples[f * 2 + 1]));
            }
            if let Ok(mut t) = slot.onsets.lock() {
                t.feed_f32(&mono);
            }
            return pushed;
        }

        let mut stereo = slot
            .pcm_stereo_scratch
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        stereo.clear();
        for f in 0..take_frames {
            let base = f * ch;
            let l = samples[base];
            let r = if ch >= 2 { samples[base + 1] } else { l };
            stereo.push(l);
            stereo.push(r);
            mono.push(0.5 * (l + r));
        }
        let pushed = slot.ring.push_stereo(&stereo);
        if pushed > 0 {
            if let Ok(mut t) = slot.onsets.lock() {
                t.feed_f32(&mono[..pushed]);
            }
        }
        pushed
    }

    pub fn push_pcm_i16_bytes(&self, deck: usize, bytes: &[u8], channels: usize) -> usize {
        let ch = channels.max(1);
        let frame_bytes = ch * 2;
        let frames = bytes.len() / frame_bytes;
        if frames == 0 {
            return 0;
        }
        let slot = &self.core.decks[deck.min(1)];
        let free = slot.ring.free_frames();
        let take_frames = frames.min(free);
        if take_frames == 0 {
            return 0;
        }
        let mut stereo = slot
            .pcm_stereo_scratch
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        let mut mono = slot
            .pcm_mono_scratch
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        stereo.clear();
        mono.clear();
        let scale = 1.0f32 / 32768.0;
        for f in 0..take_frames {
            let b = f * frame_bytes;
            let l = i16::from_le_bytes([bytes[b], bytes[b + 1]]) as f32 * scale;
            let r = if ch >= 2 {
                i16::from_le_bytes([bytes[b + 2], bytes[b + 3]]) as f32 * scale
            } else {
                l
            };
            stereo.push(l);
            stereo.push(r);
            mono.push(0.5 * (l + r));
        }
        let pushed = slot.ring.push_stereo(&stereo);
        if pushed > 0 {
            if let Ok(mut t) = slot.onsets.lock() {
                t.feed_f32(&mono[..pushed]);
            }
        }
        pushed
    }

    pub fn set_pcm_eos(&self, deck: usize, eos: bool) {
        self.core.decks[deck.min(1)]
            .ring
            .eos
            .store(eos, Ordering::Release);
    }

    pub fn flush_pcm_feeder(&self, deck: usize, new_pos_ms: u64) {
        let slot = &self.core.decks[deck.min(1)];
        let sr = slot.ring.source_rate.load(Ordering::Acquire).max(8_000) as u64;
        let base_frames = new_pos_ms.saturating_mul(sr) / 1000;
        slot.ring.request_flush(base_frames);
    }

    pub fn seek_deck(&self, deck: usize, pos_ms: u64) {
        let idx = deck.min(1);
        if !self.core.decks[idx].request_seek(pos_ms) {
            self.flush_pcm_feeder(idx, pos_ms);
        }
    }

    pub fn set_deck_playing(&self, deck: usize, playing: bool) {
        self.core.decks[deck.min(1)]
            .playing
            .store(playing, Ordering::Release);
    }

    pub fn stop_deck(&self, deck: usize) {
        let idx = deck.min(1);
        self.core.decks[idx].playing.store(false, Ordering::Release);
        self.core.decks[idx].stop_decoder();
        self.core.decks[idx].meta.reset();
        self.core.decks[idx].ring.hard_reset(48_000, 0);
    }

    pub fn set_master_playing(&self, playing: bool) {
        {
            let mut m = self.core.master.lock().unwrap_or_else(|e| e.into_inner());
            m.master_playing = playing;
        }
        if playing {
            // `ensure_playing()` is intentionally called on every master-playing/track-start
            // assertion. It reuses a healthy STARTED stream, but reopens
            // STOPPED/CLOSED/DISCONNECTED or XRun/underrun streams; `is_playing()` alone would
            // incorrectly short-circuit those. Requested HAL rate + output device stay intact.
            let _ = self.aaudio.ensure_playing();
        } else {
            self.aaudio.pause();
        }
    }

    pub fn deck_position_ms(&self, deck: usize) -> u64 {
        self.core.decks[deck.min(1)].ring.position_ms()
    }

    pub fn deck_duration_ms(&self, deck: usize) -> u64 {
        self.core.decks[deck.min(1)]
            .meta
            .duration_ms
            .load(Ordering::Acquire)
    }

    pub fn deck_buffered_ms(&self, deck: usize) -> u64 {
        self.core.decks[deck.min(1)].ring.buffered_ms()
    }

    pub fn deck_free_frames(&self, deck: usize) -> usize {
        self.core.decks[deck.min(1)].ring.free_frames()
    }

    pub fn deck_is_ready(&self, deck: usize) -> bool {
        self.core.decks[deck.min(1)]
            .meta
            .ready
            .load(Ordering::Acquire)
    }

    pub fn deck_is_eos(&self, deck: usize) -> bool {
        self.core.decks[deck.min(1)].ring.eos.load(Ordering::Acquire)
            && self.core.decks[deck.min(1)].ring.available_frames() == 0
    }

    pub fn deck_is_failed(&self, deck: usize) -> bool {
        self.core.decks[deck.min(1)]
            .meta
            .failed
            .load(Ordering::Acquire)
    }

    pub fn deck_silence_bounds(&self, deck: usize) -> (u64, u64) {
        let meta = &self.core.decks[deck.min(1)].meta;
        (
            meta.silence_start_ms.load(Ordering::Acquire),
            meta.silence_end_ms.load(Ordering::Acquire),
        )
    }

    pub fn deck_beat_info(&self, deck: usize) -> DeckBeatInfo {
        self.core.decks[deck.min(1)].beat_info()
    }

    pub fn set_mix_config(&self, mode: MixMode, window_ms: u64) {
        let mut m = self.core.master.lock().unwrap_or_else(|e| e.into_inner());
        m.mix_mode = mode;
        m.mix_window_ms = window_ms.clamp(1_000, 20_000);
    }

    /// Triggers an immediate transition from the current active deck to `target_deck`.
    /// Analyzes both decks via `beats.rs` + silence trimming and initiates Smart DJ Mix,
    /// Smooth Crossfade, or Gapless handoff inside the RT mixing bus.
    pub fn trigger_mix_to(&self, target_deck: usize, cue_ms_override: i64) -> bool {
        let in_idx = target_deck.min(1);
        let out_idx = self.active_deck();
        if in_idx == out_idx {
            return false;
        }
        let out_beats = self.core.decks[out_idx].beat_info();
        let in_beats = self.core.decks[in_idx].beat_info();

        let (mode, window_ms, sample_rate) = {
            let m = self.core.master.lock().unwrap_or_else(|e| e.into_inner());
            (m.mix_mode, m.mix_window_ms, m.sample_rate)
        };

        let plan = plan_beatmatch(out_beats, in_beats, mode);
        let target_cue = if cue_ms_override >= 0 {
            cue_ms_override as u64
        } else {
            plan.in_cue_ms
        };
        // Only Symphonia-decoded decks support in-Rust seeking. Calling seek_deck on a Media3
        // PCM feeder deck would invoke flush_pcm_feeder() and discard its pre-buffered standby PCM.
        if target_cue > 150
            && self.core.decks[in_idx].ring.position_ms() < target_cue
            && self.core.decks[in_idx].has_symphonia_decoder()
        {
            self.seek_deck(in_idx, target_cue);
        }

        if mode == MixMode::Gapless {
            self.core.decks[out_idx].playing.store(false, Ordering::Release);
            self.core.decks[in_idx].playing.store(true, Ordering::Release);
            self.core.active_deck.store(in_idx, Ordering::Release);
            let mut m = self.core.master.lock().unwrap_or_else(|e| e.into_inner());
            m.mix = MixProgress::idle();
            m.handoff_seq = m.handoff_seq.saturating_add(1);
            return true;
        }

        let total_frames = (sample_rate as u64)
            .saturating_mul(window_ms)
            .saturating_div(1000)
            .max(1);

        {
            let mut m = self.core.master.lock().unwrap_or_else(|e| e.into_inner());
            m.crossover0.reset();
            m.crossover1.reset();
            m.mix = MixProgress {
                active: true,
                outgoing_deck: out_idx,
                incoming_deck: in_idx,
                mode,
                smart_dj_active: plan.use_smart_dj,
                beatmatched: plan.use_smart_dj,
                matched_bpm: plan.matched_bpm,
                total_frames,
                elapsed_frames: 0,
                tempo_ratio: plan.tempo_ratio,
                restoring_tempo: false,
                restore_frames: 0,
                restore_elapsed: 0,
                bass_swapped: false,
            };
        }
        self.core.decks[out_idx].playing.store(true, Ordering::Release);
        self.core.decks[in_idx].playing.store(true, Ordering::Release);
        true
    }

    pub fn apply_headphone_eq(&self, profile: &ParametricEqProfile) {
        let mut m = self.core.master.lock().unwrap_or_else(|e| e.into_inner());
        m.headphone_eq.apply_profile(profile);
    }

    pub fn apply_user_peq(&self, profile: &ParametricEqProfile) {
        let mut m = self.core.master.lock().unwrap_or_else(|e| e.into_inner());
        m.user_peq.apply_profile(profile);
    }

    pub fn set_bs2b_mode(&self, mode: Bs2bMode) {
        let mut m = self.core.master.lock().unwrap_or_else(|e| e.into_inner());
        let sr = m.sample_rate;
        m.bs2b.configure(sr, mode);
    }

    pub fn set_lufs(&self, enabled: bool, target_lufs: f64) {
        let mut m = self.core.master.lock().unwrap_or_else(|e| e.into_inner());
        m.lufs.set_enabled(enabled);
        m.lufs.set_target_lufs(target_lufs);
    }

    pub fn load_ir_wav(&self, wav_bytes: &[u8]) -> bool {
        let mut next_conv = IrConvolver::new();
        if !next_conv.load_wav_bytes(wav_bytes) {
            return false;
        }
        let mut m = self.core.master.lock().unwrap_or_else(|e| e.into_inner());
        next_conv.set_enabled(true);
        next_conv.set_wet_mix(m.convolver.wet_mix());
        m.convolver = next_conv;
        true
    }

    pub fn set_ir_params(&self, enabled: bool, wet_mix: f64) {
        let mut m = self.core.master.lock().unwrap_or_else(|e| e.into_inner());
        m.convolver.set_enabled(enabled);
        m.convolver.set_wet_mix(wet_mix);
    }

    pub fn clear_ir(&self) {
        let mut m = self.core.master.lock().unwrap_or_else(|e| e.into_inner());
        m.convolver.clear_ir();
    }

    pub fn set_spatial(&self, amount: f32, bass: f32, wide: f32, enabled: bool) {
        let mut m = self.core.master.lock().unwrap_or_else(|e| e.into_inner());
        m.spatial_amount = amount;
        m.spatial_bass = bass;
        m.spatial_wide = wide;
        m.spatial_enabled = enabled;
    }

    pub fn set_volume_balance(&self, volume: f32, balance: f32) {
        let mut m = self.core.master.lock().unwrap_or_else(|e| e.into_inner());
        m.master_volume = (volume as f64).clamp(0.0, 2.0);
        m.balance = (balance as f64).clamp(-1.0, 1.0);
    }

    pub fn copy_spectrum_bands(&self, out: &mut [f32; SPECTRUM_BANDS]) {
        if let Ok(cache) = self.core.spectrum_cache.lock() {
            *out = *cache;
        }
    }

    pub fn status_snapshot(&self) -> MixStatusSnapshot {
        let active = self.active_deck();
        let slot = &self.core.decks[active];
        let m = self.core.master.lock().unwrap_or_else(|e| e.into_inner());
        MixStatusSnapshot {
            active_deck: active,
            is_playing: m.master_playing && slot.playing.load(Ordering::Acquire),
            mix_active: m.mix.active,
            beatmatched: m.mix.beatmatched,
            matched_bpm: m.mix.matched_bpm,
            mix_progress: m.mix.progress() as f32,
            mix_mode: m.mix_mode as i32,
            handoff_seq: m.handoff_seq,
            sample_rate: self.output_sample_rate(),
            deck_sample_rate: slot.meta.sample_rate.load(Ordering::Acquire),
            deck_bits: slot.meta.bits_per_sample.load(Ordering::Acquire),
            deck_codec_code: slot.meta.codec_code.load(Ordering::Acquire),
            pos_ms: slot.ring.position_ms(),
            dur_ms: slot.meta.duration_ms.load(Ordering::Acquire),
            buffered_ms: slot.ring.buffered_ms(),
            lufs_db: m.lufs.current_lufs(),
            lufs_gain_db: m.lufs.current_gain_db(),
            aaudio_open: self.aaudio.is_open(),
        }
    }
}

/// Standalone 64-bit native Rust DSP master chain (BS2B Crossfeed -> Partitioned FFT IR Convolver
/// -> ITU-R BS.1770 LUFS True-Peak Normalizer -> Soft Limiter) used on Media3 `AudioTrack`
/// playback (YouTube video & Music Video Songs) so it shares identical DSP with `DualDeckEngine`.
pub struct MasterChainProcessor {
    sample_rate: i32,
    channels: usize,
    bs2b: Bs2bFilter,
    convolver: IrConvolver,
    lufs: LufsNormalizer,
    scratch_f64: Vec<f64>,
}

impl MasterChainProcessor {
    pub fn new(sample_rate: i32, channels: i32) -> Self {
        let sr = sample_rate.clamp(8_000, 384_000);
        let ch = channels.clamp(1, 8) as usize;
        Self {
            sample_rate: sr,
            channels: ch,
            bs2b: Bs2bFilter::new(sr),
            convolver: IrConvolver::new(),
            lufs: LufsNormalizer::new(sr),
            scratch_f64: Vec::new(),
        }
    }

    pub fn configure(&mut self, sample_rate: i32, channels: i32) {
        let sr = sample_rate.clamp(8_000, 384_000);
        let ch = channels.clamp(1, 8) as usize;
        if self.sample_rate != sr {
            self.sample_rate = sr;
            let mode = self.bs2b.mode();
            self.bs2b.configure(sr, mode);
            self.lufs.configure(sr);
        }
        self.channels = ch;
    }

    pub fn reset(&mut self) {
        self.bs2b.reset();
        self.convolver.reset();
        self.lufs.reset();
    }

    pub fn set_bs2b(&mut self, mode: Bs2bMode) {
        self.bs2b.configure(self.sample_rate, mode);
    }

    pub fn set_lufs(&mut self, enabled: bool, target_lufs: f64) {
        self.lufs.set_enabled(enabled);
        self.lufs.set_target_lufs(target_lufs);
    }

    pub fn load_ir_wav(&mut self, wav_bytes: &[u8]) -> bool {
        let mut next = IrConvolver::new();
        if !next.load_wav_bytes(wav_bytes) {
            return false;
        }
        next.set_enabled(true);
        next.set_wet_mix(self.convolver.wet_mix());
        self.convolver = next;
        true
    }

    pub fn set_ir_params(&mut self, enabled: bool, wet_mix: f64) {
        self.convolver.set_enabled(enabled);
        self.convolver.set_wet_mix(wet_mix);
    }

    pub fn clear_ir(&mut self) {
        self.convolver.clear_ir();
    }

    #[inline]
    pub fn is_bypassed(&self) -> bool {
        self.bs2b.mode() == Bs2bMode::Off
            && !self.convolver.is_active()
            && !self.lufs.is_enabled()
    }

    fn process_frames_in_place(&mut self, buf: &mut [f64], frames: usize) {
        let ch = self.channels;
        if ch == 1 {
            for f in 0..frames {
                let s = buf[f];
                let [b_l, b_r] = self.bs2b.process_sample(s, s);
                let [c_l, c_r] = self.convolver.process_sample(b_l, b_r);
                let [n_l, n_r] = self.lufs.process_sample(c_l, c_r);
                buf[f] = soft_limit(0.5 * (n_l + n_r));
            }
            return;
        }
        for f in 0..frames {
            let base = f * ch;
            let [b_l, b_r] = self.bs2b.process_sample(buf[base], buf[base + 1]);
            let [c_l, c_r] = self.convolver.process_sample(b_l, b_r);
            let [n_l, n_r] = self.lufs.process_sample(c_l, c_r);
            buf[base] = soft_limit(n_l);
            buf[base + 1] = soft_limit(n_r);
            for c in 2..ch {
                buf[base + c] = soft_limit(buf[base + c]);
            }
        }
    }

    pub fn process_f32_bytes(&mut self, input_bytes: &[u8], output_bytes: &mut [u8]) -> usize {
        let ch = self.channels.max(1);
        let samples = input_bytes.len() / 4;
        let frames = samples / ch;
        if frames == 0 || output_bytes.len() < frames * ch * 4 {
            return 0;
        }
        let byte_len = frames * ch * 4;
        if self.is_bypassed() {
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
            let raw = f32::from_le_bytes([
                input_bytes[i * 4],
                input_bytes[i * 4 + 1],
                input_bytes[i * 4 + 2],
                input_bytes[i * 4 + 3],
            ]);
            *dst = if raw.is_finite() { raw as f64 } else { 0.0 };
        }
        self.process_frames_in_place(&mut buf, frames);
        for (i, &v) in buf.iter().enumerate() {
            let s = if v.is_finite() { (v as f32).clamp(-1.0, 1.0) } else { 0.0 };
            output_bytes[i * 4..i * 4 + 4].copy_from_slice(&s.to_le_bytes());
        }
        self.scratch_f64 = buf;
        byte_len
    }

    pub fn process_i16_bytes(&mut self, input_bytes: &[u8], output_bytes: &mut [u8]) -> usize {
        let ch = self.channels.max(1);
        let samples = input_bytes.len() / 2;
        let frames = samples / ch;
        if frames == 0 || output_bytes.len() < frames * ch * 2 {
            return 0;
        }
        let byte_len = frames * ch * 2;
        if self.is_bypassed() {
            output_bytes[..byte_len].copy_from_slice(&input_bytes[..byte_len]);
            return byte_len;
        }
        let mut buf = std::mem::take(&mut self.scratch_f64);
        buf.resize(frames * ch, 0.0);
        for (i, dst) in buf.iter_mut().enumerate() {
            let s = i16::from_le_bytes([input_bytes[i * 2], input_bytes[i * 2 + 1]]);
            *dst = (s as f64) / 32768.0;
        }
        self.process_frames_in_place(&mut buf, frames);
        for (i, &v) in buf.iter().enumerate() {
            let scaled = (v * 32767.0).clamp(-32768.0, 32767.0).round() as i16;
            output_bytes[i * 2..i * 2 + 2].copy_from_slice(&scaled.to_le_bytes());
        }
        self.scratch_f64 = buf;
        byte_len
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::eq::{BandSpec, FilterType};

    #[test]
    fn custom_eq_22k_44k_to_48k_hal_resamples_then_processes_at_48k_bounded() {
        for src_rate in [22_050i32, 44_100] {
            let out_rate = 48_000i32;
            let engine = DualDeckEngine::new();
            let mut profile = ParametricEqProfile::default();
            profile.bypassed = false;
            profile.auto_preamp = true;
            profile.preamp_db = 0.0;
            profile.bands = vec![
                BandSpec::new(true, FilterType::LowShelf, 80.0, 12.0, 0.71),
                BandSpec::new(true, FilterType::Peaking, 180.0, 9.0, 1.2),
                BandSpec::new(true, FilterType::Peaking, 1_000.0, 6.0, 1.1),
                BandSpec::new(true, FilterType::HighShelf, 8_000.0, 4.0, 0.71),
            ];
            engine.apply_user_peq(&profile);

            // Coefficients / Auto-Preamp / BS2B / spatial / LUFS are checked against the actual
            // 48 kHz HAL output, not the 22.05/44.1 kHz decoded source header.
            let response = profile.evaluate_response_db(out_rate as f64, &[30.0, 60.0, 180.0, 1_000.0, 4_000.0]);
            let response_at_source_rate = profile.evaluate_response_db(src_rate as f64, &[30.0, 60.0, 180.0, 1_000.0, 4_000.0]);
            assert!(response.iter().zip(response_at_source_rate.iter()).any(|(a, b)| (a - b).abs() > 0.01));
            assert!(profile.effective_preamp_db(out_rate as f64) < 0.0); // Auto-Preamp headroom
            let evaluated = profile.evaluate_response_db(out_rate as f64, &[180.0]);
            assert!(evaluated[0].is_finite());

            engine.open_pcm_feeder(0, src_rate, 2, 0, true);
            let src_len = (src_rate as usize).min(48_000);
            let mut source = Vec::with_capacity(src_len * 2);
            for n in 0..src_len {
                let t = n as f64 / src_rate as f64;
                let sub = (2.0 * std::f64::consts::PI * 55.0 * t).sin() * 0.18;
                let bass = (2.0 * std::f64::consts::PI * 180.0 * t).sin() * 0.18;
                let mid = (2.0 * std::f64::consts::PI * 1_000.0 * t).sin() * 0.08;
                let s = (sub + bass + mid).clamp(-0.8, 0.8) as f32;
                source.push(s);
                source.push(s);
            }
            for chunk in source.chunks(2048) {
                let mut off = 0usize;
                while off + 1 < chunk.len() {
                    let pushed = engine.core.decks[0].ring.push_stereo(&chunk[off..]);
                    if pushed == 0 { break; }
                    off += pushed * 2;
                }
            }

            let out_frames = out_rate as usize;
            let mut output = vec![0.0f32; out_frames * 2];
            let mut rendered = 0usize;
            while rendered < out_frames {
                let block = (out_frames - rendered).min(256);
                engine.render_block_f32(
                    &mut output[rendered * 2..(rendered + block) * 2],
                    out_rate,
                );
                rendered += block;
            }

            assert!(output.iter().all(|s| s.is_finite() && *s >= -1.0 && *s <= 1.0));
            // Silent tail + bounded output alone are insufficient: verify real signal, not silence.
            let tail_rms = output[24_000..32_000].iter().map(|s| (*s as f64).powi(2)).sum::<f64>()
                / output[24_000..32_000].len() as f64;
            assert!(tail_rms.sqrt() > 0.02, "src={src_rate} tail_rms={tail_rms}");
        }
    }
}
