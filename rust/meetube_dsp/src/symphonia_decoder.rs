use std::collections::VecDeque;
use std::fs::File;
use std::io::{self, Read, Seek, SeekFrom};
use std::sync::atomic::{AtomicBool, AtomicI32, AtomicI64, AtomicU32, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::time::Duration;

use symphonia::core::audio::{AudioBufferRef, Signal};
use symphonia::core::codecs::{CodecType, DecoderOptions, CODEC_TYPE_NULL};
use symphonia::core::conv::FromSample;
use symphonia::core::formats::{FormatOptions, SeekMode, SeekTo};
use symphonia::core::io::{MediaSource, MediaSourceStream};
use symphonia::core::meta::MetadataOptions;
use symphonia::core::probe::Hint;

use crate::ringbuf::{SpscRingBuffer, RING_CAPACITY_FRAMES};

/// Lock-guarded streaming chunk buffer implementing `symphonia::core::io::MediaSource`
/// for compressed HTTP / OpenSubsonic Hi-Res audio streams pushed from OkHttp/network threads.
pub struct CompressedPipe {
    state: Mutex<PipeState>,
    cv: Condvar,
}

struct PipeState {
    chunks: VecDeque<Vec<u8>>,
    front_offset: usize,
    pos: u64,
    eof: bool,
    aborted: bool,
}

impl CompressedPipe {
    pub fn new() -> Self {
        Self {
            state: Mutex::new(PipeState {
                chunks: VecDeque::new(),
                front_offset: 0,
                pos: 0,
                eof: false,
                aborted: false,
            }),
            cv: Condvar::new(),
        }
    }

    pub fn push(&self, data: &[u8]) {
        if data.is_empty() {
            return;
        }
        let mut g = self.state.lock().unwrap_or_else(|e| e.into_inner());
        if g.aborted {
            return;
        }
        g.chunks.push_back(data.to_vec());
        self.cv.notify_all();
    }

    pub fn finish(&self) {
        let mut g = self.state.lock().unwrap_or_else(|e| e.into_inner());
        g.eof = true;
        self.cv.notify_all();
    }

    pub fn abort(&self) {
        let mut g = self.state.lock().unwrap_or_else(|e| e.into_inner());
        g.aborted = true;
        g.eof = true;
        g.chunks.clear();
        self.cv.notify_all();
    }
}

pub struct PipeSource(pub Arc<CompressedPipe>);

impl Read for PipeSource {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let mut g = self.0.state.lock().unwrap_or_else(|e| e.into_inner());
        loop {
            if g.aborted {
                return Ok(0);
            }
            let front_info = if let Some(front) = g.chunks.front() {
                let avail = front.len().saturating_sub(g.front_offset);
                if avail > 0 {
                    let take = avail.min(buf.len());
                    buf[..take].copy_from_slice(&front[g.front_offset..g.front_offset + take]);
                    Some((take, front.len()))
                } else {
                    Some((0, front.len()))
                }
            } else {
                None
            };
            if let Some((take, front_len)) = front_info {
                if take > 0 {
                    g.front_offset += take;
                    g.pos += take as u64;
                    if g.front_offset >= front_len {
                        g.chunks.pop_front();
                        g.front_offset = 0;
                    }
                    return Ok(take);
                }
                g.chunks.pop_front();
                g.front_offset = 0;
                continue;
            }
            if g.eof {
                return Ok(0);
            }
            g = self.0.cv.wait(g).unwrap_or_else(|e| e.into_inner());
        }
    }
}

impl Seek for PipeSource {
    fn seek(&mut self, _pos: SeekFrom) -> io::Result<u64> {
        Err(io::Error::new(
            io::ErrorKind::Unsupported,
            "streaming pipe is non-seekable",
        ))
    }
}

impl MediaSource for PipeSource {
    fn is_seekable(&self) -> bool {
        false
    }

    fn byte_len(&self) -> Option<u64> {
        None
    }
}

#[derive(Clone, Debug, Default)]
pub struct DecodedTrackInfo {
    pub sample_rate: i32,
    pub channels: i32,
    pub bits_per_sample: i32,
    pub duration_ms: u64,
    pub codec_label: String,
    pub silence_start_ms: u64,
    pub silence_end_ms: u64,
}

