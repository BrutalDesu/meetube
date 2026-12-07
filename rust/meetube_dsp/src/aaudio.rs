//! Dynamic runtime bindings to Android's native NDK `libaaudio.so` API (API 26+),
//! preserving `minSdk 24` compatibility cleanly via `dlopen`/`dlsym` without link-time symbols.

#[cfg(target_os = "android")]
mod android_impl {
    use std::ffi::c_void;
    use std::os::raw::{c_char, c_int};
    use std::sync::atomic::{AtomicBool, AtomicI32, AtomicPtr, Ordering};
    use std::sync::{Arc, Condvar, Mutex, OnceLock};

    pub const AAUDIO_OK: i32 = 0;
    pub const AAUDIO_UNSPECIFIED: i32 = 0;
    pub const AAUDIO_FORMAT_PCM_FLOAT: i32 = 2;
    pub const AAUDIO_SHARING_MODE_SHARED: i32 = 1;
    pub const AAUDIO_PERFORMANCE_MODE_NONE: i32 = 10;
    #[allow(dead_code)]
    pub const AAUDIO_PERFORMANCE_MODE_LOW_LATENCY: i32 = 12;
    pub const AAUDIO_USAGE_MEDIA: i32 = 1;
    pub const AAUDIO_CONTENT_TYPE_MUSIC: i32 = 2;
    pub const AAUDIO_CALLBACK_RESULT_CONTINUE: i32 = 0;
    pub const AAUDIO_CALLBACK_RESULT_STOP: i32 = 1;
    pub const AAUDIO_ERROR_INVALID_STATE: i32 = -895;
    pub const AAUDIO_ERROR_DISCONNECTED: i32 = -899;
    pub const AAUDIO_STREAM_STATE_STARTING: i32 = 3;
    pub const AAUDIO_STREAM_STATE_STARTED: i32 = 4;
    pub const AAUDIO_STREAM_STATE_PAUSING: i32 = 5;
    pub const AAUDIO_STREAM_STATE_STOPPED: i32 = 10;
    pub const AAUDIO_STREAM_STATE_CLOSED: i32 = 12;
    pub const AAUDIO_STREAM_STATE_DISCONNECTED: i32 = 13;

    #[repr(C)]
    pub struct AAudioStreamBuilder {
        _private: [u8; 0],
    }

    #[repr(C)]
    pub struct AAudioStream {
        _private: [u8; 0],
    }

    pub type DataCallbackFn = extern "C" fn(
        stream: *mut AAudioStream,
        user_data: *mut c_void,
        audio_data: *mut c_void,
        num_frames: i32,
    ) -> i32;

    pub type ErrorCallbackFn = extern "C" fn(
        stream: *mut AAudioStream,
        user_data: *mut c_void,
        error: i32,
    );

