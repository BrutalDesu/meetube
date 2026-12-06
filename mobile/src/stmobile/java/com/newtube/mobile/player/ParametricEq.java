package com.newtube.mobile.player;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.audio.BaseAudioProcessor;

import com.newtube.mobile.dsp.MeetubeNative;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Studio-grade 64-bit Parametric EQ engine backed by the native Rust {@code meetube_dsp} crate.
 *
 * <p>Replaces Android's device-dependent 5-band {@code Equalizer} and fixed 7-band software EQ with
 * dynamic bands (Peaking, Low-Shelf, High-Shelf, Low-Pass, High-Pass, Notch), 64-bit RBJ biquad
 * processing, 10 ms click-free parameter smoothing, Auto-Preamp headroom compensation, C1 soft
 * clipping limiter, smoothed global bypass crossfade, custom preset CRUD, and EqualizerAPO .txt
 * import/export.
 */
public final class ParametricEq {
    public static final double MIN_FREQ_HZ = 20.0;
    public static final double MAX_FREQ_HZ = 20_000.0;
    public static final double MIN_GAIN_DB = -15.0;
    public static final double MAX_GAIN_DB = 15.0;
    public static final double MIN_Q = 0.1;
    public static final double MAX_Q = 18.0;
    public static final double MIN_PREAMP_DB = -24.0;
    public static final double MAX_PREAMP_DB = 12.0;
    public static final int MAX_BANDS = 32;

    private static final String PREFS = "meetube_audio";
    private static final String KEY_PROFILE = "peq_profile_v1";
    private static final String KEY_PRESET_NAME = "peq_preset_name_v1";
    private static final String KEY_CUSTOM_PRESETS = "peq_custom_presets_v1";

    private static final double[] DEFAULT_FREQS = {
            31.0, 62.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0, 16000.0
    };

    public static final List<String> BUILTIN_PRESET_NAMES = Collections.unmodifiableList(
            Arrays.asList("Flat", "Bass Boost", "Vocal Clarity", "Studio Monitor", "V-Shape"));

    public enum FilterType {
        PEAKING(0, "PK", "Peak", true),
        LOW_SHELF(1, "LS", "Low shelf", true),
        HIGH_SHELF(2, "HS", "High shelf", true),
        LOW_PASS(3, "LP", "Low pass", false),
        HIGH_PASS(4, "HP", "High pass", false),
        NOTCH(5, "NO", "Notch", false);

        public final int code;
        public final String shortLabel;
        public final String displayName;
        public final boolean hasGain;

        FilterType(int code, String shortLabel, String displayName, boolean hasGain) {
            this.code = code;
            this.shortLabel = shortLabel;
            this.displayName = displayName;
            this.hasGain = hasGain;
        }

        public static FilterType fromCode(int code) {
            for (FilterType t : values()) {
                if (t.code == code) return t;
            }
            return PEAKING;
        }
    }

    public static final class Band {
        public boolean enabled;
        public FilterType type;
        public double freqHz;
        public double gainDb;
        public double q;

        public Band(boolean enabled, FilterType type, double freqHz, double gainDb, double q) {
            this.enabled = enabled;
            this.type = type != null ? type : FilterType.PEAKING;
            this.freqHz = clamp(freqHz, MIN_FREQ_HZ, MAX_FREQ_HZ, 1000.0);
            this.gainDb = clamp(gainDb, MIN_GAIN_DB, MAX_GAIN_DB, 0.0);
            this.q = clamp(q, MIN_Q, MAX_Q, 1.41);
        }

        public Band copy() {
            return new Band(enabled, type, freqHz, gainDb, q);
        }
    }

    public static final class Profile {
        public double preampDb;
        public boolean autoPreamp;
        public boolean bypassed;
        public final List<Band> bands;

        public Profile(double preampDb, boolean autoPreamp, boolean bypassed, List<Band> bands) {
            this.preampDb = clamp(preampDb, MIN_PREAMP_DB, MAX_PREAMP_DB, 0.0);
            this.autoPreamp = autoPreamp;
            this.bypassed = bypassed;
            this.bands = new ArrayList<>(bands.size());
            for (Band b : bands) {
                if (this.bands.size() < MAX_BANDS) {
                    this.bands.add(b.copy());
                }
            }
        }