pub struct DeckMetadata {
    pub sample_rate: AtomicI32,
    pub channels: AtomicI32,
    pub bits_per_sample: AtomicI32,
    pub duration_ms: AtomicU64,
    pub silence_start_ms: AtomicU64,
    pub silence_end_ms: AtomicU64,
    pub ready: AtomicBool,
    pub failed: AtomicBool,
    pub codec_code: AtomicU32, // 0=Unknown,1=FLAC,2=WAV,3=MP3,4=AAC,5=ALAC,6=Vorbis,7=Opus
}

impl DeckMetadata {
    pub fn new() -> Self {
        Self {
            sample_rate: AtomicI32::new(48_000),
            channels: AtomicI32::new(2),
            bits_per_sample: AtomicI32::new(16),
            duration_ms: AtomicU64::new(0),
            silence_start_ms: AtomicU64::new(0),
            silence_end_ms: AtomicU64::new(0),
            ready: AtomicBool::new(false),
            failed: AtomicBool::new(false),
            codec_code: AtomicU32::new(0),
        }
    }

    pub fn reset(&self) {
        self.sample_rate.store(48_000, Ordering::Release);
        self.channels.store(2, Ordering::Release);
        self.bits_per_sample.store(16, Ordering::Release);
        self.duration_ms.store(0, Ordering::Release);
        self.silence_start_ms.store(0, Ordering::Release);
        self.silence_end_ms.store(0, Ordering::Release);
        self.ready.store(false, Ordering::Release);
        self.failed.store(false, Ordering::Release);
        self.codec_code.store(0, Ordering::Release);
    }

    pub fn codec_name(&self) -> &'static str {
        match self.codec_code.load(Ordering::Acquire) {
            1 => "FLAC",
            2 => "WAV",
            3 => "MP3",
            4 => "AAC",
            5 => "ALAC",
            6 => "VORBIS",
            7 => "OPUS",
            _ => "PCM",
        }
    }
}

fn codec_to_code(ct: CodecType) -> u32 {
    use symphonia::core::codecs::*;
    match ct {
        CODEC_TYPE_FLAC => 1,
        CODEC_TYPE_PCM_S16LE
        | CODEC_TYPE_PCM_S16BE
        | CODEC_TYPE_PCM_S24LE
        | CODEC_TYPE_PCM_S24BE
        | CODEC_TYPE_PCM_S32LE
        | CODEC_TYPE_PCM_S32BE
        | CODEC_TYPE_PCM_F32LE
        | CODEC_TYPE_PCM_F32BE
        | CODEC_TYPE_PCM_F64LE
        | CODEC_TYPE_PCM_F64BE
        | CODEC_TYPE_PCM_U8 => 2,
        CODEC_TYPE_MP3 | CODEC_TYPE_MP2 | CODEC_TYPE_MP1 => 3,
        CODEC_TYPE_AAC => 4,
        CODEC_TYPE_ALAC => 5,
        CODEC_TYPE_VORBIS => 6,
        CODEC_TYPE_OPUS => 7,
        _ => 0,
    }
}

pub enum DecoderInput {
    Path(String),
    #[cfg(unix)]
    Fd(i32),
    Pipe(Arc<CompressedPipe>, String),
}

