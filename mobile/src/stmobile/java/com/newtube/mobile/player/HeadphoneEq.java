package com.newtube.mobile.player;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.Nullable;
import androidx.media3.common.audio.AudioProcessor;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * MEETUBE(autoeq): headphone correction from AutoEq (github.com/jaakkopasanen/AutoEq, MIT) - its
 * ParametricEQ.txt for one headphone model run inside the native Rust 64-bit Parametric EQ engine
 * inside the player's audio sink. Independent of the equalizer bypass switch: a chosen headphone is on.
 */
public final class HeadphoneEq {
    private static final String PREFS = "meetube_audio";
    private static final String KEY_NAME = "autoeq_name";
    private static final String KEY_PROFILE = "autoeq_profile";

    private static final AtomicInteger sVersion = new AtomicInteger(1);
    @Nullable
    private static volatile ParametricEq.Profile sEqProfile;
    private static boolean sLoaded;

    private HeadphoneEq() {
    }

    /** A processor for one audio sink; follows {@link #set} / {@link #clear} live via Rust DSP. */
    public static AudioProcessor processor(Context context) {
        load(context);
        return ParametricEq.processorForSource(new ParametricEq.ProfileSource() {
            @Override public @Nullable ParametricEq.Profile currentProfile() { return sEqProfile; }
            @Override public int version() { return sVersion.get(); }
        });
    }

    /** The chosen headphone, or "" for none. */
    public static String name(Context context) {
        return prefs(context).getString(KEY_NAME, "");
    }

    @Nullable
    public static String rawProfileText(Context context) {
        return prefs(context).getString(KEY_PROFILE, null);
    }

    /** True when native Rust AutoEq headphone correction is active and not bypassed. */
    public static boolean isActive(Context context) {
        load(context);
        ParametricEq.Profile p = sEqProfile;
        return p != null
                && !p.bypassed
                && com.newtube.mobile.dsp.MeetubeNative.isAvailable()
                && !com.newtube.mobile.ui.meetune.MeeTuneBitPerfect.isBitPerfectBypassActive();
    }

    @Nullable
    public static ParametricEq.Profile activeProfile(Context context) {
        load(context);
        return sEqProfile != null ? sEqProfile.copy() : null;
    }

    /** Saves and applies a ParametricEQ.txt; false (nothing changed) when it holds no filter. */
    public static boolean set(Context context, String name, String parametricEq) {
        Profile profile = Profile.parse(parametricEq);
        if (profile == null) {
            return false;
        }
        prefs(context).edit().putString(KEY_NAME, name).putString(KEY_PROFILE, parametricEq).apply();
        sLoaded = true;
        sEqProfile = toParametricProfile(profile);
        sVersion.incrementAndGet();
        AudioEffects.reapplyEqualizer();
        return true;
    }

    public static void clear(Context context) {
        prefs(context).edit().remove(KEY_NAME).remove(KEY_PROFILE).apply();
        sLoaded = true;
        sEqProfile = null;
        sVersion.incrementAndGet();
        AudioEffects.reapplyEqualizer();
    }

    private static synchronized void load(Context context) {
        if (!sLoaded) {
            sLoaded = true;
            String text = prefs(context).getString(KEY_PROFILE, null);
            Profile p = text != null ? Profile.parse(text) : null;
            sEqProfile = p != null ? toParametricProfile(p) : null;
        }
    }

