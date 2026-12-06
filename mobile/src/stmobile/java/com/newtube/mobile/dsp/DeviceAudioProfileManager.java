package com.newtube.mobile.dsp;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.liskovsoft.sharedutils.mylogger.Log;
import com.newtube.mobile.player.AudioEffects;
import com.newtube.mobile.player.HeadphoneEq;
import com.newtube.mobile.player.ParametricEq;
import com.newtube.mobile.ui.meetune.MeeTune;
import com.newtube.mobile.ui.meetune.MeeTuneSpatial;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Locale;

/**
 * Monitors Android audio output routing ({@link AudioDeviceCallback}) to:
 * <ol>
 *   <li>Route {@link RustAudioEngine} cleanly onto connected USB DACs, wired headsets, Bluetooth
 *       A2DP/LE headsets, or speakers with optimal sample rates.</li>
 *   <li>Automatically persist and restore per-device EQ &amp; audiophile DSP profiles
 *       (Parametric EQ, AutoEq headphone model, Spatializer, BS2B Crossfeed, True-Peak LUFS, IR Convolver).</li>
 * </ol>
 */
public final class DeviceAudioProfileManager {
    private static final String TAG = "DeviceAudioProfiles";
    private static final String PREFS = "meetube_device_profiles";
    private static final String KEY_ENABLED = "auto_profile_switch_enabled";
    private static final String KEY_PREFIX = "dev_";

    private static volatile boolean sInstalled;
    private static volatile boolean sApplyingProfile;
    private static volatile String sActiveDeviceKey = "speaker:builtin";
    private static volatile String sActiveDeviceLabel = "Built-in Speaker";
    private static volatile int sActiveSampleRate = 48_000;
    private static volatile int sActiveDeviceId = 0;

    private DeviceAudioProfileManager() {
    }

    public static void install(@NonNull Application app) {
        if (sInstalled) return;
        sInstalled = true;
        AudioManager am = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return;
        refreshActiveDevice(app, am, false);
        am.registerAudioDeviceCallback(new AudioDeviceCallback() {
            @Override
            public void onAudioDevicesAdded(AudioDeviceInfo[] addedDevices) {
                refreshActiveDevice(app, am, true);
            }

            @Override
            public void onAudioDevicesRemoved(AudioDeviceInfo[] removedDevices) {
                refreshActiveDevice(app, am, true);
            }
        }, new Handler(Looper.getMainLooper()));
    }

    public static boolean isEnabled(@Nullable Context context) {
        return context != null && prefs(context).getBoolean(KEY_ENABLED, true);
    }

    public static void setEnabled(@NonNull Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply();
        if (enabled) {
            saveActiveDeviceSnapshot(context);
        }
    }

    public static String getActiveDeviceLabel() {
        return sActiveDeviceLabel;
    }

    public static String getActiveDeviceKey() {
        return sActiveDeviceKey;
    }

    public static int getActiveBestSampleRate() {
        return sActiveSampleRate;
    }

    /** Saves the current DSP parameters under whichever output device is active right now. */
    public static void saveActiveDeviceSnapshot(@Nullable Context context) {
        if (context == null || sApplyingProfile || !isEnabled(context)) {
            return;
        }
        String key = sActiveDeviceKey;
        if (key == null || key.isEmpty()) return;
        try {
            JSONObject obj = new JSONObject();
            obj.put("peq", ParametricEq.toJson(ParametricEq.current(context)));
            obj.put("peq_name", ParametricEq.activePresetName(context));
            String hpName = HeadphoneEq.name(context);
            String hpRaw = HeadphoneEq.rawProfileText(context);
            if (!hpName.isEmpty() && hpRaw != null && !hpRaw.isEmpty()) {
                obj.put("autoeq_name", hpName);
                obj.put("autoeq_raw", hpRaw);
            }
            obj.put("spatial", MeeTuneSpatial.level(context));
            obj.put("bs2b", MeeTune.bs2bMode(context));
            obj.put("lufs_on", MeeTune.lufsEnabled(context));
            obj.put("lufs_target", (double) MeeTune.lufsTarget(context));
            obj.put("ir_on", MeeTune.irEnabled(context));
            obj.put("ir_wet", (double) MeeTune.irWetMix(context));
            prefs(context).edit().putString(KEY_PREFIX + key, obj.toString()).apply();
        } catch (JSONException ignored) {
        }
    }