pub fn decode_to_ring(
    input: DecoderInput,
    hint_ext: &str,
    ring: Arc<SpscRingBuffer>,
    meta: Arc<DeckMetadata>,
    stop: Arc<AtomicBool>,
    seek_ms: Arc<AtomicI64>,
    wake_tx: Arc<(Mutex<()>, Condvar)>,
    onset_tracker: Option<Arc<Mutex<crate::beats::OnsetsTracker>>>,
) {
    let mut hint = Hint::new();
    let ext = hint_ext.trim().trim_start_matches('.');
    if !ext.is_empty() {
        hint.with_extension(ext);
    }

    let mss: MediaSourceStream = match input {
        DecoderInput::Path(path) => match File::open(&path) {
            Ok(f) => MediaSourceStream::new(Box::new(f), Default::default()),
            Err(_) => {
                meta.failed.store(true, Ordering::Release);
                ring.eos.store(true, Ordering::Release);
                return;
            }
        },
        #[cfg(unix)]
        DecoderInput::Fd(fd) => {
            use std::os::unix::io::FromRawFd;
            let f = unsafe { File::from_raw_fd(fd) };
            MediaSourceStream::new(Box::new(f), Default::default())
        }
        DecoderInput::Pipe(pipe, ext_hint) => {
            if !ext_hint.is_empty() {
                hint.with_extension(ext_hint.trim_start_matches('.'));
            }
            MediaSourceStream::new(Box::new(PipeSource(pipe)), Default::default())
        }
    };

    let format_opts = FormatOptions {
        enable_gapless: true,
        ..Default::default()
    };
    let meta_opts = MetadataOptions::default();

    let Ok(mut probed) = symphonia::default::get_probe().format(&hint, mss, &format_opts, &meta_opts)
    else {
        meta.failed.store(true, Ordering::Release);
        ring.eos.store(true, Ordering::Release);
        return;
    };

    let Some(track) = probed
        .format
        .tracks()
        .iter()
        .find(|t| t.codec_params.codec != CODEC_TYPE_NULL)
    else {
        meta.failed.store(true, Ordering::Release);
        ring.eos.store(true, Ordering::Release);
        return;
    };

    let track_id = track.id;
    let cp = track.codec_params.clone();
    let sr = cp.sample_rate.unwrap_or(48_000) as i32;
    let ch = cp.channels.map(|c| c.count()).unwrap_or(2) as i32;
    let bits = cp.bits_per_sample.unwrap_or(16) as i32;
    let duration_ms = match (cp.n_frames, cp.sample_rate) {
        (Some(n), Some(r)) if r > 0 => (n.saturating_mul(1000)) / (r as u64),
        _ => 0,
    };

    ring.hard_reset(sr, 0);
    meta.sample_rate.store(sr.max(8_000), Ordering::Release);
    meta.channels.store(ch.max(1), Ordering::Release);
    meta.bits_per_sample.store(bits.max(16), Ordering::Release);
    meta.duration_ms.store(duration_ms, Ordering::Release);
    meta.codec_code.store(codec_to_code(cp.codec), Ordering::Release);
    meta.ready.store(true, Ordering::Release);

    if let Some(ref tracker) = onset_tracker {
        if let Ok(mut t) = tracker.lock() {
            *t = crate::beats::OnsetsTracker::new(sr);
        }
    }

    let dec_opts = DecoderOptions::default();
    let Ok(mut decoder) = symphonia::default::get_codecs().make(&cp, &dec_opts) else {
        meta.failed.store(true, Ordering::Release);
        ring.eos.store(true, Ordering::Release);
        return;
    };

    let mut stereo_scratch: Vec<f32> = Vec::with_capacity(8192);
    let mut mono_scratch: Vec<f32> = Vec::with_capacity(4096);
    let mut found_non_silence_start = false;
    let mut decoded_frames_total: u64 = 0;

    while !stop.load(Ordering::Acquire) {
        let req_seek = seek_ms.swap(-1, Ordering::AcqRel);
        if req_seek >= 0 {
            let secs = (req_seek as u64) / 1000;
            let frac = ((req_seek as u64) % 1000) as f64 / 1000.0;
            if let Ok(seeked) = probed.format.seek(
                SeekMode::Accurate,
                SeekTo::Time {
                    time: symphonia::core::units::Time::new(secs, frac),
                    track_id: Some(track_id),
                },
            ) {
                decoder.reset();
                let new_frames = (req_seek as u64).saturating_mul(sr as u64) / 1000;
                let actual_frames = cp
                    .time_base
                    .map(|tb| {
                        let t = tb.calc_time(seeked.actual_ts);
                        ((t.seconds as f64 + t.frac) * sr as f64).round().max(0.0) as u64
                    })
                    .unwrap_or(new_frames);
                ring.request_flush(actual_frames);
                decoded_frames_total = actual_frames;
            }
        }

        let packet = match probed.format.next_packet() {
            Ok(p) => p,
            Err(symphonia::core::errors::Error::IoError(err))
                if err.kind() == io::ErrorKind::UnexpectedEof =>
            {
                break;
            }
            Err(symphonia::core::errors::Error::ResetRequired) => {
                decoder.reset();
                continue;
            }
            Err(_) => break,
        };

        if packet.track_id() != track_id {
            continue;
        }

        let decoded = match decoder.decode(&packet) {
            Ok(d) => d,
            Err(symphonia::core::errors::Error::DecodeError(_)) => continue,
            Err(_) => break,
        };

        stereo_scratch.clear();
        mono_scratch.clear();
        extract_stereo_f32(&decoded, &mut stereo_scratch, &mut mono_scratch);
        let frames = stereo_scratch.len() / 2;
        if frames == 0 {
            continue;
        }

        // Detect leading and trailing silence threshold (~ -52 dBFS => rms >= 0.0025)
        let mut frame_rms_acc = 0.0f64;
        for &m in &mono_scratch {
            frame_rms_acc += (m as f64) * (m as f64);
        }
        let rms = (frame_rms_acc / frames as f64).sqrt();
        let pos_ms = decoded_frames_total.saturating_mul(1000) / (sr.max(1) as u64);
        if rms >= 0.0025 {
            if !found_non_silence_start {
                found_non_silence_start = true;
                meta.silence_start_ms.store(pos_ms, Ordering::Release);
            }
            let end_ms = (decoded_frames_total + frames as u64).saturating_mul(1000)
                / (sr.max(1) as u64);
            meta.silence_end_ms.store(end_ms, Ordering::Release);
        }
        decoded_frames_total += frames as u64;

        if let Some(ref tracker) = onset_tracker {
            if let Ok(mut t) = tracker.lock() {
                t.feed_f32(&mono_scratch);
            }
        }

        let mut pushed = 0usize;
        while pushed < frames && !stop.load(Ordering::Acquire) {
            if seek_ms.load(Ordering::Acquire) >= 0 {
                break;
            }
            let written = ring.push_stereo(&stereo_scratch[pushed * 2..]);
            pushed += written;
            if pushed < frames {
                // Keep buffer comfortably primed without spinning CPU
                let (lock, cv) = &*wake_tx;
                let g = lock.lock().unwrap_or_else(|e| e.into_inner());
                let _ = cv.wait_timeout(g, Duration::from_millis(12));
                if ring.available_frames() > RING_CAPACITY_FRAMES - 1024 {
                    continue;
                }
            }
        }
    }

    if !stop.load(Ordering::Acquire) {
        if duration_ms == 0 && decoded_frames_total > 0 {
            let final_ms = decoded_frames_total.saturating_mul(1000) / (sr.max(1) as u64);
            meta.duration_ms.store(final_ms, Ordering::Release);
        }
        ring.eos.store(true, Ordering::Release);
    }
}