        public Profile copy() {
            return new Profile(preampDb, autoPreamp, bypassed, bands);
        }
    }

    public static final class CustomPreset {
        public final String name;
        public final Profile profile;

        public CustomPreset(String name, Profile profile) {
            this.name = name;
            this.profile = profile;
        }
    }

    private static final AtomicInteger sVersion = new AtomicInteger(1);
    @Nullable
    private static volatile Profile sActive;
    private static boolean sLoaded;

    private ParametricEq() {
    }

    public interface ProfileSource {
        @Nullable Profile currentProfile();
        int version();
    }

    public static AudioProcessor processor(Context context) {
        ensureLoaded(context);
        return processorForSource(new ProfileSource() {
            @Override public @Nullable Profile currentProfile() { return sActive; }
            @Override public int version() { return sVersion.get(); }
        });
    }

    public static AudioProcessor processorForSource(ProfileSource source) {
        return new Processor(source);
    }

    public static void notifyChanged() {
        sVersion.incrementAndGet();
    }

    public static synchronized Profile current(Context context) {
        ensureLoaded(context);
        return sActive != null ? sActive.copy() : builtinPreset("Flat");
    }

    public static synchronized String activePresetName(Context context) {
        return prefs(context).getString(KEY_PRESET_NAME, "Flat");
    }

    public static synchronized boolean isBypassed(Context context) {
        ensureLoaded(context);
        return sActive == null || sActive.bypassed;
    }

    /** True when native Rust 64-bit Parametric EQ is active (not bypassed and not Bit-Perfect bypassed). */
    public static synchronized boolean isActive(Context context) {
        ensureLoaded(context);
        return sActive != null
                && !sActive.bypassed
                && MeetubeNative.isAvailable()
                && !com.newtube.mobile.ui.meetune.MeeTuneBitPerfect.isBitPerfectBypassActive();
    }

    public static synchronized void setBypassed(Context context, boolean bypassed) {
        ensureLoaded(context);
        Profile next = current(context);
        next.bypassed = bypassed;
        sActive = next;
        saveProfileOnly(context, next);
        prefs(context).edit().putBoolean("equalizer_enabled", !bypassed).apply();
        AudioEffects.reapplyEqualizer();
    }

    public static synchronized void applyLive(Context context, Profile profile, @Nullable String presetName) {
        Profile clean = profile.copy();
        sActive = clean;
        sLoaded = true;
        SharedPreferences.Editor ed = prefs(context).edit()
                .putString(KEY_PROFILE, toJson(clean).toString())
                .putBoolean("equalizer_enabled", !clean.bypassed);
        if (presetName != null) {
            ed.putString(KEY_PRESET_NAME, presetName);
        }
        ed.apply();
        AudioEffects.reapplyEqualizer();
    }

    public static synchronized Profile applyBuiltinPreset(Context context, String name) {
        Profile preset = builtinPreset(name);
        preset.bypassed = false;
        applyLive(context, preset, name);
        return preset;
    }

    public static CharSequence summary(Context context) {
        ensureLoaded(context);
        if (sActive == null || sActive.bypassed) {
            return context.getString(com.liskovsoft.smartyoutubetv2.tv.R.string.mobile_settings_off);
        }
        String name = activePresetName(context);
        return name.isEmpty() ? "Custom" : name;
    }

    // -------------------------------------------------------------------------
    // Built-in Presets
    // -------------------------------------------------------------------------

