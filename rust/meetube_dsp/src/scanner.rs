use std::fs;
use std::path::Path;

use lofty::file::{AudioFile, TaggedFileExt};
use lofty::probe::Probe;
use lofty::tag::{Accessor, ItemKey};

#[derive(Clone, Debug)]
pub struct ScannedTrack {
    pub path: String,
    pub title: String,
    pub artist: String,
    pub album: String,
    pub track_number: u32,
    pub duration_ms: u64,
    pub sample_rate_hz: u32,
    pub bit_depth: u8,
    pub channels: u8,
    pub bitrate_kbps: u32,
    pub codec: String,
    pub lyrics: Option<String>,
    pub has_artwork: bool,
}

fn is_supported_audio_ext(path: &Path) -> bool {
    let Some(ext) = path.extension().and_then(|e| e.to_str()) else {
        return false;
    };
    matches!(
        ext.to_ascii_lowercase().as_str(),
        "flac" | "wav" | "aiff" | "aif" | "mp3" | "m4a" | "aac" | "alac" | "ogg" | "opus" | "wv" | "mka"
    )
}

fn codec_label(file_type: lofty::file::FileType, path: &Path) -> String {
    use lofty::file::FileType;
    match file_type {
        FileType::Flac => "FLAC".to_string(),
        FileType::Wav => "WAV".to_string(),
        FileType::Aiff => "AIFF".to_string(),
        FileType::Mpeg => "MP3".to_string(),
        FileType::Mp4 => {
            if path
                .extension()
                .and_then(|e| e.to_str())
                .map(|s| s.eq_ignore_ascii_case("alac"))
                .unwrap_or(false)
            {
                "ALAC".to_string()
            } else {
                "AAC".to_string()
            }
        }
        FileType::Opus => "OPUS".to_string(),
        FileType::Vorbis => "VORBIS".to_string(),
        FileType::WavPack => "WV".to_string(),
        FileType::Aac => "AAC".to_string(),
        _ => path
            .extension()
            .and_then(|e| e.to_str())
            .unwrap_or("AUDIO")
            .to_ascii_uppercase(),
    }
}

pub fn inspect_audio_file(path: &Path) -> Option<ScannedTrack> {
    if !path.is_file() {
        return None;
    }
    let tagged = Probe::open(path).ok()?.read().ok()?;

    let props = tagged.properties();
    let duration_ms = props.duration().as_millis() as u64;
    let sample_rate_hz = props.sample_rate().unwrap_or(0);
    let bit_depth = props.bit_depth().unwrap_or(0);
    let channels = props.channels().unwrap_or(0);
    let bitrate_kbps = props.overall_bitrate().or(props.audio_bitrate()).unwrap_or(0);

    let fallback_title = path
        .file_stem()
        .and_then(|s| s.to_str())
        .unwrap_or("Unknown Track")
        .to_string();

    let tag = tagged.primary_tag().or_else(|| tagged.first_tag());
    let title = tag
        .and_then(|t| t.title())
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .unwrap_or(fallback_title);
    let artist = tag
        .and_then(|t| t.artist())
        .map(|s| s.trim().to_string())
        .unwrap_or_default();
    let album = tag
        .and_then(|t| t.album())
        .map(|s| s.trim().to_string())
        .unwrap_or_default();
    let track_number = tag.and_then(|t| t.track()).unwrap_or(0);

    let mut lyrics: Option<String> = None;
    let mut has_artwork = false;
    for t in tagged.tags() {
        if !t.pictures().is_empty() {
            has_artwork = true;
        }
        if lyrics.is_none() {
            if let Some(val) = t.get_string(ItemKey::Lyrics) {
                let trimmed = val.trim();
                if !trimmed.is_empty() {
                    lyrics = Some(trimmed.to_string());
                }
            }
        }
    }

    Some(ScannedTrack {
        path: path.to_string_lossy().into_owned(),
        title,
        artist,
        album,
        track_number,
        duration_ms,
        sample_rate_hz,
        bit_depth,
        channels,
        bitrate_kbps,
        codec: codec_label(tagged.file_type(), path),
        lyrics,
        has_artwork,
    })
}

pub fn extract_artwork_bytes(path: &Path) -> Option<Vec<u8>> {
    let tagged = Probe::open(path).ok()?.read().ok()?;
    for t in tagged.tags() {
        if let Some(pic) = t.pictures().first() {
            let data = pic.data();
            if !data.is_empty() {
                return Some(data.to_vec());
            }
        }
    }
    None
}

pub fn scan_library_folder(root: &Path) -> Vec<ScannedTrack> {
    let mut results = Vec::new();
    let mut stack = vec![root.to_path_buf()];
    while let Some(dir) = stack.pop() {
        let Ok(entries) = fs::read_dir(&dir) else {
            continue;
        };
        for entry in entries.flatten() {
            let Ok(ft) = entry.file_type() else {
                continue;
            };
            let path = entry.path();
            if let Some(name) = path.file_name().and_then(|s| s.to_str()) {
                if name.starts_with('.') {
                    continue;
                }
            }
            if ft.is_dir() && !ft.is_symlink() {
                stack.push(path);
            } else if ft.is_file() && is_supported_audio_ext(&path) {
                if let Some(track) = inspect_audio_file(&path) {
                    results.push(track);
                }
            }
        }
    }
    results.sort_by(|a, b| a.path.cmp(&b.path));
    results
}

fn push_json_escaped(out: &mut String, s: &str) {
    out.push('"');
    for ch in s.chars() {
        match ch {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            c if (c as u32) < 0x20 => {
                out.push_str(&format!("\\u{:04x}", c as u32));
            }
            c => out.push(c),
        }
    }
    out.push('"');
}

pub fn track_to_json(t: &ScannedTrack) -> String {
    let mut out = String::with_capacity(256);
    out.push('{');
    out.push_str("\"path\":");
    push_json_escaped(&mut out, &t.path);
    out.push_str(",\"title\":");
    push_json_escaped(&mut out, &t.title);
    out.push_str(",\"artist\":");
    push_json_escaped(&mut out, &t.artist);
    out.push_str(",\"album\":");
    push_json_escaped(&mut out, &t.album);
    out.push_str(&format!(",\"track\":{}", t.track_number));
    out.push_str(&format!(",\"durationMs\":{}", t.duration_ms));
    out.push_str(&format!(",\"sampleRate\":{}", t.sample_rate_hz));
    out.push_str(&format!(",\"bitDepth\":{}", t.bit_depth));
    out.push_str(&format!(",\"channels\":{}", t.channels));
    out.push_str(&format!(",\"bitrate\":{}", t.bitrate_kbps));
    out.push_str(",\"codec\":");
    push_json_escaped(&mut out, &t.codec);
    out.push_str(&format!(",\"hasArtwork\":{}", t.has_artwork));
    if let Some(ref lyr) = t.lyrics {
        out.push_str(",\"lyrics\":");
        push_json_escaped(&mut out, lyr);
    }
    out.push('}');
    out
}

pub fn tracks_to_json_array(tracks: &[ScannedTrack]) -> String {
    let mut out = String::with_capacity(tracks.len().saturating_mul(256).max(2));
    out.push('[');
    for (i, t) in tracks.iter().enumerate() {
        if i > 0 {
            out.push(',');
        }
        out.push_str(&track_to_json(t));
    }
    out.push(']');
    out
}