    struct AAudioApi {
        _lib: *mut c_void,
        create_stream_builder: unsafe extern "C" fn(*mut *mut AAudioStreamBuilder) -> i32,
        builder_delete: unsafe extern "C" fn(*mut AAudioStreamBuilder) -> i32,
        builder_set_device_id: unsafe extern "C" fn(*mut AAudioStreamBuilder, i32),
        builder_set_sample_rate: unsafe extern "C" fn(*mut AAudioStreamBuilder, i32),
        builder_set_channel_count: unsafe extern "C" fn(*mut AAudioStreamBuilder, i32),
        builder_set_format: unsafe extern "C" fn(*mut AAudioStreamBuilder, i32),
        builder_set_sharing_mode: unsafe extern "C" fn(*mut AAudioStreamBuilder, i32),
        builder_set_performance_mode: unsafe extern "C" fn(*mut AAudioStreamBuilder, i32),
        builder_set_usage: Option<unsafe extern "C" fn(*mut AAudioStreamBuilder, i32)>,
        builder_set_content_type: Option<unsafe extern "C" fn(*mut AAudioStreamBuilder, i32)>,
        builder_set_data_callback:
            unsafe extern "C" fn(*mut AAudioStreamBuilder, DataCallbackFn, *mut c_void),
        builder_set_error_callback:
            unsafe extern "C" fn(*mut AAudioStreamBuilder, ErrorCallbackFn, *mut c_void),
        builder_open_stream:
            unsafe extern "C" fn(*mut AAudioStreamBuilder, *mut *mut AAudioStream) -> i32,
        stream_request_start: unsafe extern "C" fn(*mut AAudioStream) -> i32,
        stream_request_pause: unsafe extern "C" fn(*mut AAudioStream) -> i32,
        stream_request_stop: unsafe extern "C" fn(*mut AAudioStream) -> i32,
        stream_close: unsafe extern "C" fn(*mut AAudioStream) -> i32,
        stream_get_sample_rate: unsafe extern "C" fn(*mut AAudioStream) -> i32,
        stream_get_channel_count: unsafe extern "C" fn(*mut AAudioStream) -> i32,
        stream_get_frames_per_burst: unsafe extern "C" fn(*mut AAudioStream) -> i32,
        stream_set_buffer_size_in_frames: unsafe extern "C" fn(*mut AAudioStream, i32) -> i32,
        stream_get_device_id: unsafe extern "C" fn(*mut AAudioStream) -> i32,
        stream_get_state: Option<unsafe extern "C" fn(*mut AAudioStream) -> i32>,
        stream_get_xrun_count: Option<unsafe extern "C" fn(*mut AAudioStream) -> i32>,
    }

    unsafe impl Sync for AAudioApi {}
    unsafe impl Send for AAudioApi {}

    extern "C" {
        fn dlopen(filename: *const c_char, flag: c_int) -> *mut c_void;
        fn dlsym(handle: *mut c_void, symbol: *const c_char) -> *mut c_void;
    }

    const RTLD_NOW: c_int = 2;

    unsafe fn sym<T>(lib: *mut c_void, name: &[u8]) -> Option<T> {
        let p = dlsym(lib, name.as_ptr() as *const c_char);
        if p.is_null() {
            None
        } else {
            Some(std::mem::transmute_copy::<*mut c_void, T>(&p))
        }
    }

    static API: OnceLock<Option<AAudioApi>> = OnceLock::new();