/// Synchronously decodes a small in-memory buffer or local file via Symphonia (useful for unit tests
/// and offline silence/beat analysis without async worker threads).
pub fn decode_bytes_sync(
    bytes: &[u8],
    ext_hint: &str,
) -> Option<(DecodedTrackInfo, Vec<f32>)> {
    let mut hint = Hint::new();
    let ext = ext_hint.trim().trim_start_matches('.');
    if !ext.is_empty() {
        hint.with_extension(ext);
    }
    let cursor = io::Cursor::new(bytes.to_vec());
    let mss = MediaSourceStream::new(Box::new(cursor), Default::default());
    let probed = symphonia::default::get_probe()
        .format(&hint, mss, &FormatOptions::default(), &MetadataOptions::default())
        .ok()?;
    let track = probed
        .format
        .tracks()
        .iter()
        .find(|t| t.codec_params.codec != CODEC_TYPE_NULL)?
        .clone();
    let track_id = track.id;
    let cp = track.codec_params.clone();
    let sr = cp.sample_rate.unwrap_or(48_000) as i32;
    let ch = cp.channels.map(|c| c.count()).unwrap_or(2) as i32;
    let bits = cp.bits_per_sample.unwrap_or(16) as i32;
    let mut format = probed.format;
    let mut decoder = symphonia::default::get_codecs()
        .make(&cp, &DecoderOptions::default())
        .ok()?;

    let mut out_stereo = Vec::new();
    let mut mono = Vec::new();
    while let Ok(pkt) = format.next_packet() {
        if pkt.track_id() != track_id {
            continue;
        }
        if let Ok(decoded) = decoder.decode(&pkt) {
            extract_stereo_f32(&decoded, &mut out_stereo, &mut mono);
        }
    }
    let total_frames = out_stereo.len() / 2;
    let duration_ms = (total_frames as u64).saturating_mul(1000) / (sr.max(1) as u64);
    let codec_label = match codec_to_code(cp.codec) {
        1 => "FLAC",
        2 => "WAV",
        3 => "MP3",
        4 => "AAC",
        5 => "ALAC",
        6 => "VORBIS",
        7 => "OPUS",
        _ => "PCM",
    }
    .to_string();

    Some((
        DecodedTrackInfo {
            sample_rate: sr,
            channels: ch,
            bits_per_sample: bits,
            duration_ms,
            codec_label,
            silence_start_ms: 0,
            silence_end_ms: duration_ms,
        },
        out_stereo,
    ))
}