    public static Profile builtinPreset(String name) {
        switch (name) {
            case "Bass Boost":
                return fromSpecs(0.0, true, new Object[][] {
                        {FilterType.LOW_SHELF, 75.0, 6.5, 0.71},
                        {FilterType.PEAKING, 140.0, 3.0, 1.2},
                        {FilterType.PEAKING, 280.0, -1.0, 1.4},
                        {FilterType.PEAKING, 500.0, 0.0, 1.41},
                        {FilterType.PEAKING, 1000.0, 0.0, 1.41},
                        {FilterType.PEAKING, 2000.0, 0.0, 1.41},
                        {FilterType.PEAKING, 4000.0, 1.0, 1.41},
                        {FilterType.PEAKING, 8000.0, 1.5, 1.2},
                        {FilterType.PEAKING, 12000.0, 1.5, 1.0},
                        {FilterType.HIGH_SHELF, 16000.0, 1.0, 0.71}
                });
            case "Vocal Clarity":
                return fromSpecs(0.0, true, new Object[][] {
                        {FilterType.LOW_SHELF, 70.0, -3.5, 0.71},
                        {FilterType.PEAKING, 160.0, -1.5, 1.2},
                        {FilterType.PEAKING, 300.0, -2.0, 1.1},
                        {FilterType.PEAKING, 800.0, 1.0, 1.41},
                        {FilterType.PEAKING, 1800.0, 3.5, 1.3},
                        {FilterType.PEAKING, 3200.0, 4.5, 1.4},
                        {FilterType.PEAKING, 5500.0, 2.5, 1.6},
                        {FilterType.PEAKING, 8000.0, 1.0, 1.41},
                        {FilterType.PEAKING, 12000.0, 1.5, 1.2},
                        {FilterType.HIGH_SHELF, 15000.0, 2.0, 0.71}
                });
            case "Studio Monitor":
                return fromSpecs(0.0, true, new Object[][] {
                        {FilterType.LOW_SHELF, 42.0, 1.5, 0.71},
                        {FilterType.PEAKING, 90.0, 0.5, 1.2},
                        {FilterType.PEAKING, 210.0, -1.2, 1.3},
                        {FilterType.PEAKING, 500.0, 0.0, 1.41},
                        {FilterType.PEAKING, 1000.0, 0.0, 1.41},
                        {FilterType.PEAKING, 2200.0, 1.0, 1.4},
                        {FilterType.PEAKING, 3600.0, 1.5, 1.6},
                        {FilterType.PEAKING, 6500.0, -0.8, 2.0},
                        {FilterType.PEAKING, 10000.0, 1.5, 1.2},
                        {FilterType.HIGH_SHELF, 14500.0, 2.0, 0.71}
                });
            case "V-Shape":
                return fromSpecs(0.0, true, new Object[][] {
                        {FilterType.LOW_SHELF, 65.0, 6.0, 0.71},
                        {FilterType.PEAKING, 130.0, 3.5, 1.2},
                        {FilterType.PEAKING, 350.0, -1.5, 1.1},
                        {FilterType.PEAKING, 800.0, -3.5, 1.0},
                        {FilterType.PEAKING, 1600.0, -3.0, 1.2},
                        {FilterType.PEAKING, 3200.0, 1.0, 1.41},
                        {FilterType.PEAKING, 5500.0, 4.0, 1.4},
                        {FilterType.PEAKING, 9000.0, 5.0, 1.3},
                        {FilterType.PEAKING, 13000.0, 4.0, 1.2},
                        {FilterType.HIGH_SHELF, 16000.0, 4.5, 0.71}
                });
            case "Flat":
            default: {
                List<Band> bands = new ArrayList<>(DEFAULT_FREQS.length);
                for (double f : DEFAULT_FREQS) {
                    bands.add(new Band(true, FilterType.PEAKING, f, 0.0, 1.41));
                }
                return new Profile(0.0, true, false, bands);
            }
        }
    }

    private static Profile fromSpecs(double preampDb, boolean autoPreamp, Object[][] rows) {
        List<Band> bands = new ArrayList<>(rows.length);
        for (Object[] r : rows) {
            bands.add(new Band(true, (FilterType) r[0], (Double) r[1], (Double) r[2], (Double) r[3]));
        }
        return new Profile(preampDb, autoPreamp, false, bands);
    }

    // -------------------------------------------------------------------------
    // Custom Preset Persistence (Save / Rename / Delete)
    // -------------------------------------------------------------------------