    fn api() -> Option<&'static AAudioApi> {
        API.get_or_init(|| unsafe {
            let lib = dlopen(b"libaaudio.so\0".as_ptr() as *const c_char, RTLD_NOW);
            if lib.is_null() {
                return None;
            }
            Some(AAudioApi {
                _lib: lib,
                create_stream_builder: sym(lib, b"AAudio_createStreamBuilder\0")?,
                builder_delete: sym(lib, b"AAudioStreamBuilder_delete\0")?,
                builder_set_device_id: sym(lib, b"AAudioStreamBuilder_setDeviceId\0")?,
                builder_set_sample_rate: sym(lib, b"AAudioStreamBuilder_setSampleRate\0")?,
                builder_set_channel_count: sym(lib, b"AAudioStreamBuilder_setChannelCount\0")?,
                builder_set_format: sym(lib, b"AAudioStreamBuilder_setFormat\0")?,
                builder_set_sharing_mode: sym(lib, b"AAudioStreamBuilder_setSharingMode\0")?,
                builder_set_performance_mode: sym(lib, b"AAudioStreamBuilder_setPerformanceMode\0")?,
                builder_set_usage: sym(lib, b"AAudioStreamBuilder_setUsage\0"),
                builder_set_content_type: sym(lib, b"AAudioStreamBuilder_setContentType\0"),
                builder_set_data_callback: sym(lib, b"AAudioStreamBuilder_setDataCallback\0")?,
                builder_set_error_callback: sym(lib, b"AAudioStreamBuilder_setErrorCallback\0")?,
                builder_open_stream: sym(lib, b"AAudioStreamBuilder_openStream\0")?,
                stream_request_start: sym(lib, b"AAudioStream_requestStart\0")?,
                stream_request_pause: sym(lib, b"AAudioStream_requestPause\0")?,
                stream_request_stop: sym(lib, b"AAudioStream_requestStop\0")?,
                stream_close: sym(lib, b"AAudioStream_close\0")?,
                stream_get_sample_rate: sym(lib, b"AAudioStream_getSampleRate\0")?,
                stream_get_channel_count: sym(lib, b"AAudioStream_getChannelCount\0")?,
                stream_get_frames_per_burst: sym(lib, b"AAudioStream_getFramesPerBurst\0")?,
                stream_set_buffer_size_in_frames: sym(
                    lib,
                    b"AAudioStream_setBufferSizeInFrames\0",
                )?,
                stream_get_device_id: sym(lib, b"AAudioStream_getDeviceId\0")?,
                stream_get_state: sym(lib, b"AAudioStream_getState\0"),
                stream_get_xrun_count: sym(lib, b"AAudioStream_getXRunCount\0"),
            })
        })
        .as_ref()
    }

    pub fn is_supported() -> bool {
        api().is_some()
    }

    pub trait RenderTarget: Send + Sync + 'static {
        fn on_stream_config(&self, sample_rate: i32, channels: i32, device_id: i32);
        fn render_interleaved_f32(&self, out: &mut [f32]) -> bool;
    }

    struct CallbackContext {
        target: Arc<dyn RenderTarget>,
        sample_rate: AtomicI32,
        channels: AtomicI32,
        needs_recover: AtomicBool,
        shutdown: AtomicBool,
        want_playing: AtomicBool,
        requested_rate: AtomicI32,
        requested_device_id: AtomicI32,
        recover_signal: Mutex<()>,
        recover_cv: Condvar,
        stream_ptr: AtomicPtr<AAudioStream>,
        xrun_baseline: AtomicI32,
    }

    extern "C" fn data_callback(
        _stream: *mut AAudioStream,
        user_data: *mut c_void,
        audio_data: *mut c_void,
        num_frames: i32,
    ) -> i32 {
        if user_data.is_null() || audio_data.is_null() || num_frames <= 0 {
            return AAUDIO_CALLBACK_RESULT_CONTINUE;
        }
        let ctx = unsafe { &*(user_data as *const CallbackContext) };
        if ctx.shutdown.load(Ordering::Acquire) {
            return AAUDIO_CALLBACK_RESULT_STOP;
        }
        let ch = ctx.channels.load(Ordering::Relaxed).max(1) as usize;
        let len = (num_frames as usize).saturating_mul(ch);
        let out = unsafe { std::slice::from_raw_parts_mut(audio_data as *mut f32, len) };
        if !ctx.want_playing.load(Ordering::Acquire) {
            out.fill(0.0);
            return AAUDIO_CALLBACK_RESULT_CONTINUE;
        }
        ctx.target.render_interleaved_f32(out);
        AAUDIO_CALLBACK_RESULT_CONTINUE
    }

    extern "C" fn error_callback(
        _stream: *mut AAudioStream,
        user_data: *mut c_void,
        error: i32,
    ) {
        if user_data.is_null() {
            return;
        }
        let ctx = unsafe { &*(user_data as *const CallbackContext) };
        if ctx.shutdown.load(Ordering::Acquire) {
            return;
        }
        // Recover automatically on device disconnect (wired headphones, USB DAC, BT switch)
        if error == AAUDIO_ERROR_DISCONNECTED || error < 0 {
            ctx.needs_recover.store(true, Ordering::Release);
            let _g = ctx.recover_signal.lock();
            ctx.recover_cv.notify_all();
        }
    }

    pub struct AAudioOutput {
        ctx: Arc<CallbackContext>,
        ctx_raw: *mut CallbackContext,
        lifecycle_lock: Mutex<()>,
        recover_thread: Option<std::thread::JoinHandle<()>>,
    }

    unsafe impl Send for AAudioOutput {}
    unsafe impl Sync for AAudioOutput {}

    impl AAudioOutput {
        pub fn new(target: Arc<dyn RenderTarget>) -> Self {
            let ctx = Arc::new(CallbackContext {
                target,
                sample_rate: AtomicI32::new(48_000),
                channels: AtomicI32::new(2),
                needs_recover: AtomicBool::new(false),
                shutdown: AtomicBool::new(false),
                want_playing: AtomicBool::new(false),
                requested_rate: AtomicI32::new(AAUDIO_UNSPECIFIED),
                requested_device_id: AtomicI32::new(AAUDIO_UNSPECIFIED),
                recover_signal: Mutex::new(()),
                recover_cv: Condvar::new(),
                stream_ptr: AtomicPtr::new(std::ptr::null_mut()),
                xrun_baseline: AtomicI32::new(0),
            });
            let ctx_raw = Arc::into_raw(ctx.clone()) as *mut CallbackContext;
            let ctx_bg = ctx.clone();
            let raw_addr = ctx_raw as usize;
            let recover_thread = std::thread::Builder::new()
                .name("TuneDAC-AAudio-Recover".into())
                .spawn(move || Self::recovery_loop(ctx_bg, raw_addr as *mut CallbackContext))
                .ok();
            Self {
                ctx,
                ctx_raw,
                lifecycle_lock: Mutex::new(()),
                recover_thread,
            }
        }

        fn open_stream_internal(ctx: &CallbackContext, raw: *mut CallbackContext) -> bool {
            let Some(api) = api() else {
                return false;
            };
            unsafe {
                let mut builder: *mut AAudioStreamBuilder = std::ptr::null_mut();
                if (api.create_stream_builder)(&mut builder) != AAUDIO_OK || builder.is_null() {
                    return false;
                }
                let dev_id = ctx.requested_device_id.load(Ordering::Relaxed);
                if dev_id > 0 {
                    (api.builder_set_device_id)(builder, dev_id);
                }
                let req_rate = ctx.requested_rate.load(Ordering::Relaxed);
                if req_rate > 0 {
                    (api.builder_set_sample_rate)(builder, req_rate);
                }
                (api.builder_set_channel_count)(builder, 2);
                (api.builder_set_format)(builder, AAUDIO_FORMAT_PCM_FLOAT);
                (api.builder_set_sharing_mode)(builder, AAUDIO_SHARING_MODE_SHARED);
                // Normal media performance mode avoids ultra-tiny scheduler-sensitive HAL bursts during screen/GC/BT activity.
                (api.builder_set_performance_mode)(builder, AAUDIO_PERFORMANCE_MODE_NONE);
                if let Some(f) = api.builder_set_usage {
                    f(builder, AAUDIO_USAGE_MEDIA);
                }
                if let Some(f) = api.builder_set_content_type {
                    f(builder, AAUDIO_CONTENT_TYPE_MUSIC);
                }
                (api.builder_set_data_callback)(builder, data_callback, raw as *mut c_void);
                (api.builder_set_error_callback)(builder, error_callback, raw as *mut c_void);

                let mut stream: *mut AAudioStream = std::ptr::null_mut();
                let res = (api.builder_open_stream)(builder, &mut stream);
                (api.builder_delete)(builder);
                if res != AAUDIO_OK || stream.is_null() {
                    // Fallback: retry with unspecified sample rate & default device if device rejected explicit rate
                    let mut fallback_builder: *mut AAudioStreamBuilder = std::ptr::null_mut();
                    if (api.create_stream_builder)(&mut fallback_builder) != AAUDIO_OK
                        || fallback_builder.is_null()
                    {
                        return false;
                    }
                    (api.builder_set_channel_count)(fallback_builder, 2);
                    (api.builder_set_format)(fallback_builder, AAUDIO_FORMAT_PCM_FLOAT);
                    (api.builder_set_sharing_mode)(fallback_builder, AAUDIO_SHARING_MODE_SHARED);
                    (api.builder_set_performance_mode)(
                        fallback_builder,
                        AAUDIO_PERFORMANCE_MODE_NONE,
                    );
                    if let Some(f) = api.builder_set_usage {
                        f(fallback_builder, AAUDIO_USAGE_MEDIA);
                    }
                    if let Some(f) = api.builder_set_content_type {
                        f(fallback_builder, AAUDIO_CONTENT_TYPE_MUSIC);
                    }
                    (api.builder_set_data_callback)(
                        fallback_builder,
                        data_callback,
                        raw as *mut c_void,
                    );
                    (api.builder_set_error_callback)(
                        fallback_builder,
                        error_callback,
                        raw as *mut c_void,
                    );
                    let res2 = (api.builder_open_stream)(fallback_builder, &mut stream);
                    (api.builder_delete)(fallback_builder);
                    if res2 != AAUDIO_OK || stream.is_null() {
                        return false;
                    }
                }

                let actual_rate = (api.stream_get_sample_rate)(stream).max(8_000);
                let actual_ch = (api.stream_get_channel_count)(stream).max(1);
                let actual_dev = (api.stream_get_device_id)(stream);
                let burst = (api.stream_get_frames_per_burst)(stream).max(64);
                // 4x burst (min 2048 frames ≈ 42 ms) eliminates HAL XRuns on mid-range & wireless routes.
                (api.stream_set_buffer_size_in_frames)(stream, (burst * 4).max(2048));

                ctx.sample_rate.store(actual_rate, Ordering::Release);
                ctx.channels.store(actual_ch, Ordering::Release);
                ctx.target.on_stream_config(actual_rate, actual_ch, actual_dev);
                ctx.stream_ptr.store(stream, Ordering::Release);

                if ctx.want_playing.load(Ordering::Acquire) {
                    (api.stream_request_start)(stream);
                }
                true
            }
        }

        fn close_stream_internal(ctx: &CallbackContext) {
            let stream = ctx.stream_ptr.swap(std::ptr::null_mut(), Ordering::AcqRel);
            if stream.is_null() {
                return;
            }
            if let Some(api) = api() {
                unsafe {
                    let _ = (api.stream_request_stop)(stream);
                    let _ = (api.stream_close)(stream);
                }
            }
        }

        fn recovery_loop(ctx: Arc<CallbackContext>, raw: *mut CallbackContext) {
            loop {
                let mut guard = match ctx.recover_signal.lock() {
                    Ok(g) => g,
                    Err(e) => e.into_inner(),
                };
                while !ctx.needs_recover.load(Ordering::Acquire)
                    && !ctx.shutdown.load(Ordering::Acquire)
                {
                    guard = match ctx.recover_cv.wait(guard) {
                        Ok(g) => g,
                        Err(e) => e.into_inner(),
                    };
                }
                drop(guard);
                if ctx.shutdown.load(Ordering::Acquire) {
                    break;
                }
                ctx.needs_recover.store(false, Ordering::Release);
                std::thread::sleep(std::time::Duration::from_millis(60));
                if ctx.shutdown.load(Ordering::Acquire) {
                    break;
                }
                Self::close_stream_internal(&ctx);
                Self::open_stream_internal(&ctx, raw);
            }
        }

        pub fn start(&self, requested_rate: i32, device_id: i32) -> bool {
            let _lock = self.lifecycle_lock.lock();
            self.ctx.want_playing.store(true, Ordering::Release);
            let old_rate = self
                .ctx
                .requested_rate
                .swap(requested_rate.max(0), Ordering::AcqRel);
            let old_dev = self
                .ctx
                .requested_device_id
                .swap(device_id.max(0), Ordering::AcqRel);
            let current = self.ctx.stream_ptr.load(Ordering::Acquire);
            if current.is_null() || old_rate != requested_rate.max(0) || old_dev != device_id.max(0)
            {
                Self::close_stream_internal(&self.ctx);
                return Self::open_stream_internal(&self.ctx, self.ctx_raw);
            }
            if let Some(api) = api() {
                let xrun_count = api
                    .stream_get_xrun_count
                    .map(|get_xruns| unsafe { get_xruns(current) }.max(0))
                    .unwrap_or(0);
                let xrun_baseline = self.ctx.xrun_baseline.swap(xrun_count, Ordering::AcqRel);
                let xrun_occurred = xrun_count > xrun_baseline;

                let stream_state = api.stream_get_state.map(|get_state| unsafe { get_state(current) });
                if stream_state == Some(AAUDIO_STREAM_STATE_STARTING)
                    || stream_state == Some(AAUDIO_STREAM_STATE_STARTED)
                {
                    if xrun_occurred {
                        // An underrun since the last start/track switch can leave scheduling in a
                        // bad state. Reopen; leaving it RUNNING with an empty ring is not enough.
                        Self::close_stream_internal(&self.ctx);
                        let ok = Self::open_stream_internal(&self.ctx, self.ctx_raw);
                        self.ctx.xrun_baseline.store(0, Ordering::Release);
                        return ok;
                    }
                    return true;
                }
                // Wait briefly if the HAL is finishing a transition into PAUSED before restarting.
                if stream_state == Some(AAUDIO_STREAM_STATE_PAUSING) {
                    let mut st = AAUDIO_STREAM_STATE_PAUSING;
                    if let Some(get_state) = api.stream_get_state {
                        for _ in 0..5 {
                            std::thread::sleep(std::time::Duration::from_millis(8));
                            st = unsafe { get_state(current) };
                            if st != AAUDIO_STREAM_STATE_PAUSING {
                                break;
                            }
                        }
                    }
                    if st == AAUDIO_STREAM_STATE_STARTING || st == AAUDIO_STREAM_STATE_STARTED {
                        return true;
                    }
                }
                // A stopped/closed/disconnected stream cannot recover by replaying into it. Reopen
                // and restart cleanly on track switches and after output underruns/stops.
                if stream_state == Some(AAUDIO_STREAM_STATE_STOPPED)
                    || stream_state == Some(AAUDIO_STREAM_STATE_CLOSED)
                    || stream_state == Some(AAUDIO_STREAM_STATE_DISCONNECTED)
                    || xrun_occurred
                {
                    Self::close_stream_internal(&self.ctx);
                    let ok = Self::open_stream_internal(&self.ctx, self.ctx_raw);
                    self.ctx.xrun_baseline.store(0, Ordering::Release);
                    return ok;
                }
                let res = unsafe { (api.stream_request_start)(current) };
                if res == AAUDIO_OK {
                    return true;
                }
                if res == AAUDIO_ERROR_INVALID_STATE {
                    if let Some(get_state) = api.stream_get_state {
                        let st = unsafe { get_state(current) };
                        if st == AAUDIO_STREAM_STATE_STARTING || st == AAUDIO_STREAM_STATE_STARTED {
                            return true;
                        }
                    }
                }
                Self::close_stream_internal(&self.ctx);
                return Self::open_stream_internal(&self.ctx, self.ctx_raw);
            }
            false
        }

        /// Reassert output using the currently requested HAL rate/device (never resetting routing
        /// to device 0), reopening only when `start()` finds a stopped/underrun/stale stream.
        pub fn ensure_playing(&self) -> bool {
            let requested_rate = self.ctx.requested_rate.load(Ordering::Acquire);
            let requested_device_id = self.ctx.requested_device_id.load(Ordering::Acquire);
            self.start(requested_rate.max(0), requested_device_id.max(0))
        }

        pub fn pause(&self) {
            let _lock = self.lifecycle_lock.lock();
            self.ctx.want_playing.store(false, Ordering::Release);
            let stream = self.ctx.stream_ptr.load(Ordering::Acquire);
            if !stream.is_null() {
                if let Some(api) = api() {
                    unsafe {
                        let _ = (api.stream_request_pause)(stream);
                    }
                }
            }
        }

        pub fn route_device(&self, requested_rate: i32, device_id: i32) {
            let _lock = self.lifecycle_lock.lock();
            let req_rate = requested_rate.max(0);
            let req_dev = device_id.max(0);
            let old_rate = self.ctx.requested_rate.swap(req_rate, Ordering::AcqRel);
            let old_dev = self.ctx.requested_device_id.swap(req_dev, Ordering::AcqRel);
            let has_stream = !self.ctx.stream_ptr.load(Ordering::Acquire).is_null();
            if has_stream && (old_rate != req_rate || old_dev != req_dev) {
                Self::close_stream_internal(&self.ctx);
                Self::open_stream_internal(&self.ctx, self.ctx_raw);
            }
        }

        pub fn sample_rate(&self) -> i32 {
            self.ctx.sample_rate.load(Ordering::Acquire)
        }

        pub fn is_open(&self) -> bool {
            !self.ctx.stream_ptr.load(Ordering::Acquire).is_null()
        }

        pub fn is_playing(&self) -> bool {
            if !self.ctx.want_playing.load(Ordering::Acquire) || !self.is_open() {
                return false;
            }
            let stream = self.ctx.stream_ptr.load(Ordering::Acquire);
            if stream.is_null() {
                return false;
            }
            if let Some(api) = api() {
                if let Some(get_state) = api.stream_get_state {
                    let state = unsafe { get_state(stream) };
                    return state == AAUDIO_STREAM_STATE_STARTING
                        || state == AAUDIO_STREAM_STATE_STARTED;
                }
            }
            // Older NDK/runtime without AAudioStream_getState: `want_playing && open` is the best
            // available fallback; start() still probes/reopens on track switches and errors.
            true
        }
    }

    impl Drop for AAudioOutput {
        fn drop(&mut self) {
            self.ctx.shutdown.store(true, Ordering::Release);
            self.ctx.want_playing.store(false, Ordering::Release);
            Self::close_stream_internal(&self.ctx);
            if let Ok(_g) = self.ctx.recover_signal.lock() {
                self.ctx.recover_cv.notify_all();
            }
            if let Some(h) = self.recover_thread.take() {
                let _ = h.join();
            }
            unsafe {
                drop(Arc::from_raw(self.ctx_raw));
            }
        }
    }
}