fn push_converted<S: symphonia::core::sample::Sample>(
    buf: &symphonia::core::audio::AudioBuffer<S>,
    out_stereo: &mut Vec<f32>,
    out_mono: &mut Vec<f32>,
) where
    f32: FromSample<S>,
{
    let n = buf.frames();
    let ch = buf.spec().channels.count();
    if n == 0 || ch == 0 {
        return;
    }
    out_stereo.reserve(n * 2);
    out_mono.reserve(n);
    if ch == 1 {
        let p0 = buf.chan(0);
        for &s in p0 {
            let f = f32::from_sample(s);
            out_stereo.push(f);
            out_stereo.push(f);
            out_mono.push(f);
        }
    } else {
        let l = buf.chan(0);
        let r = buf.chan(1);
        for i in 0..n {
            let fl = f32::from_sample(l[i]);
            let fr = f32::from_sample(r[i]);
            out_stereo.push(fl);
            out_stereo.push(fr);
            out_mono.push(0.5 * (fl + fr));
        }
    }
}

fn extract_stereo_f32(
    decoded: &AudioBufferRef<'_>,
    out_stereo: &mut Vec<f32>,
    out_mono: &mut Vec<f32>,
) {
    match decoded {
        AudioBufferRef::F32(b) => push_converted(b, out_stereo, out_mono),
        AudioBufferRef::F64(b) => {
            let n = b.frames();
            let ch = b.spec().channels.count();
            if n == 0 || ch == 0 {
                return;
            }
            if ch == 1 {
                for &s in b.chan(0) {
                    let f = s as f32;
                    out_stereo.push(f);
                    out_stereo.push(f);
                    out_mono.push(f);
                }
            } else {
                let l = b.chan(0);
                let r = b.chan(1);
                for i in 0..n {
                    let fl = l[i] as f32;
                    let fr = r[i] as f32;
                    out_stereo.push(fl);
                    out_stereo.push(fr);
                    out_mono.push(0.5 * (fl + fr));
                }
            }
        }
        AudioBufferRef::S32(b) => push_converted(b, out_stereo, out_mono),
        AudioBufferRef::S24(b) => push_converted(b, out_stereo, out_mono),
        AudioBufferRef::S16(b) => push_converted(b, out_stereo, out_mono),
        AudioBufferRef::S8(b) => push_converted(b, out_stereo, out_mono),
        AudioBufferRef::U32(b) => push_converted(b, out_stereo, out_mono),
        AudioBufferRef::U24(b) => push_converted(b, out_stereo, out_mono),
        AudioBufferRef::U16(b) => push_converted(b, out_stereo, out_mono),
        AudioBufferRef::U8(b) => push_converted(b, out_stereo, out_mono),
    }
}