    private static ParametricEq.Profile toParametricProfile(Profile profile) {
        List<ParametricEq.Band> bands = new ArrayList<>(profile.fc.length);
        for (int i = 0; i < profile.fc.length; i++) {
            ParametricEq.FilterType ft;
            switch (profile.types[i]) {
                case "LSC":
                case "LS":
                    ft = ParametricEq.FilterType.LOW_SHELF;
                    break;
                case "HSC":
                case "HS":
                    ft = ParametricEq.FilterType.HIGH_SHELF;
                    break;
                default:
                    ft = ParametricEq.FilterType.PEAKING;
                    break;
            }
            bands.add(new ParametricEq.Band(true, ft, profile.fc[i], profile.gainDb[i], profile.q[i]));
        }
        return new ParametricEq.Profile(profile.preampDb, false, false, bands);
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** AutoEq's ParametricEQ.txt: "Preamp: -6.1 dB", "Filter 1: ON PK Fc 105 Hz Gain 6.4 dB Q 0.70". */
    static final class Profile {
        private static final Pattern PREAMP = Pattern.compile("Preamp:\\s*(-?[\\d.]+)\\s*dB");
        private static final Pattern FILTER = Pattern.compile(
                "Filter\\s*\\d+:\\s*ON\\s+(PK|LSC|HSC|LS|HS)\\s+Fc\\s+([\\d.]+)\\s*Hz\\s+Gain\\s+(-?[\\d.]+)\\s*dB\\s+Q\\s+([\\d.]+)");

        final double preampDb;
        final String[] types;
        final double[] fc;
        final double[] gainDb;
        final double[] q;

        private Profile(double preampDb, List<String> types, List<double[]> values) {
            this.preampDb = preampDb;
            this.types = types.toArray(new String[0]);
            fc = new double[values.size()];
            gainDb = new double[values.size()];
            q = new double[values.size()];
            for (int i = 0; i < values.size(); i++) {
                fc[i] = values.get(i)[0];
                gainDb[i] = values.get(i)[1];
                q[i] = values.get(i)[2];
            }
        }

        @Nullable
        static Profile parse(String text) {
            Matcher preamp = PREAMP.matcher(text);
            double preampDb = preamp.find() ? Double.parseDouble(preamp.group(1)) : 0;
            List<String> types = new ArrayList<>();
            List<double[]> values = new ArrayList<>();
            Matcher filter = FILTER.matcher(text);
            while (filter.find()) {
                double q = Double.parseDouble(filter.group(4));
                if (q <= 0) {
                    continue;
                }
                types.add(filter.group(1).toUpperCase(Locale.US));
                values.add(new double[] {Double.parseDouble(filter.group(2)), Double.parseDouble(filter.group(3)), q});
            }
            return values.isEmpty() ? null : new Profile(preampDb, types, values);
        }

        /**
         * Normalized biquad coefficients {b0, b1, b2, a1, a2} per filter at {@code sampleRate}
         * (RBJ Audio EQ Cookbook, as AutoEq designs them); filters at or past Nyquist are dropped.
         */
        double[][] coefficients(int sampleRate) {
            List<double[]> result = new ArrayList<>();
            for (int i = 0; i < fc.length; i++) {
                if (fc[i] <= 0 || fc[i] >= sampleRate / 2.0) {
                    continue;
                }
                double a = Math.pow(10, gainDb[i] / 40);
                double w0 = 2 * Math.PI * fc[i] / sampleRate;
                double cos = Math.cos(w0);
                double alpha = Math.sin(w0) / (2 * q[i]);
                double sq = 2 * Math.sqrt(a) * alpha;
                double b0, b1, b2, a0, a1, a2;
                switch (types[i]) {
                    case "LSC":
                    case "LS":
                        b0 = a * ((a + 1) - (a - 1) * cos + sq);
                        b1 = 2 * a * ((a - 1) - (a + 1) * cos);
                        b2 = a * ((a + 1) - (a - 1) * cos - sq);
                        a0 = (a + 1) + (a - 1) * cos + sq;
                        a1 = -2 * ((a - 1) + (a + 1) * cos);
                        a2 = (a + 1) + (a - 1) * cos - sq;
                        break;
                    case "HSC":
                    case "HS":
                        b0 = a * ((a + 1) + (a - 1) * cos + sq);
                        b1 = -2 * a * ((a - 1) + (a + 1) * cos);
                        b2 = a * ((a + 1) + (a - 1) * cos - sq);
                        a0 = (a + 1) - (a - 1) * cos + sq;
                        a1 = 2 * ((a - 1) - (a + 1) * cos);
                        a2 = (a + 1) - (a - 1) * cos - sq;
                        break;
                    default: // PK
                        b0 = 1 + alpha * a;
                        b1 = -2 * cos;
                        b2 = 1 - alpha * a;
                        a0 = 1 + alpha / a;
                        a1 = -2 * cos;
                        a2 = 1 - alpha / a;
                        break;
                }
                result.add(new double[] {b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0});
            }
            return result.toArray(new double[0][]);
        }
    }
}