    private static synchronized void refreshActiveDevice(
            @NonNull Context context, @NonNull AudioManager am, boolean allowProfileSwap) {
        AudioDeviceInfo[] outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
        AudioDeviceInfo picked = pickPreferredDevice(outputs);
        String prevKey = sActiveDeviceKey;
        String nextKey;
        String nextLabel;
        int bestRate = 48_000;
        int devId = 0;

        if (picked != null) {
            devId = picked.getId();
            int type = picked.getType();
            String name = picked.getProductName() != null ? picked.getProductName().toString().trim() : "";
            String cleanName = name.toLowerCase(Locale.US).replaceAll("[^a-z0-9]+", "_");
            if (cleanName.isEmpty()) cleanName = "default";
            if (isUsbType(type)) {
                nextKey = "usb:" + cleanName;
                nextLabel = name.isEmpty() ? "USB DAC" : "USB DAC • " + name;
            } else if (isWiredType(type)) {
                nextKey = "wired:headset";
                nextLabel = name.isEmpty() ? "Wired Headset" : "Wired • " + name;
            } else if (isBluetoothType(type)) {
                nextKey = "bt:" + cleanName;
                nextLabel = name.isEmpty() ? "Bluetooth Audio" : "Bluetooth • " + name;
            } else {
                nextKey = "speaker:builtin";
                nextLabel = "Built-in Speaker";
            }
            bestRate = selectOptimalSampleRate(picked.getSampleRates());
        } else {
            nextKey = "speaker:builtin";
            nextLabel = "Built-in Speaker";
        }

        sActiveDeviceKey = nextKey;
        sActiveDeviceLabel = nextLabel;
        sActiveSampleRate = bestRate;
        sActiveDeviceId = devId;

        RustAudioEngine.get().routeAudioDevice(bestRate, devId);

        if (allowProfileSwap && isEnabled(context) && !nextKey.equals(prevKey)) {
            Log.d(TAG, "Audio route changed: " + prevKey + " -> " + nextKey + " (" + bestRate + " Hz)");
            // Persist old device snapshot first without clobbering the newly loaded target profile
            saveSnapshotForKey(context, prevKey);
            loadSnapshotForKey(context, nextKey);
        }
    }

    private static void saveSnapshotForKey(@NonNull Context context, @Nullable String key) {
        if (key == null || key.isEmpty()) return;
        String prev = sActiveDeviceKey;
        sActiveDeviceKey = key;
        saveActiveDeviceSnapshot(context);
        sActiveDeviceKey = prev;
    }

    private static void loadSnapshotForKey(@NonNull Context context, @NonNull String key) {
        String raw = prefs(context).getString(KEY_PREFIX + key, null);
        if (raw == null || raw.isEmpty()) {
            saveActiveDeviceSnapshot(context);
            return;
        }
        sApplyingProfile = true;
        try {
            JSONObject obj = new JSONObject(raw);
            JSONObject peqObj = obj.optJSONObject("peq");
            ParametricEq.Profile peq = peqObj != null ? ParametricEq.fromJson(peqObj) : null;
            if (peq != null) {
                ParametricEq.applyLive(context, peq, obj.optString("peq_name", "Custom"));
            }
            String hpName = obj.optString("autoeq_name", "");
            String hpRaw = obj.optString("autoeq_raw", "");
            if (!hpName.isEmpty() && !hpRaw.isEmpty()) {
                HeadphoneEq.set(context, hpName, hpRaw);
            } else {
                HeadphoneEq.clear(context);
            }
            MeeTuneSpatial.setLevel(context, obj.optInt("spatial", MeeTuneSpatial.level(context)));
            MeeTune.setBs2bMode(context, obj.optInt("bs2b", 0));
            MeeTune.setLufsEnabled(context, obj.optBoolean("lufs_on", false));
            MeeTune.setLufsTarget(context, (float) obj.optDouble("lufs_target", -16.0));
            MeeTune.setIrEnabled(context, obj.optBoolean("ir_on", false));
            MeeTune.setIrWetMix(context, (float) obj.optDouble("ir_wet", 0.45));
            AudioEffects.reapplyEqualizer();
            RustAudioEngine.get().syncDsp(context);
        } catch (JSONException ignored) {
        } finally {
            sApplyingProfile = false;
        }
    }

    @Nullable
    private static AudioDeviceInfo pickPreferredDevice(@Nullable AudioDeviceInfo[] outputs) {
        if (outputs == null || outputs.length == 0) return null;
        AudioDeviceInfo best = null;
        int bestPriority = -1;
        for (AudioDeviceInfo d : outputs) {
            if (d == null || !d.isSink()) continue;
            int t = d.getType();
            int prio;
            if (isUsbType(t)) prio = 40;
            else if (isWiredType(t)) prio = 30;
            else if (isBluetoothType(t)) prio = 20;
            else if (t == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) prio = 10;
            else prio = 5;
            if (prio > bestPriority) {
                bestPriority = prio;
                best = d;
            }
        }
        return best;
    }

    private static int selectOptimalSampleRate(@Nullable int[] rates) {
        if (rates == null || rates.length == 0) return 48_000;
        int best = 48_000;
        for (int r : rates) {
            if (r >= 44_100 && r <= 192_000 && r > best) {
                best = r;
            }
        }
        return best;
    }

    private static boolean isUsbType(int t) {
        return t == AudioDeviceInfo.TYPE_USB_DEVICE
                || t == AudioDeviceInfo.TYPE_USB_HEADSET
                || t == AudioDeviceInfo.TYPE_USB_ACCESSORY;
    }

    private static boolean isWiredType(int t) {
        return t == AudioDeviceInfo.TYPE_WIRED_HEADSET
                || t == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                || t == AudioDeviceInfo.TYPE_LINE_ANALOG;
    }

    private static boolean isBluetoothType(int t) {
        return t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                || t == AudioDeviceInfo.TYPE_HEARING_AID
                || t == 26; // AudioDeviceInfo.TYPE_BLE_HEADSET (API 31+)
    }

    private static SharedPreferences prefs(@NonNull Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
