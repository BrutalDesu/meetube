use jni::objects::{JByteArray, JByteBuffer, JClass, JFloatArray, JIntArray, JObjectArray, JString};
use jni::sys::{jboolean, jdoubleArray, jint, jlong, JNI_TRUE};
use jni::JNIEnv;

use crate::autoeq::{filter_indices, parse_index_markdown, AutoEqEntry};
use crate::beats::OnsetsTracker;
use crate::spatial::SpatialProcessor;
use crate::stft::FftWorkspace;

pub struct AutoEqCatalog {
    entries: Vec<AutoEqEntry>,
    corpus: Vec<String>,
}

// =========================================================================
// Spatial Audio Engine JNI
// =========================================================================

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeSpatialCreate(
    _env: JNIEnv,
    _class: JClass,
) -> jlong {
    Box::into_raw(Box::new(SpatialProcessor::new())) as jlong
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeSpatialDestroy(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if handle != 0 {
        unsafe {
            drop(Box::from_raw(handle as *mut SpatialProcessor));
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeSpatialConfigure(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    sample_rate: jint,
    surround: jboolean,
) {
    if handle == 0 {
        return;
    }
    let proc = unsafe { &mut *(handle as *mut SpatialProcessor) };
    proc.configure(sample_rate, surround == JNI_TRUE);
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeSpatialReset(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if handle == 0 {
        return;
    }
    let proc = unsafe { &mut *(handle as *mut SpatialProcessor) };
    proc.reset();
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeSpatialProcessDirect(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    input: JByteBuffer,
    in_pos: jint,
    in_len: jint,
    output: JByteBuffer,
    out_pos: jint,
    out_cap: jint,
    is_float: jboolean,
    amount_goal: f32,
    bass_goal: f32,
    wide_goal: f32,
    music_playing: jboolean,
) -> jint {
    if handle == 0 || in_pos < 0 || in_len <= 0 || out_pos < 0 || out_cap <= 0 {
        return 0;
    }
    let Ok(in_ptr) = env.get_direct_buffer_address(&input) else {
        return -1;
    };
    let Ok(in_total) = env.get_direct_buffer_capacity(&input) else {
        return -1;
    };
    let Ok(out_ptr) = env.get_direct_buffer_address(&output) else {
        return -1;
    };
    let Ok(out_total) = env.get_direct_buffer_capacity(&output) else {
        return -1;
    };

    let in_start = in_pos as usize;
    let in_len_u = in_len as usize;
    let out_start = out_pos as usize;
    let out_cap_u = out_cap as usize;
    if in_start.saturating_add(in_len_u) > in_total || out_start.saturating_add(out_cap_u) > out_total {
        return -1;
    }

    let in_slice = unsafe { std::slice::from_raw_parts(in_ptr.add(in_start), in_len_u) };
    let out_slice = unsafe { std::slice::from_raw_parts_mut(out_ptr.add(out_start), out_cap_u) };
    let proc = unsafe { &mut *(handle as *mut SpatialProcessor) };
    let music = music_playing == JNI_TRUE;
    let written = if is_float == JNI_TRUE {
        proc.process_f32_bytes(in_slice, out_slice, amount_goal, bass_goal, wide_goal, music)
    } else {
        proc.process_i16_bytes(in_slice, out_slice, amount_goal, bass_goal, wide_goal, music)
    };
    written as jint
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeSpatialProcessBytes(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    input: JByteArray,
    in_len: jint,
    output: JByteArray,
    is_float: jboolean,
    amount_goal: f32,
    bass_goal: f32,
    wide_goal: f32,
    music_playing: jboolean,
) -> jint {
    if handle == 0 || in_len <= 0 {
        return 0;
    }
    let in_len_u = in_len as usize;
    let Ok(in_vec) = env.convert_byte_array(&input) else {
        return 0;
    };
    if in_vec.len() < in_len_u {
        return 0;
    }
    let Ok(out_arr_len) = env.get_array_length(&output) else {
        return 0;
    };
    let mut out_vec = vec![0u8; out_arr_len.max(0) as usize];
    let proc = unsafe { &mut *(handle as *mut SpatialProcessor) };
    let music = music_playing == JNI_TRUE;
    let written = if is_float == JNI_TRUE {
        proc.process_f32_bytes(
            &in_vec[..in_len_u],
            &mut out_vec,
            amount_goal,
            bass_goal,
            wide_goal,
            music,
        )
    } else {
        proc.process_i16_bytes(
            &in_vec[..in_len_u],
            &mut out_vec,
            amount_goal,
            bass_goal,
            wide_goal,
            music,
        )
    };
    if written > 0 {
        let signed: &[i8] =
            unsafe { std::slice::from_raw_parts(out_vec.as_ptr() as *const i8, written) };
        let _ = env.set_byte_array_region(&output, 0, signed);
    }
    written as jint
}

// =========================================================================
// Karaoke STFT / 6144-point Mixed-Radix FFT JNI
// =========================================================================

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeFft6144(
    env: JNIEnv,
    _class: JClass,
    real: JFloatArray,
    imag: JFloatArray,
    inverse: jboolean,
) {
    let n = crate::stft::NFFT;
    let mut r = vec![0.0f32; n];
    let mut im = vec![0.0f32; n];
    if env.get_float_array_region(&real, 0, &mut r).is_err() {
        return;
    }
    if env.get_float_array_region(&imag, 0, &mut im).is_err() {
        return;
    }
    let mut ws = FftWorkspace::new();
    ws.transform(&mut r, &mut im, inverse == JNI_TRUE);
    let _ = env.set_float_array_region(&real, 0, &r);
    let _ = env.set_float_array_region(&imag, 0, &im);
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeKaraokeAnalyzeChunk(
    env: JNIEnv,
    _class: JClass,
    segment: JFloatArray,
    input_out: JFloatArray,
) {
    let seg_len = 2 * crate::stft::CHUNK;
    let out_len = 4 * crate::stft::DIMF * crate::stft::T;
    let mut seg = vec![0.0f32; seg_len];
    let mut out = vec![0.0f32; out_len];
    if env.get_float_array_region(&segment, 0, &mut seg).is_err() {
        return;
    }
    let mut ws = FftWorkspace::new();
    ws.analyze_chunk(&seg, &mut out);
    let _ = env.set_float_array_region(&input_out, 0, &out);
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeKaraokeSynthesizeChunk(
    env: JNIEnv,
    _class: JClass,
    segment: JFloatArray,
    vocals: JFloatArray,
    instrumental_out: JFloatArray,
    count: jint,
) {
    if count <= 0 {
        return;
    }
    let count_u = count as usize;
    let seg_len = 2 * (crate::stft::TRIM + count_u);
    let voc_len = 4 * crate::stft::DIMF * crate::stft::T;
    let mut seg = vec![0.0f32; seg_len];
    let mut voc = vec![0.0f32; voc_len];
    let mut out = vec![0.0f32; 2 * count_u];
    if env.get_float_array_region(&segment, 0, &mut seg).is_err() {
        return;
    }
    if env.get_float_array_region(&vocals, 0, &mut voc).is_err() {
        return;
    }
    let mut ws = FftWorkspace::new();
    ws.synthesize_chunk(&seg, &voc, &mut out, count_u);
    let _ = env.set_float_array_region(&instrumental_out, 0, &out);
}

// =========================================================================
// Beat Grid Onset Tracker & Autocorrelation Solver JNI
// =========================================================================

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeBeatsCreate(
    _env: JNIEnv,
    _class: JClass,
    sample_rate: jint,
) -> jlong {
    Box::into_raw(Box::new(OnsetsTracker::new(sample_rate))) as jlong
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeBeatsDestroy(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if handle != 0 {
        unsafe {
            drop(Box::from_raw(handle as *mut OnsetsTracker));
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeBeatsFeedF32(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    samples: JFloatArray,
    count: jint,
) -> jint {
    if handle == 0 || count <= 0 {
        return 0;
    }
    let count_u = count as usize;
    let mut buf = vec![0.0f32; count_u];
    if env.get_float_array_region(&samples, 0, &mut buf).is_err() {
        return 0;
    }
    let tracker = unsafe { &mut *(handle as *mut OnsetsTracker) };
    tracker.feed_f32(&buf);
    tracker.values.len() as jint
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeBeatsFeedI16Direct(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    buf: JByteBuffer,
    pos: jint,
    len_bytes: jint,
    channels: jint,
) -> jint {
    if handle == 0 || pos < 0 || len_bytes <= 0 {
        return 0;
    }
    let Ok(ptr) = env.get_direct_buffer_address(&buf) else {
        return -1;
    };
    let Ok(cap) = env.get_direct_buffer_capacity(&buf) else {
        return -1;
    };
    let start = pos as usize;
    let len_u = len_bytes as usize;
    if start.saturating_add(len_u) > cap {
        return -1;
    }
    let bytes = unsafe { std::slice::from_raw_parts(ptr.add(start), len_u) };
    let tracker = unsafe { &mut *(handle as *mut OnsetsTracker) };
    tracker.feed_i16_bytes(bytes, channels.max(1) as usize);
    tracker.values.len() as jint
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeBeatsFeedI16Bytes(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    bytes: JByteArray,
    len_bytes: jint,
    channels: jint,
) -> jint {
    if handle == 0 || len_bytes <= 0 {
        return 0;
    }
    let len_u = len_bytes as usize;
    let Ok(buf) = env.convert_byte_array(&bytes) else {
        return 0;
    };
    if buf.len() < len_u {
        return 0;
    }
    let tracker = unsafe { &mut *(handle as *mut OnsetsTracker) };
    tracker.feed_i16_bytes(&buf[..len_u], channels.max(1) as usize);
    tracker.values.len() as jint
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeBeatsSize(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jint {
    if handle == 0 {
        return 0;
    }
    let tracker = unsafe { &*(handle as *mut OnsetsTracker) };
    tracker.values.len() as jint
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeBeatsValues<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> JFloatArray<'local> {
    let empty = env.new_float_array(0).expect("alloc float array");
    if handle == 0 {
        return empty;
    }
    let tracker = unsafe { &*(handle as *mut OnsetsTracker) };
    let Ok(arr) = env.new_float_array(tracker.values.len() as jint) else {
        return empty;
    };
    let _ = env.set_float_array_region(&arr, 0, &tracker.values);
    arr
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeBeatsAnalyze(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    first_ms: f64,
) -> jdoubleArray {
    if handle == 0 {
        return std::ptr::null_mut();
    }
    let tracker = unsafe { &*(handle as *mut OnsetsTracker) };
    let Some(grid) = tracker.analyze(first_ms) else {
        return std::ptr::null_mut();
    };
    let mut packed = Vec::with_capacity(3 + grid.levels.len());
    packed.push(grid.period_ms);
    packed.push(grid.first_ms);
    packed.push(grid.strength);
    packed.extend_from_slice(&grid.levels);
    let Ok(arr) = env.new_double_array(packed.len() as jint) else {
        return std::ptr::null_mut();
    };
    let _ = env.set_double_array_region(&arr, 0, &packed);
    arr.into_raw()
}

// =========================================================================
// AutoEq INDEX.md Parser & Multi-Word Filter JNI
// =========================================================================

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeAutoEqCreate(
    mut env: JNIEnv,
    _class: JClass,
    markdown: JString,
) -> jlong {
    let Ok(text) = env.get_string(&markdown) else {
        return 0;
    };
    let s = text.to_str().unwrap_or("");
    let entries = parse_index_markdown(s);
    let corpus = entries.iter().map(|e| e.search_lower.clone()).collect();
    Box::into_raw(Box::new(AutoEqCatalog { entries, corpus })) as jlong
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeAutoEqDestroy(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if handle != 0 {
        unsafe {
            drop(Box::from_raw(handle as *mut AutoEqCatalog));
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeAutoEqPackEntries<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> JObjectArray<'local> {
    let str_class = env.find_class("java/lang/String").expect("String class");
    if handle == 0 {
        return env
            .new_object_array(0, &str_class, JString::default())
            .expect("empty String[]");
    }
    let cat = unsafe { &*(handle as *mut AutoEqCatalog) };
    let total = (cat.entries.len() * 3) as jint;
    let out = env
        .new_object_array(total, &str_class, JString::default())
        .expect("packed String[]");
    for (i, entry) in cat.entries.iter().enumerate() {
        let base = (i * 3) as jint;
        if let Ok(s) = env.new_string(&entry.name) {
            let _ = env.set_object_array_element(&out, base, s);
        }
        if let Ok(s) = env.new_string(&entry.path) {
            let _ = env.set_object_array_element(&out, base + 1, s);
        }
        if let Ok(s) = env.new_string(&entry.source) {
            let _ = env.set_object_array_element(&out, base + 2, s);
        }
    }
    out
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeAutoEqFilter<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    query_lower: JString<'local>,
) -> JIntArray<'local> {
    let empty = env.new_int_array(0).expect("alloc int array");
    if handle == 0 {
        return empty;
    }
    let Ok(q) = env.get_string(&query_lower) else {
        return empty;
    };
    let cat = unsafe { &*(handle as *mut AutoEqCatalog) };
    let indices = filter_indices(&cat.corpus, q.to_str().unwrap_or(""));
    let Ok(arr) = env.new_int_array(indices.len() as jint) else {
        return empty;
    };
    let _ = env.set_int_array_region(&arr, 0, &indices);
    arr
}