    public static synchronized List<CustomPreset> customPresets(Context context) {
        String raw = prefs(context).getString(KEY_CUSTOM_PRESETS, "[]");
        List<CustomPreset> out = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String name = o.optString("name", "").trim();
                JSONObject pObj = o.optJSONObject("profile");
                Profile p = pObj != null ? fromJson(pObj) : null;
                if (!name.isEmpty() && p != null) {
                    out.add(new CustomPreset(name, p));
                }
            }
        } catch (JSONException ignored) {
        }
        return out;
    }

    public static synchronized void saveCustomPreset(Context context, String name, Profile profile) {
        String trimmed = name.trim();
        if (trimmed.isEmpty()) return;
        List<CustomPreset> list = customPresets(context);
        List<CustomPreset> updated = new ArrayList<>(list.size() + 1);
        boolean replaced = false;
        for (CustomPreset cp : list) {
            if (cp.name.equalsIgnoreCase(trimmed)) {
                updated.add(new CustomPreset(trimmed, profile.copy()));
                replaced = true;
            } else {
                updated.add(cp);
            }
        }
        if (!replaced) {
            updated.add(new CustomPreset(trimmed, profile.copy()));
        }
        writeCustomPresets(context, updated);
        applyLive(context, profile, trimmed);
    }

    public static synchronized void renameCustomPreset(Context context, String oldName, String newName) {
        String target = newName.trim();
        if (target.isEmpty() || target.equals(oldName)) return;
        List<CustomPreset> list = customPresets(context);
        List<CustomPreset> updated = new ArrayList<>(list.size());
        for (CustomPreset cp : list) {
            if (cp.name.equals(oldName)) {
                updated.add(new CustomPreset(target, cp.profile));
            } else if (!cp.name.equalsIgnoreCase(target)) {
                updated.add(cp);
            }
        }
        writeCustomPresets(context, updated);
        if (oldName.equals(activePresetName(context))) {
            prefs(context).edit().putString(KEY_PRESET_NAME, target).apply();
        }
    }

    public static synchronized void deleteCustomPreset(Context context, String name) {
        List<CustomPreset> list = customPresets(context);
        List<CustomPreset> updated = new ArrayList<>(list.size());
        for (CustomPreset cp : list) {
            if (!cp.name.equals(name)) {
                updated.add(cp);
            }
        }
        writeCustomPresets(context, updated);
        if (name.equals(activePresetName(context))) {
            prefs(context).edit().putString(KEY_PRESET_NAME, "Custom").apply();
        }
    }

    private static void writeCustomPresets(Context context, List<CustomPreset> list) {
        JSONArray arr = new JSONArray();
        for (CustomPreset cp : list) {
            try {
                arr.put(new JSONObject()
                        .put("name", cp.name)
                        .put("profile", toJson(cp.profile)));
            } catch (JSONException ignored) {
            }
        }
        prefs(context).edit().putString(KEY_CUSTOM_PRESETS, arr.toString()).apply();
    }

    // -------------------------------------------------------------------------
    // EqualizerAPO .txt Import / Export & Rust Curve Queries
    // -------------------------------------------------------------------------

    @Nullable
    public static Profile parseApo(String apoText) {
        if (apoText == null || apoText.trim().isEmpty()) return null;
        if (!MeetubeNative.isAvailable()) return null;
        String packed = MeetubeNative.nativeEqParseApo(apoText);
        if (packed == null || packed.isEmpty()) return null;
        String[] lines = packed.split("\n");
        if (lines.length == 0) return null;
        double preampDb;
        try {
            preampDb = Double.parseDouble(lines[0].trim());
        } catch (NumberFormatException e) {
            return null;
        }
        List<Band> bands = new ArrayList<>(Math.max(10, lines.length - 1));
        for (int i = 1; i < lines.length; i++) {
            String[] cols = lines[i].split("\t");
            if (cols.length < 5) continue;
            try {
                boolean en = "1".equals(cols[0]);
                FilterType ft = FilterType.fromCode(Integer.parseInt(cols[1]));
                double fc = Double.parseDouble(cols[2]);
                double g = Double.parseDouble(cols[3]);
                double q = Double.parseDouble(cols[4]);
                bands.add(new Band(en, ft, fc, g, q));
            } catch (NumberFormatException ignored) {
            }
        }
        if (bands.isEmpty()) {
            // Preserve valid single-Preamp APO files by keeping at least one flat band
            bands.add(new Band(true, FilterType.PEAKING, 1000.0, 0.0, 1.41));
        }
        return new Profile(preampDb, false, false, bands);
    }

    public static String exportApo(Profile p) {
        int n = p.bands.size();
        boolean[] en = new boolean[n];
        int[] ty = new int[n];
        double[] f = new double[n];
        double[] g = new double[n];
        double[] q = new double[n];
        fillArrays(p, en, ty, f, g, q);
        if (MeetubeNative.isAvailable()) {
            return MeetubeNative.nativeEqExportApo(p.preampDb, en, ty, f, g, q);
        }
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.ROOT, "Preamp: %.2f dB\n", p.preampDb));
        for (int i = 0; i < n; i++) {
            sb.append(String.format(Locale.ROOT, "Filter %d: %s %s Fc %.2f Hz Gain %.2f dB Q %.3f\n",
                    i + 1, en[i] ? "ON" : "OFF", FilterType.fromCode(ty[i]).shortLabel, f[i], g[i], q[i]));
        }
        return sb.toString();
    }

    public static double effectivePreampDb(Profile p, int sampleRate) {
        if (!MeetubeNative.isAvailable()) return p.preampDb;
        int n = p.bands.size();
        boolean[] en = new boolean[n];
        int[] ty = new int[n];
        double[] f = new double[n];
        double[] g = new double[n];
        double[] q = new double[n];
        fillArrays(p, en, ty, f, g, q);
        return MeetubeNative.nativeEqEvaluateAutoPreampDb(
                sampleRate, p.preampDb, p.autoPreamp, p.bypassed, en, ty, f, g, q);
    }

    public static float[] evaluateResponseDb(Profile p, int sampleRate, double[] evalFreqsHz) {
        if (!MeetubeNative.isAvailable()) return new float[evalFreqsHz.length];
        int n = p.bands.size();
        boolean[] en = new boolean[n];
        int[] ty = new int[n];
        double[] f = new double[n];
        double[] g = new double[n];
        double[] q = new double[n];
        fillArrays(p, en, ty, f, g, q);
        return MeetubeNative.nativeEqEvaluateResponse(
                sampleRate, p.preampDb, p.autoPreamp, p.bypassed, en, ty, f, g, q, evalFreqsHz);
    }

    public static float[] evaluateBandResponseDb(Band b, int sampleRate, double[] evalFreqsHz) {
        if (!MeetubeNative.isAvailable()) return new float[evalFreqsHz.length];
        return MeetubeNative.nativeEqEvaluateBandResponse(
                sampleRate, b.enabled, b.type.code, b.freqHz, b.gainDb, b.q, evalFreqsHz);
    }

    private static void fillArrays(Profile p, boolean[] en, int[] ty, double[] f, double[] g, double[] q) {
        for (int i = 0; i < p.bands.size(); i++) {
            Band b = p.bands.get(i);
            en[i] = b.enabled;
            ty[i] = b.type.code;
            f[i] = b.freqHz;
            g[i] = b.gainDb;
            q[i] = b.q;
        }
    }

    // -------------------------------------------------------------------------
    // Internal persistence & helpers
    // -------------------------------------------------------------------------

    private static synchronized void ensureLoaded(Context context) {
        if (sLoaded) return;
        sLoaded = true;
        SharedPreferences sp = prefs(context);
        String raw = sp.getString(KEY_PROFILE, null);
        Profile loaded = null;
        if (raw != null) {
            try {
                loaded = fromJson(new JSONObject(raw));
            } catch (JSONException ignored) {
            }
        }
        if (loaded == null) {
            loaded = builtinPreset("Flat");
            loaded.bypassed = !sp.getBoolean("equalizer_enabled", false);
        }
        sActive = loaded;
    }

    private static void saveProfileOnly(Context context, Profile p) {
        prefs(context).edit().putString(KEY_PROFILE, toJson(p).toString()).apply();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static JSONObject toJson(Profile p) {
        JSONObject obj = new JSONObject();
        try {
            obj.put("preamp", p.preampDb);
            obj.put("autoPreamp", p.autoPreamp);
            obj.put("bypassed", p.bypassed);
            JSONArray arr = new JSONArray();
            for (Band b : p.bands) {
                arr.put(new JSONObject()
                        .put("en", b.enabled)
                        .put("ty", b.type.code)
                        .put("f", b.freqHz)
                        .put("g", b.gainDb)
                        .put("q", b.q));
            }
            obj.put("bands", arr);
        } catch (JSONException ignored) {
        }
        return obj;
    }

    @Nullable
    private static Profile fromJson(JSONObject obj) {
        JSONArray arr = obj.optJSONArray("bands");
        if (arr == null || arr.length() == 0) return null;
        List<Band> bands = new ArrayList<>(arr.length());
        for (int i = 0; i < arr.length(); i++) {
            JSONObject b = arr.optJSONObject(i);
            if (b == null) continue;
            bands.add(new Band(
                    b.optBoolean("en", true),
                    FilterType.fromCode(b.optInt("ty", 0)),
                    b.optDouble("f", 1000.0),
                    b.optDouble("g", 0.0),
                    b.optDouble("q", 1.41)));
        }
        if (bands.isEmpty()) return null;
        return new Profile(
                obj.optDouble("preamp", 0.0),
                obj.optBoolean("autoPreamp", true),
                obj.optBoolean("bypassed", false),
                bands);
    }

    private static double clamp(double value, double lo, double hi, double fallback) {
        if (!Double.isFinite(value)) return fallback;
        return Math.max(lo, Math.min(hi, value));
    }

    // -------------------------------------------------------------------------
    // Real-time Media3 AudioProcessor backed by Rust ParametricEqProcessor
    // -------------------------------------------------------------------------

    private static final class Processor extends BaseAudioProcessor {
        private final ProfileSource mSource;
        private long mHandle;
        private int mAppliedVersion = -1;
        private boolean mFloat;
        private byte[] mInScratch = new byte[0];
        private byte[] mOutScratch = new byte[0];

        Processor(ProfileSource source) {
            mSource = source;
        }

        @Override
        protected AudioFormat onConfigure(AudioFormat inputAudioFormat) {
            if (inputAudioFormat.channelCount < 1 || inputAudioFormat.channelCount > 8
                    || (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT
                    && inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT)) {
                return AudioFormat.NOT_SET;
            }
            return inputAudioFormat;
        }

        @Override
        protected void onFlush() {
            mFloat = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT;
            if (mHandle == 0 && MeetubeNative.isAvailable()) {
                mHandle = MeetubeNative.nativeEqCreate(inputAudioFormat.sampleRate, inputAudioFormat.channelCount);
                mAppliedVersion = -1;
            } else if (mHandle != 0) {
                MeetubeNative.nativeEqConfigure(mHandle, inputAudioFormat.sampleRate, inputAudioFormat.channelCount);
            }
            syncIfNeeded();
        }

        @Override
        protected void onReset() {
            if (mHandle != 0) {
                MeetubeNative.nativeEqDestroy(mHandle);
                mHandle = 0;
            }
            mAppliedVersion = -1;
        }

        @Override
        public void queueInput(ByteBuffer input) {
            int size = input.remaining();
            if (size == 0) return;
            syncIfNeeded();
            ByteBuffer output = replaceOutputBuffer(size);
            if (mHandle == 0 || !MeetubeNative.isAvailable()
                    || com.newtube.mobile.ui.meetune.MeeTuneBitPerfect.isBitPerfectBypassActive()) {
                output.put(input);
                output.flip();
                return;
            }
            if (input.isDirect() && output.isDirect()) {
                int written = MeetubeNative.nativeEqProcessDirect(
                        mHandle, input, input.position(), size,
                        output, output.position(), output.capacity() - output.position(), mFloat);
                if (written >= 0) {
                    input.position(input.limit());
                    output.position(output.position() + written);
                    output.flip();
                    return;
                }
            }
            if (mInScratch.length < size) mInScratch = new byte[size];
            if (mOutScratch.length < size) mOutScratch = new byte[size];
            input.get(mInScratch, 0, size);
            int written = MeetubeNative.nativeEqProcessBytes(mHandle, mInScratch, size, mOutScratch, mFloat);
            output.put(mOutScratch, 0, written);
            output.flip();
        }

        private void syncIfNeeded() {
            if (mHandle == 0) return;
            int version = mSource.version();
            if (mAppliedVersion == version) return;
            mAppliedVersion = version;
            Profile p = mSource.currentProfile();
            if (p == null) {
                MeetubeNative.nativeEqUpdate(
                        mHandle, 0.0, false, true,
                        new boolean[0], new int[0], new double[0], new double[0], new double[0]);
                return;
            }
            int n = p.bands.size();
            boolean[] en = new boolean[n];
            int[] ty = new int[n];
            double[] f = new double[n];
            double[] g = new double[n];
            double[] q = new double[n];
            fillArrays(p, en, ty, f, g, q);
            MeetubeNative.nativeEqUpdate(mHandle, p.preampDb, p.autoPreamp, p.bypassed, en, ty, f, g, q);
        }
    }
}
