use jni::objects::{
    JBooleanArray, JByteArray, JByteBuffer, JClass, JDoubleArray, JFloatArray, JIntArray,
    JObjectArray, JString,
};
use jni::sys::{jboolean, jdouble, jdoubleArray, jint, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;

use crate::autoeq::{filter_indices, parse_index_markdown, AutoEqEntry};
use crate::beats::{is_global_beats_active, set_global_beats_active, OnsetsTracker};
use crate::engine::MasterChainProcessor;
use crate::eq::{BandSpec, FilterType, ParametricEqProcessor, ParametricEqProfile};
use crate::spatial::SpatialProcessor;
use crate::spectrum::{
    is_global_spectrum_active, set_global_spectrum_active, SpectrumAnalyzer, SPECTRUM_BANDS,
};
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
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeBeatsSetActive(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    active: jboolean,
) {
    if handle != 0 {
        let tracker = unsafe { &mut *(handle as *mut OnsetsTracker) };
        tracker.set_active(active == JNI_TRUE);
    }
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeBeatsSetGlobalActive(
    _env: JNIEnv,
    _class: JClass,
    active: jboolean,
) {
    set_global_beats_active(active == JNI_TRUE);
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeBeatsIsGlobalActive(
    _env: JNIEnv,
    _class: JClass,
) -> jboolean {
    if is_global_beats_active() {
        JNI_TRUE
    } else {
        JNI_FALSE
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
    let tracker = unsafe { &mut *(handle as *mut OnsetsTracker) };
    if !tracker.is_active() {
        return tracker.values.len() as jint;
    }
    let count_u = count as usize;
    let mut buf = vec![0.0f32; count_u];
    if env.get_float_array_region(&samples, 0, &mut buf).is_err() {
        return 0;
    }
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
    let tracker = unsafe { &mut *(handle as *mut OnsetsTracker) };
    if !tracker.is_active() {
        return tracker.values.len() as jint;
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
    let tracker = unsafe { &mut *(handle as *mut OnsetsTracker) };
    if !tracker.is_active() {
        return tracker.values.len() as jint;
    }
    let len_u = len_bytes as usize;
    let Ok(buf) = env.convert_byte_array(&bytes) else {
        return 0;
    };
    if buf.len() < len_u {
        return 0;
    }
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

// =========================================================================
// 64-bit Studio Parametric EQ Engine & EqualizerAPO Bridge JNI
// =========================================================================

fn read_profile_from_jni(
    env: &JNIEnv,
    preamp_db: jdouble,
    auto_preamp: jboolean,
    bypassed: jboolean,
    enabled: &JBooleanArray,
    types: &JIntArray,
    freqs_hz: &JDoubleArray,
    gains_db: &JDoubleArray,
    qs: &JDoubleArray,
) -> ParametricEqProfile {
    let n = env
        .get_array_length(freqs_hz)
        .unwrap_or(0)
        .min(env.get_array_length(gains_db).unwrap_or(0))
        .min(env.get_array_length(qs).unwrap_or(0))
        .min(env.get_array_length(types).unwrap_or(0))
        .min(env.get_array_length(enabled).unwrap_or(0))
        .clamp(0, crate::eq::MAX_BANDS as jint) as usize;
    let mut en_buf = vec![0u8; n];
    let mut ty_buf = vec![0i32; n];
    let mut f_buf = vec![0.0f64; n];
    let mut g_buf = vec![0.0f64; n];
    let mut q_buf = vec![0.0f64; n];
    if n > 0 {
        let _ = env.get_boolean_array_region(enabled, 0, &mut en_buf);
        let _ = env.get_int_array_region(types, 0, &mut ty_buf);
        let _ = env.get_double_array_region(freqs_hz, 0, &mut f_buf);
        let _ = env.get_double_array_region(gains_db, 0, &mut g_buf);
        let _ = env.get_double_array_region(qs, 0, &mut q_buf);
    }
    let mut bands = Vec::with_capacity(n);
    for i in 0..n {
        bands.push(BandSpec::new(
            en_buf[i] != 0,
            FilterType::from_i32(ty_buf[i]),
            f_buf[i],
            g_buf[i],
            q_buf[i],
        ));
    }
    ParametricEqProfile {
        preamp_db,
        auto_preamp: auto_preamp == JNI_TRUE,
        bypassed: bypassed == JNI_TRUE,
        bands,
    }
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEqCreate(
    _env: JNIEnv,
    _class: JClass,
    sample_rate: jint,
    channels: jint,
) -> jlong {
    Box::into_raw(Box::new(ParametricEqProcessor::new(sample_rate, channels))) as jlong
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEqDestroy(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if handle != 0 {
        unsafe {
            drop(Box::from_raw(handle as *mut ParametricEqProcessor));
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEqConfigure(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    sample_rate: jint,
    channels: jint,
) {
    if handle == 0 {
        return;
    }
    let proc = unsafe { &mut *(handle as *mut ParametricEqProcessor) };
    proc.configure(sample_rate, channels);
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEqReset(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if handle == 0 {
        return;
    }
    let proc = unsafe { &mut *(handle as *mut ParametricEqProcessor) };
    proc.reset_states();
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEqUpdate(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    preamp_db: jdouble,
    auto_preamp: jboolean,
    bypassed: jboolean,
    enabled: JBooleanArray,
    types: JIntArray,
    freqs_hz: JDoubleArray,
    gains_db: JDoubleArray,
    qs: JDoubleArray,
) {
    if handle == 0 {
        return;
    }
    let profile = read_profile_from_jni(
        &env,
        preamp_db,
        auto_preamp,
        bypassed,
        &enabled,
        &types,
        &freqs_hz,
        &gains_db,
        &qs,
    );
    let proc = unsafe { &mut *(handle as *mut ParametricEqProcessor) };
    proc.apply_profile(&profile);
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEqProcessDirect(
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
) -> jint {
    if handle == 0 || in_pos < 0 || in_len <= 0 || out_pos < 0 || out_cap < in_len {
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
    if in_start.saturating_add(in_len_u) > in_total || out_start.saturating_add(out_cap_u) > out_total
    {
        return -1;
    }
    let in_slice = unsafe { std::slice::from_raw_parts(in_ptr.add(in_start), in_len_u) };
    let out_slice = unsafe { std::slice::from_raw_parts_mut(out_ptr.add(out_start), out_cap_u) };
    let proc = unsafe { &mut *(handle as *mut ParametricEqProcessor) };
    let written = if is_float == JNI_TRUE {
        proc.process_f32_bytes(in_slice, out_slice)
    } else {
        proc.process_i16_bytes(in_slice, out_slice)
    };
    written as jint
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEqProcessBytes(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    input: JByteArray,
    in_len: jint,
    output: JByteArray,
    is_float: jboolean,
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
    let Ok(out_len) = env.get_array_length(&output) else {
        return 0;
    };
    if (out_len as usize) < in_len_u {
        return 0;
    }
    let mut out_vec = vec![0u8; in_len_u];
    let proc = unsafe { &mut *(handle as *mut ParametricEqProcessor) };
    let written = if is_float == JNI_TRUE {
        proc.process_f32_bytes(&in_vec[..in_len_u], &mut out_vec)
    } else {
        proc.process_i16_bytes(&in_vec[..in_len_u], &mut out_vec)
    };
    if written > 0 {
        let signed: &[i8] =
            unsafe { std::slice::from_raw_parts(out_vec.as_ptr() as *const i8, written) };
        let _ = env.set_byte_array_region(&output, 0, signed);
    }
    written as jint
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEqEvaluateAutoPreampDb(
    env: JNIEnv,
    _class: JClass,
    sample_rate: jint,
    preamp_db: jdouble,
    auto_preamp: jboolean,
    bypassed: jboolean,
    enabled: JBooleanArray,
    types: JIntArray,
    freqs_hz: JDoubleArray,
    gains_db: JDoubleArray,
    qs: JDoubleArray,
) -> jdouble {
    let profile = read_profile_from_jni(
        &env,
        preamp_db,
        auto_preamp,
        bypassed,
        &enabled,
        &types,
        &freqs_hz,
        &gains_db,
        &qs,
    );
    profile.effective_preamp_db(sample_rate.max(8000) as f64)
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEqEvaluateResponse<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    sample_rate: jint,
    preamp_db: jdouble,
    auto_preamp: jboolean,
    bypassed: jboolean,
    enabled: JBooleanArray<'local>,
    types: JIntArray<'local>,
    freqs_hz: JDoubleArray<'local>,
    gains_db: JDoubleArray<'local>,
    qs: JDoubleArray<'local>,
    eval_freqs_hz: JDoubleArray<'local>,
) -> JFloatArray<'local> {
    let profile = read_profile_from_jni(
        &env,
        preamp_db,
        auto_preamp,
        bypassed,
        &enabled,
        &types,
        &freqs_hz,
        &gains_db,
        &qs,
    );
    let n = env.get_array_length(&eval_freqs_hz).unwrap_or(0).max(0) as usize;
    let mut eval_freqs = vec![0.0f64; n];
    if n > 0 {
        let _ = env.get_double_array_region(&eval_freqs_hz, 0, &mut eval_freqs);
    }
    let db = profile.evaluate_response_db(sample_rate.max(8000) as f64, &eval_freqs);
    let db_f32: Vec<f32> = db.into_iter().map(|v| v as f32).collect();
    let arr = env
        .new_float_array(db_f32.len() as jint)
        .expect("alloc float array");
    let _ = env.set_float_array_region(&arr, 0, &db_f32);
    arr
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEqEvaluateBandResponse<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    sample_rate: jint,
    enabled: jboolean,
    filter_type: jint,
    freq_hz: jdouble,
    gain_db: jdouble,
    q: jdouble,
    eval_freqs_hz: JDoubleArray<'local>,
) -> JFloatArray<'local> {
    let band = BandSpec::new(
        enabled == JNI_TRUE,
        FilterType::from_i32(filter_type),
        freq_hz,
        gain_db,
        q,
    );
    let n = env.get_array_length(&eval_freqs_hz).unwrap_or(0).max(0) as usize;
    let mut eval_freqs = vec![0.0f64; n];
    if n > 0 {
        let _ = env.get_double_array_region(&eval_freqs_hz, 0, &mut eval_freqs);
    }
    let db = ParametricEqProfile::evaluate_band_db(&band, sample_rate.max(8000) as f64, &eval_freqs);
    let db_f32: Vec<f32> = db.into_iter().map(|v| v as f32).collect();
    let arr = env
        .new_float_array(db_f32.len() as jint)
        .expect("alloc float array");
    let _ = env.set_float_array_region(&arr, 0, &db_f32);
    arr
}

/// Parses EqualizerAPO `.txt` text and returns packed tab-separated format:
/// line 0: preampDb
/// line 1..k: enabled(1|0)\ttypeOrdinal\tfreqHz\tgainDb\tq
/// Returns null when invalid/empty.
#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEqParseApo(
    mut env: JNIEnv,
    _class: JClass,
    apo_text: JString,
) -> jstring {
    let Ok(s) = env.get_string(&apo_text) else {
        return std::ptr::null_mut();
    };
    let Some(profile) = ParametricEqProfile::parse_apo_txt(s.to_str().unwrap_or("")) else {
        return std::ptr::null_mut();
    };
    let mut packed = format!("{:.4}", profile.preamp_db);
    for b in &profile.bands {
        packed.push('\n');
        packed.push_str(&format!(
            "{}\t{}\t{:.4}\t{:.4}\t{:.4}",
            if b.enabled { 1 } else { 0 },
            b.filter_type as i32,
            b.freq_hz,
            b.gain_db,
            b.q
        ));
    }
    match env.new_string(&packed) {
        Ok(js) => js.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEqExportApo(
    env: JNIEnv,
    _class: JClass,
    preamp_db: jdouble,
    enabled: JBooleanArray,
    types: JIntArray,
    freqs_hz: JDoubleArray,
    gains_db: JDoubleArray,
    qs: JDoubleArray,
) -> jstring {
    let profile = read_profile_from_jni(
        &env,
        preamp_db,
        0,
        0,
        &enabled,
        &types,
        &freqs_hz,
        &gains_db,
        &qs,
    );
    let out = profile.export_apo_txt();
    match env.new_string(&out) {
        Ok(js) => js.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

// =========================================================================
// 10-Band Zero-Allocation Spectrum Analyzer JNI
// =========================================================================

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeSpectrumCreate(
    _env: JNIEnv,
    _class: JClass,
    sample_rate: jint,
) -> jlong {
    Box::into_raw(Box::new(SpectrumAnalyzer::new(sample_rate))) as jlong
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeSpectrumDestroy(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if handle != 0 {
        unsafe {
            drop(Box::from_raw(handle as *mut SpectrumAnalyzer));
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeSpectrumConfigure(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    sample_rate: jint,
) {
    if handle != 0 {
        let analyzer = unsafe { &mut *(handle as *mut SpectrumAnalyzer) };
        analyzer.configure(sample_rate);
    }
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeSpectrumReset(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if handle != 0 {
        let analyzer = unsafe { &mut *(handle as *mut SpectrumAnalyzer) };
        analyzer.reset();
    }
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeSpectrumSetActive(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    active: jboolean,
) {
    if handle != 0 {
        let analyzer = unsafe { &mut *(handle as *mut SpectrumAnalyzer) };
        analyzer.set_active(active == JNI_TRUE);
    }
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeSpectrumSetGlobalActive(
    _env: JNIEnv,
    _class: JClass,
    active: jboolean,
) {
    set_global_spectrum_active(active == JNI_TRUE);
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeSpectrumIsGlobalActive(
    _env: JNIEnv,
    _class: JClass,
) -> jboolean {
    if is_global_spectrum_active() {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeSpectrumProcessDirect(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    input: JByteBuffer,
    in_pos: jint,
    in_len: jint,
    channels: jint,
    is_float: jboolean,
    out_bands: JFloatArray,
) -> jboolean {
    if handle == 0 || in_pos < 0 || in_len <= 0 {
        return JNI_FALSE;
    }
    let analyzer = unsafe { &mut *(handle as *mut SpectrumAnalyzer) };
    if !analyzer.is_active() {
        analyzer.reset();
        return JNI_FALSE;
    }
    let Ok(in_ptr) = env.get_direct_buffer_address(&input) else {
        return JNI_FALSE;
    };
    let Ok(in_total) = env.get_direct_buffer_capacity(&input) else {
        return JNI_FALSE;
    };
    let in_start = in_pos as usize;
    let in_len_u = in_len as usize;
    if in_start.saturating_add(in_len_u) > in_total {
        return JNI_FALSE;
    }
    let in_slice = unsafe { std::slice::from_raw_parts(in_ptr.add(in_start), in_len_u) };
    let mut bands = [0.0f32; SPECTRUM_BANDS];
    let ok = if is_float == JNI_TRUE {
        analyzer.process_f32_bytes(in_slice, channels.max(1) as usize, &mut bands)
    } else {
        analyzer.process_i16_bytes(in_slice, channels.max(1) as usize, &mut bands)
    };
    if !ok {
        return JNI_FALSE;
    }
    if env.get_array_length(&out_bands).unwrap_or(0) >= SPECTRUM_BANDS as jint {
        let _ = env.set_float_array_region(&out_bands, 0, &bands);
    }
    JNI_TRUE
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeSpectrumProcessBytes(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    input: JByteArray,
    in_len: jint,
    channels: jint,
    is_float: jboolean,
    out_bands: JFloatArray,
) -> jboolean {
    if handle == 0 || in_len <= 0 {
        return JNI_FALSE;
    }
    let analyzer = unsafe { &mut *(handle as *mut SpectrumAnalyzer) };
    if !analyzer.is_active() {
        analyzer.reset();
        return JNI_FALSE;
    }
    let in_len_u = in_len as usize;
    let Ok(arr_len) = env.get_array_length(&input) else {
        return JNI_FALSE;
    };
    if (arr_len as usize) < in_len_u {
        return JNI_FALSE;
    }
    if analyzer.bytes_scratch.len() < in_len_u {
        analyzer.bytes_scratch.resize(in_len_u, 0);
    }
    {
        let signed = unsafe {
            std::slice::from_raw_parts_mut(
                analyzer.bytes_scratch.as_mut_ptr() as *mut i8,
                in_len_u,
            )
        };
        if env.get_byte_array_region(&input, 0, signed).is_err() {
            return JNI_FALSE;
        }
    }
    let scratch = std::mem::take(&mut analyzer.bytes_scratch);
    let mut bands = [0.0f32; SPECTRUM_BANDS];
    let ok = if is_float == JNI_TRUE {
        analyzer.process_f32_bytes(&scratch[..in_len_u], channels.max(1) as usize, &mut bands)
    } else {
        analyzer.process_i16_bytes(&scratch[..in_len_u], channels.max(1) as usize, &mut bands)
    };
    analyzer.bytes_scratch = scratch;
    if !ok {
        return JNI_FALSE;
    }
    if env.get_array_length(&out_bands).unwrap_or(0) >= SPECTRUM_BANDS as jint {
        let _ = env.set_float_array_region(&out_bands, 0, &bands);
    }
    JNI_TRUE
}

// =========================================================================
// Dual-Deck Rust Audio Engine (AAudio + Symphonia + 64-bit Master DSP + AutoMix)
// =========================================================================

use crate::automix::MixMode;
use crate::bs2b::Bs2bMode;
use crate::engine::DualDeckEngine;

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEngineCreate(
    _env: JNIEnv,
    _class: JClass,
) -> jlong {
    Box::into_raw(Box::new(DualDeckEngine::new())) as jlong
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEngineDestroy(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if handle != 0 {
        unsafe {
            drop(Box::from_raw(handle as *mut DualDeckEngine));
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEngineIsAAudioSupported(
    _env: JNIEnv,
    _class: JClass,
) -> jboolean {
    if crate::aaudio::is_supported() {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEngineStartOutput(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    sample_rate: jint,
    device_id: jint,
) -> jboolean {
    if handle == 0 {
        return JNI_FALSE;
    }
    let eng = unsafe { &*(handle as *const DualDeckEngine) };
    if eng.start_output(sample_rate, device_id) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEnginePauseOutput(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if handle == 0 {
        return;
    }
    let eng = unsafe { &*(handle as *const DualDeckEngine) };
    eng.pause_output();
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEngineRouteDevice(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    sample_rate: jint,
    device_id: jint,
) -> jboolean {
    if handle == 0 {
        return JNI_FALSE;
    }
    let eng = unsafe { &*(handle as *const DualDeckEngine) };
    if eng.route_device(sample_rate, device_id) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEngineSetMasterPlaying(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    playing: jboolean,
) {
    if handle == 0 {
        return;
    }
    let eng = unsafe { &*(handle as *const DualDeckEngine) };
    eng.set_master_playing(playing == JNI_TRUE);
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEngineSetActiveDeck(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    deck: jint,
    play_immediately: jboolean,
) {
    if handle == 0 {
        return;
    }
    let eng = unsafe { &*(handle as *const DualDeckEngine) };
    eng.set_active_deck(deck.max(0) as usize, play_immediately == JNI_TRUE);
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEngineLoadFd(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    deck: jint,
    fd: jint,
    ext_hint: JString,
    auto_play: jboolean,
) -> jboolean {
    if handle == 0 || fd < 0 {
        return JNI_FALSE;
    }
    let hint: String = env
        .get_string(&ext_hint)
        .map(|s| s.into())
        .unwrap_or_default();
    let _ = (&handle, &deck, &fd, &hint, &auto_play);
    #[cfg(unix)]
    {
        let eng = unsafe { &*(handle as *const DualDeckEngine) };
        eng.load_deck_fd(deck.max(0) as usize, fd, &hint, auto_play == JNI_TRUE);
        return JNI_TRUE;
    }
    #[cfg(not(unix))]
    JNI_FALSE
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEngineLoadPath(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    deck: jint,
    path: JString,
    ext_hint: JString,
    auto_play: jboolean,
) -> jboolean {
    if handle == 0 {
        return JNI_FALSE;
    }
    let Ok(p_str) = env.get_string(&path) else {
        return JNI_FALSE;
    };
    let path_s: String = p_str.into();
    let hint: String = env
        .get_string(&ext_hint)
        .map(|s| s.into())
        .unwrap_or_default();
    let eng = unsafe { &*(handle as *const DualDeckEngine) };
    eng.load_deck_path(deck.max(0) as usize, &path_s, &hint, auto_play == JNI_TRUE);
    JNI_TRUE
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEngineOpenPipe(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    deck: jint,
    ext_hint: JString,
    auto_play: jboolean,
) {
    if handle == 0 {
        return;
    }
    let hint: String = env
        .get_string(&ext_hint)
        .map(|s| s.into())
        .unwrap_or_default();
    let eng = unsafe { &*(handle as *const DualDeckEngine) };
    eng.open_deck_pipe(deck.max(0) as usize, &hint, auto_play == JNI_TRUE);
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEnginePushPipeBytes(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    deck: jint,
    bytes: JByteArray,
    len: jint,
) {
    if handle == 0 || len <= 0 {
        return;
    }
    let len_u = len as usize;
    let Ok(arr_len) = env.get_array_length(&bytes) else {
        return;
    };
    if (arr_len as usize) < len_u {
        return;
    }
    let mut tmp = vec![0u8; len_u];
    let signed = unsafe { std::slice::from_raw_parts_mut(tmp.as_mut_ptr() as *mut i8, len_u) };
    if env.get_byte_array_region(&bytes, 0, signed).is_ok() {
        let eng = unsafe { &*(handle as *const DualDeckEngine) };
        eng.push_pipe_bytes(deck.max(0) as usize, &tmp);
    }
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEngineFinishPipe(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    deck: jint,
) {
    if handle == 0 {
        return;
    }
    let eng = unsafe { &*(handle as *const DualDeckEngine) };
    eng.finish_pipe(deck.max(0) as usize);
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEngineOpenPcmFeeder(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    deck: jint,
    sample_rate: jint,
    channels: jint,
    duration_ms: jlong,
    auto_play: jboolean,
) {
    if handle == 0 {
        return;
    }
    let eng = unsafe { &*(handle as *const DualDeckEngine) };
    eng.open_pcm_feeder(
        deck.max(0) as usize,
        sample_rate,
        channels,
        duration_ms.max(0) as u64,
        auto_play == JNI_TRUE,
    );
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEnginePushPcmDirect(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    deck: jint,
    buf: JByteBuffer,
    pos: jint,
    len_bytes: jint,
    channels: jint,
    is_float: jboolean,
) -> jint {
    if handle == 0 || pos < 0 || len_bytes <= 0 {
        return 0;
    }
    let Ok(ptr) = env.get_direct_buffer_address(&buf) else {
        return 0;
    };
    let Ok(cap) = env.get_direct_buffer_capacity(&buf) else {
        return 0;
    };
    let start = pos as usize;
    let len_u = len_bytes as usize;
    if start.saturating_add(len_u) > cap {
        return 0;
    }
    let slice = unsafe { std::slice::from_raw_parts(ptr.add(start), len_u) };
    let eng = unsafe { &*(handle as *const DualDeckEngine) };
    let ch = channels.max(1) as usize;
    let d = deck.max(0) as usize;
    if is_float == JNI_TRUE {
        let count = len_u / 4;
        if count == 0 {
            return 0;
        }
        // Fast aligned f32 slice view if aligned, else temporary convert
        if (slice.as_ptr() as usize) % std::mem::align_of::<f32>() == 0 && cfg!(target_endian = "little") {
            let floats = unsafe { std::slice::from_raw_parts(slice.as_ptr() as *const f32, count) };
            eng.push_pcm_f32(d, floats, ch) as jint
        } else {
            let mut floats = Vec::with_capacity(count);
            for chunk in slice.chunks_exact(4) {
                floats.push(f32::from_le_bytes([chunk[0], chunk[1], chunk[2], chunk[3]]));
            }
            eng.push_pcm_f32(d, &floats, ch) as jint
        }
    } else {
        eng.push_pcm_i16_bytes(d, slice, ch) as jint
    }
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEnginePushPcmBytes(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    deck: jint,
    bytes: JByteArray,
    len_bytes: jint,
    channels: jint,
    is_float: jboolean,
) -> jint {
    if handle == 0 || len_bytes <= 0 {
        return 0;
    }
    let len_u = len_bytes as usize;
    let Ok(arr_len) = env.get_array_length(&bytes) else {
        return 0;
    };
    if (arr_len as usize) < len_u {
        return 0;
    }
    let mut tmp = vec![0u8; len_u];
    let signed = unsafe { std::slice::from_raw_parts_mut(tmp.as_mut_ptr() as *mut i8, len_u) };
    if env.get_byte_array_region(&bytes, 0, signed).is_err() {
        return 0;
    }
    let eng = unsafe { &*(handle as *const DualDeckEngine) };
    let ch = channels.max(1) as usize;
    let d = deck.max(0) as usize;
    if is_float == JNI_TRUE {
        let mut floats = Vec::with_capacity(len_u / 4);
        for chunk in tmp.chunks_exact(4) {
            floats.push(f32::from_le_bytes([chunk[0], chunk[1], chunk[2], chunk[3]]));
        }
        eng.push_pcm_f32(d, &floats, ch) as jint
    } else {
        eng.push_pcm_i16_bytes(d, &tmp, ch) as jint
    }
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEngineSetPcmEos(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    deck: jint,
    eos: jboolean,
) {
    if handle == 0 {
        return;
    }
    let eng = unsafe { &*(handle as *const DualDeckEngine) };
    eng.set_pcm_eos(deck.max(0) as usize, eos == JNI_TRUE);
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEngineFlushPcm(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    deck: jint,
    new_pos_ms: jlong,
) {
    if handle == 0 {
        return;
    }
    let eng = unsafe { &*(handle as *const DualDeckEngine) };
    eng.flush_pcm_feeder(deck.max(0) as usize, new_pos_ms.max(0) as u64);
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEngineSeekDeck(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    deck: jint,
    pos_ms: jlong,
) {
    if handle == 0 {
        return;
    }
    let eng = unsafe { &*(handle as *const DualDeckEngine) };
    eng.seek_deck(deck.max(0) as usize, pos_ms.max(0) as u64);
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEngineSetDeckPlaying(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    deck: jint,
    playing: jboolean,
) {
    if handle == 0 {
        return;
    }
    let eng = unsafe { &*(handle as *const DualDeckEngine) };
    eng.set_deck_playing(deck.max(0) as usize, playing == JNI_TRUE);
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEngineStopDeck(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    deck: jint,
) {
    if handle == 0 {
        return;
    }
    let eng = unsafe { &*(handle as *const DualDeckEngine) };
    eng.stop_deck(deck.max(0) as usize);
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEngineDeckFreeFrames(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    deck: jint,
) -> jint {
    if handle == 0 {
        return 0;
    }
    let eng = unsafe { &*(handle as *const DualDeckEngine) };
    eng.deck_free_frames(deck.max(0) as usize) as jint
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEngineDeckBufferedMs(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    deck: jint,
) -> jlong {
    if handle == 0 {
        return 0;
    }
    let eng = unsafe { &*(handle as *const DualDeckEngine) };
    eng.deck_buffered_ms(deck.max(0) as usize) as jlong
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEngineDeckPositionMs(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    deck: jint,
) -> jlong {
    if handle == 0 {
        return 0;
    }
    let eng = unsafe { &*(handle as *const DualDeckEngine) };
    eng.deck_position_ms(deck.max(0) as usize) as jlong
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEngineDeckDurationMs(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    deck: jint,
) -> jlong {
    if handle == 0 {
        return 0;
    }
    let eng = unsafe { &*(handle as *const DualDeckEngine) };
    eng.deck_duration_ms(deck.max(0) as usize) as jlong
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEngineDeckIsEnded(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    deck: jint,
) -> jboolean {
    if handle == 0 {
        return JNI_FALSE;
    }
    let eng = unsafe { &*(handle as *const DualDeckEngine) };
    if eng.deck_is_eos(deck.max(0) as usize) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEngineDeckIsFailed(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    deck: jint,
) -> jboolean {
    if handle == 0 {
        return JNI_FALSE;
    }
    let eng = unsafe { &*(handle as *const DualDeckEngine) };
    if eng.deck_is_failed(deck.max(0) as usize) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEngineDeckBeatInfo(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    deck: jint,
    out6: JDoubleArray,
) {
    if handle == 0 {
        return;
    }
    let eng = unsafe { &*(handle as *const DualDeckEngine) };
    let info = eng.deck_beat_info(deck.max(0) as usize);
    let data = [
        info.bpm,
        info.first_beat_ms,
        info.strength,
        info.silence_start_ms as f64,
        info.silence_end_ms as f64,
        info.duration_ms as f64,
    ];
    if env.get_array_length(&out6).unwrap_or(0) >= 6 {
        let _ = env.set_double_array_region(&out6, 0, &data);
    }
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEngineSetMixConfig(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    mode: jint,
    window_ms: jlong,
) {
    if handle == 0 {
        return;
    }
    let eng = unsafe { &*(handle as *const DualDeckEngine) };
    eng.set_mix_config(MixMode::from_i32(mode), window_ms.max(1000) as u64);
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEngineTriggerMix(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    target_deck: jint,
    cue_ms_override: jlong,
) -> jboolean {
    if handle == 0 {
        return JNI_FALSE;
    }
    let eng = unsafe { &*(handle as *const DualDeckEngine) };
    if eng.trigger_mix_to(target_deck.max(0) as usize, cue_ms_override) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEngineApplyHeadphoneEq(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    preamp_db: jdouble,
    auto_preamp: jboolean,
    bypassed: jboolean,
    enabled: JBooleanArray,
    types: JIntArray,
    freqs_hz: JDoubleArray,
    gains_db: JDoubleArray,
    qs: JDoubleArray,
) {
    if handle == 0 {
        return;
    }
    let profile = read_profile_from_jni(
        &env,
        preamp_db,
        auto_preamp,
        bypassed,
        &enabled,
        &types,
        &freqs_hz,
        &gains_db,
        &qs,
    );
    let eng = unsafe { &*(handle as *const DualDeckEngine) };
    eng.apply_headphone_eq(&profile);
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEngineApplyUserPeq(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    preamp_db: jdouble,
    auto_preamp: jboolean,
    bypassed: jboolean,
    enabled: JBooleanArray,
    types: JIntArray,
    freqs_hz: JDoubleArray,
    gains_db: JDoubleArray,
    qs: JDoubleArray,
) {
    if handle == 0 {
        return;
    }
    let profile = read_profile_from_jni(
        &env,
        preamp_db,
        auto_preamp,
        bypassed,
        &enabled,
        &types,
        &freqs_hz,
        &gains_db,
        &qs,
    );
    let eng = unsafe { &*(handle as *const DualDeckEngine) };
    eng.apply_user_peq(&profile);
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEngineSetBs2b(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    mode: jint,
) {
    if handle == 0 {
        return;
    }
    let eng = unsafe { &*(handle as *const DualDeckEngine) };
    eng.set_bs2b_mode(Bs2bMode::from_i32(mode));
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEngineSetLufs(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    enabled: jboolean,
    target_lufs: jdouble,
) {
    if handle == 0 {
        return;
    }
    let eng = unsafe { &*(handle as *const DualDeckEngine) };
    eng.set_lufs(enabled == JNI_TRUE, target_lufs);
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEngineLoadIrWav(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    wav_bytes: JByteArray,
) -> jboolean {
    if handle == 0 {
        return JNI_FALSE;
    }
    let Ok(len) = env.get_array_length(&wav_bytes) else {
        return JNI_FALSE;
    };
    if len <= 0 || len > 16 * 1024 * 1024 {
        return JNI_FALSE;
    }
    let len_u = len as usize;
    let mut buf = vec![0u8; len_u];
    let signed = unsafe { std::slice::from_raw_parts_mut(buf.as_mut_ptr() as *mut i8, len_u) };
    if env.get_byte_array_region(&wav_bytes, 0, signed).is_err() {
        return JNI_FALSE;
    }
    let eng = unsafe { &*(handle as *const DualDeckEngine) };
    if eng.load_ir_wav(&buf) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEngineSetIrParams(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    enabled: jboolean,
    wet_mix: jdouble,
) {
    if handle == 0 {
        return;
    }
    let eng = unsafe { &*(handle as *const DualDeckEngine) };
    eng.set_ir_params(enabled == JNI_TRUE, wet_mix);
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEngineClearIr(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if handle == 0 {
        return;
    }
    let eng = unsafe { &*(handle as *const DualDeckEngine) };
    eng.clear_ir();
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEngineSetSpatial(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    amount: f32,
    bass: f32,
    wide: f32,
    enabled: jboolean,
) {
    if handle == 0 {
        return;
    }
    let eng = unsafe { &*(handle as *const DualDeckEngine) };
    eng.set_spatial(amount, bass, wide, enabled == JNI_TRUE);
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEngineSetVolumeBalance(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    volume: f32,
    balance: f32,
) {
    if handle == 0 {
        return;
    }
    let eng = unsafe { &*(handle as *const DualDeckEngine) };
    eng.set_volume_balance(volume, balance);
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEngineCopySpectrum(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    out_bands: JFloatArray,
) {
    if handle == 0 {
        return;
    }
    let eng = unsafe { &*(handle as *const DualDeckEngine) };
    let mut bands = [0.0f32; SPECTRUM_BANDS];
    eng.copy_spectrum_bands(&mut bands);
    if env.get_array_length(&out_bands).unwrap_or(0) >= SPECTRUM_BANDS as jint {
        let _ = env.set_float_array_region(&out_bands, 0, &bands);
    }
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeEnginePollStatus(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    out_longs: jni::objects::JLongArray,
    out_doubles: JDoubleArray,
) {
    if handle == 0 {
        return;
    }
    let eng = unsafe { &*(handle as *const DualDeckEngine) };
    let st = eng.status_snapshot();
    let longs: [jlong; 14] = [
        st.active_deck as jlong,
        if st.is_playing { 1 } else { 0 },
        if st.mix_active { 1 } else { 0 },
        if st.beatmatched { 1 } else { 0 },
        st.mix_mode as jlong,
        st.handoff_seq as jlong,
        st.sample_rate as jlong,
        st.pos_ms as jlong,
        st.dur_ms as jlong,
        st.buffered_ms as jlong,
        st.deck_sample_rate as jlong,
        st.deck_bits as jlong,
        st.deck_codec_code as jlong,
        if st.aaudio_open { 1 } else { 0 },
    ];
    let doubles: [jdouble; 4] = [
        st.matched_bpm,
        st.mix_progress as f64,
        st.lufs_db,
        st.lufs_gain_db,
    ];
    if env.get_array_length(&out_longs).unwrap_or(0) >= 14 {
        let _ = env.set_long_array_region(&out_longs, 0, &longs);
    }
    if env.get_array_length(&out_doubles).unwrap_or(0) >= 4 {
        let _ = env.set_double_array_region(&out_doubles, 0, &doubles);
    }
}

// =========================================================================
// Native Lofty Library Scanner & Metadata Inspector JNI
// =========================================================================

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeScanLibraryFolder(
    mut env: JNIEnv,
    _class: JClass,
    folder_path: JString,
) -> jstring {
    let Ok(p) = env.get_string(&folder_path) else {
        return std::ptr::null_mut();
    };
    let path_str: String = p.into();
    let tracks = crate::scanner::scan_library_folder(std::path::Path::new(&path_str));
    let json = crate::scanner::tracks_to_json_array(&tracks);
    match env.new_string(json) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeInspectAudioFile(
    mut env: JNIEnv,
    _class: JClass,
    file_path: JString,
) -> jstring {
    let Ok(p) = env.get_string(&file_path) else {
        return std::ptr::null_mut();
    };
    let path_str: String = p.into();
    let Some(track) = crate::scanner::inspect_audio_file(std::path::Path::new(&path_str)) else {
        return std::ptr::null_mut();
    };
    let json = crate::scanner::track_to_json(&track);
    match env.new_string(json) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeExtractAudioArtwork(
    mut env: JNIEnv,
    _class: JClass,
    file_path: JString,
) -> jni::sys::jbyteArray {
    let Ok(p) = env.get_string(&file_path) else {
        return std::ptr::null_mut();
    };
    let path_str: String = p.into();
    let Some(bytes) = crate::scanner::extract_artwork_bytes(std::path::Path::new(&path_str)) else {
        return std::ptr::null_mut();
    };
    match env.byte_array_from_slice(&bytes) {
        Ok(arr) => arr.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

// =========================================================================
// Media3 AudioTrack Master DSP Chain (BS2B + IR Convolver + LUFS)
// =========================================================================

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeMasterCreate(
    _env: JNIEnv,
    _class: JClass,
    sample_rate: jint,
    channels: jint,
) -> jlong {
    Box::into_raw(Box::new(MasterChainProcessor::new(sample_rate, channels))) as jlong
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeMasterDestroy(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if handle != 0 {
        unsafe {
            drop(Box::from_raw(handle as *mut MasterChainProcessor));
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeMasterConfigure(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    sample_rate: jint,
    channels: jint,
) {
    if handle != 0 {
        let proc = unsafe { &mut *(handle as *mut MasterChainProcessor) };
        proc.configure(sample_rate, channels);
    }
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeMasterReset(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if handle != 0 {
        let proc = unsafe { &mut *(handle as *mut MasterChainProcessor) };
        proc.reset();
    }
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeMasterSetBs2b(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    mode: jint,
) {
    if handle != 0 {
        let proc = unsafe { &mut *(handle as *mut MasterChainProcessor) };
        proc.set_bs2b(Bs2bMode::from_i32(mode));
    }
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeMasterSetLufs(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    enabled: jboolean,
    target_lufs: jdouble,
) {
    if handle != 0 {
        let proc = unsafe { &mut *(handle as *mut MasterChainProcessor) };
        proc.set_lufs(enabled == JNI_TRUE, target_lufs);
    }
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeMasterLoadIrWav(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    wav_bytes: JByteArray,
) -> jboolean {
    if handle == 0 {
        return JNI_FALSE;
    }
    let Ok(bytes) = env.convert_byte_array(&wav_bytes) else {
        return JNI_FALSE;
    };
    let proc = unsafe { &mut *(handle as *mut MasterChainProcessor) };
    if proc.load_ir_wav(&bytes) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeMasterSetIrParams(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    enabled: jboolean,
    wet_mix: jdouble,
) {
    if handle != 0 {
        let proc = unsafe { &mut *(handle as *mut MasterChainProcessor) };
        proc.set_ir_params(enabled == JNI_TRUE, wet_mix);
    }
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeMasterClearIr(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if handle != 0 {
        let proc = unsafe { &mut *(handle as *mut MasterChainProcessor) };
        proc.clear_ir();
    }
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeMasterProcessDirect(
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
) -> jint {
    if handle == 0 || in_pos < 0 || in_len <= 0 || out_pos < 0 || out_cap < in_len {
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
    if in_start.saturating_add(in_len_u) > in_total || out_start.saturating_add(out_cap_u) > out_total
    {
        return -1;
    }
    let in_slice = unsafe { std::slice::from_raw_parts(in_ptr.add(in_start), in_len_u) };
    let out_slice = unsafe { std::slice::from_raw_parts_mut(out_ptr.add(out_start), out_cap_u) };
    let proc = unsafe { &mut *(handle as *mut MasterChainProcessor) };
    let written = if is_float == JNI_TRUE {
        proc.process_f32_bytes(in_slice, out_slice)
    } else {
        proc.process_i16_bytes(in_slice, out_slice)
    };
    written as jint
}

#[no_mangle]
pub extern "system" fn Java_com_newtube_mobile_dsp_MeetubeNative_nativeMasterProcessBytes(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    input: JByteArray,
    in_len: jint,
    output: JByteArray,
    is_float: jboolean,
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
    let Ok(out_len) = env.get_array_length(&output) else {
        return 0;
    };
    if (out_len as usize) < in_len_u {
        return 0;
    }
    let mut out_vec = vec![0u8; in_len_u];
    let proc = unsafe { &mut *(handle as *mut MasterChainProcessor) };
    let written = if is_float == JNI_TRUE {
        proc.process_f32_bytes(&in_vec[..in_len_u], &mut out_vec)
    } else {
        proc.process_i16_bytes(&in_vec[..in_len_u], &mut out_vec)
    };
    if written > 0 {
        let signed: &[i8] =
            unsafe { std::slice::from_raw_parts(out_vec.as_ptr() as *const i8, written) };
        let _ = env.set_byte_array_region(&output, 0, signed);
    }
    written as jint
}