#[cfg(not(target_os = "android"))]
mod host_impl {
    use std::sync::atomic::{AtomicBool, AtomicI32, Ordering};
    use std::sync::Arc;

    pub trait RenderTarget: Send + Sync + 'static {
        fn on_stream_config(&self, sample_rate: i32, channels: i32, device_id: i32);
        fn render_interleaved_f32(&self, out: &mut [f32]) -> bool;
    }

    pub fn is_supported() -> bool {
        false
    }

    pub struct AAudioOutput {
        target: Arc<dyn RenderTarget>,
        sample_rate: AtomicI32,
        playing: AtomicBool,
    }

    impl AAudioOutput {
        pub fn new(target: Arc<dyn RenderTarget>) -> Self {
            Self {
                target,
                sample_rate: AtomicI32::new(48_000),
                playing: AtomicBool::new(false),
            }
        }

        pub fn start(&self, requested_rate: i32, device_id: i32) -> bool {
            let rate = if requested_rate > 0 { requested_rate } else { 48_000 };
            self.sample_rate.store(rate, Ordering::Release);
            self.target.on_stream_config(rate, 2, device_id);
            self.playing.store(true, Ordering::Release);
            true
        }

        pub fn ensure_playing(&self) -> bool {
            self.playing.store(true, Ordering::Release);
            true
        }

        pub fn pause(&self) {
            self.playing.store(false, Ordering::Release);
        }

        pub fn route_device(&self, requested_rate: i32, device_id: i32) {
            let rate = if requested_rate > 0 { requested_rate } else { 48_000 };
            self.sample_rate.store(rate, Ordering::Release);
            self.target.on_stream_config(rate, 2, device_id);
        }

        pub fn sample_rate(&self) -> i32 {
            self.sample_rate.load(Ordering::Acquire)
        }

        pub fn is_open(&self) -> bool {
            self.playing.load(Ordering::Acquire)
        }

        pub fn is_playing(&self) -> bool {
            self.playing.load(Ordering::Acquire)
        }
    }
}

#[cfg(target_os = "android")]
pub use android_impl::{is_supported, AAudioOutput, RenderTarget};
#[cfg(not(target_os = "android"))]
pub use host_impl::{is_supported, AAudioOutput, RenderTarget};
