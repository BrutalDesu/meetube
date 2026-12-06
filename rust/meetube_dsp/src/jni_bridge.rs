use jni::objects::{
    JBooleanArray, JByteArray, JByteBuffer, JClass, JDoubleArray, JFloatArray, JIntArray,
    JObjectArray, JString,
};
use jni::sys::{jboolean, jdouble, jdoubleArray, jint, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;

use crate::autoeq::{filter_indices, parse_index_markdown, AutoEqEntry};
use crate::beats::{is_global_beats_active, set_global_beats_active, OnsetsTracker};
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
