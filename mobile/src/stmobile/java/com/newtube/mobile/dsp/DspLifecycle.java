package com.newtube.mobile.dsp;

import android.app.Activity;
import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Bundle;
import android.os.PowerManager;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import com.newtube.mobile.ui.meetune.MeeTuneEq;

import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Tracks foreground Activity visibility ({@code onStart}/{@code onStop}) and interactive screen state
 * ({@link Intent#ACTION_SCREEN_OFF} / {@link Intent#ACTION_SCREEN_ON}) so non-audio-output DSP
 * tasks (10-band spectrum visualizer and Automix beat probing) short-circuit to zero CPU work when
 * the app is backgrounded or the screen is off.
 */
public final class DspLifecycle {
    public interface Listener {
        void onUiActiveChanged(boolean active);
    }

    private static volatile boolean sInstalled;
    private static volatile int sStartedActivities;
    private static volatile boolean sScreenOn = true;
    // Defaults to true until Application.onCreate installs real lifecycle monitoring (keeps unit tests clean).
    private static volatile boolean sUiActive = true;
    private static final CopyOnWriteArrayList<Listener> sListeners = new CopyOnWriteArrayList<>();

    private DspLifecycle() {
    }

    public static synchronized void install(@NonNull Application app) {
        if (sInstalled) return;
        sInstalled = true;
        PowerManager pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
        sScreenOn = pm == null || pm.isInteractive();
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        ContextCompat.registerReceiver(app, new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                String action = intent != null ? intent.getAction() : null;
                if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                    sScreenOn = false;
                    recompute();
                } else if (Intent.ACTION_SCREEN_ON.equals(action)) {
                    sScreenOn = true;
                    recompute();
                }
            }
        }, filter, ContextCompat.RECEIVER_NOT_EXPORTED);

        app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override
            public void onActivityStarted(@NonNull Activity activity) {
                sStartedActivities++;
                PowerManager p = (PowerManager) activity.getSystemService(Context.POWER_SERVICE);
                if (p != null) {
                    sScreenOn = p.isInteractive();
                }
                recompute();
            }

            @Override
            public void onActivityStopped(@NonNull Activity activity) {
                if (sStartedActivities > 0) {
                    sStartedActivities--;
                }
                recompute();
            }

            @Override public void onActivityCreated(@NonNull Activity a, @Nullable Bundle b) { }
            @Override public void onActivityResumed(@NonNull Activity a) { }
            @Override public void onActivityPaused(@NonNull Activity a) { }
            @Override public void onActivitySaveInstanceState(@NonNull Activity a, @NonNull Bundle b) { }
            @Override public void onActivityDestroyed(@NonNull Activity a) { }
        });
        recompute();
    }

    public static void addListener(@NonNull Listener listener) {
        sListeners.addIfAbsent(listener);
    }

    public static void removeListener(@NonNull Listener listener) {
        sListeners.remove(listener);
    }

    public static boolean isUiActive() {
        return sUiActive;
    }

    /** Test/override helper so non-UI harnesses can exercise screen-off/background DSP gating. */
    public static void setUiActiveForTest(boolean active) {
        dispatch(active);
    }

    private static void recompute() {
        boolean next = (sStartedActivities > 0) && sScreenOn;
        dispatch(next);
    }

    private static void dispatch(boolean next) {
        if (next == sUiActive && sInstalled) return;
        sUiActive = next;
        MeeTuneEq.setEnvironmentActive(next);
        if (MeetubeNative.isAvailable()) {
            MeetubeNative.nativeBeatsSetGlobalActive(next);
        }
        for (Listener listener : sListeners) {
            listener.onUiActiveChanged(next);
        }
    }
}
