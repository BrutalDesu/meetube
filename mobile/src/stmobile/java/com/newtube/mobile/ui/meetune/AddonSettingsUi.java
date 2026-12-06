package com.newtube.mobile.ui.meetune;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.text.InputType;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.liskovsoft.smartyoutubetv2.tv.R;
import com.newtube.mobile.addons.AddonManifest;
import com.newtube.mobile.addons.AddonRegistry;
import com.newtube.mobile.addons.MusicAddonProvider;

import java.util.ArrayList;
import java.util.List;

/**
 * UI dialogs and settings rows inside MeeTune Settings -> Add-ons for installing, configuring,
 * reordering, and testing external modular Hi-Res music addons.
 */
final class AddonSettingsUi {
    private AddonSettingsUi() {
    }

    static void render(MeeTuneSettings settings, Activity activity) {
        AddonRegistry registry = AddonRegistry.instance(activity);
        List<AddonManifest> installed = registry.listAll();

        settings.header(R.string.meetune_addons_hires_header);

        if (!installed.isEmpty()) {
            LinearLayout listCard = settings.card();
            for (int i = 0; i < installed.size(); i++) {
                final int idx = i;
                AddonManifest m = installed.get(idx);
                if (idx > 0) {
                    listCard.addView(settings.divider());
                }
                String state = activity.getString(m.enabled
                        ? R.string.meetune_addon_status_enabled
                        : R.string.meetune_addon_status_disabled);
                String proto = AddonManifest.TYPE_REST_JSON.equals(m.type) ? "REST/JSON" : "OpenSubsonic";
                String summary = state + " \u2022 " + proto + " \u2022 " + m.baseUrl;
                settings.row(listCard, R.drawable.ic_meetune_addon, m.name, summary, m.enabled, false, v -> {
                    registry.setEnabled(m.id, !m.enabled);
                    settings.rebuild();
                }).setOnLongClickListener(v -> {
                    showManageDialog(settings, activity, registry, m, idx, installed.size());
                    return true;
                });
                // Also expose a dedicated configure/test/priority row below if chevron needed,
                // or tap title vs switch? Notice in MeeTuneSettings, tapping row toggles switch;
                // add a compact secondary configure row only? Even cleaner: add manage row via chevron on separate tap?
                // Wait: row() puts switch at end; let's add a lightweight second row or override click to manage!
            }
            listCard.addView(settings.divider());
            settings.tip(listCard, R.drawable.ic_menu_edit,
                    activity.getString(R.string.meetune_addon_manage_all),
                    activity.getString(R.string.meetune_addon_manage_all_summary),
                    null, true, v -> showManagePicker(settings, activity, registry, installed));
        }

        LinearLayout installCard = settings.card();
        settings.tip(installCard, R.drawable.ic_meetune_addon,
                activity.getString(R.string.meetune_addon_add_subsonic),
                activity.getString(R.string.meetune_addon_add_subsonic_summary),
                null, true, v -> showSubsonicDialog(settings, activity, registry, null));
        installCard.addView(settings.divider());
        settings.tip(installCard, R.drawable.ic_meetune_addon,
                activity.getString(R.string.meetune_addon_add_rest),
                activity.getString(R.string.meetune_addon_add_rest_summary),
                null, true, v -> showRestJsonDialog(settings, activity, registry));
        installCard.addView(settings.divider());
        settings.tip(installCard, R.drawable.ic_mobile_tune,
                activity.getString(R.string.meetune_addon_install_url),
                activity.getString(R.string.meetune_addon_install_url_summary),
                null, true, v -> showInstallUrlDialog(settings, activity, registry));
        installCard.addView(settings.divider());
        settings.tip(installCard, R.drawable.ic_menu_edit,
                activity.getString(R.string.meetune_addon_install_json),
                activity.getString(R.string.meetune_addon_install_json_summary),
                null, true, v -> showInstallJsonDialog(settings, activity, registry));
        settings.note(R.string.meetune_addons_hires_note);

        LinearLayout cacheCard = settings.card();
        int cachedCount = com.newtube.mobile.addons.AddonOfflineCache.cachedCount(activity);
        double cachedMb = com.newtube.mobile.addons.AddonOfflineCache.totalBytes(activity) / (1024.0 * 1024.0);
        String cacheSummary = cachedCount == 0
                ? activity.getString(R.string.meetune_addon_offline_cache_empty)
                : activity.getString(R.string.meetune_addon_offline_cache_summary, cachedCount, cachedMb);
        settings.row(cacheCard, R.drawable.ic_meetune_download,
                activity.getString(R.string.meetune_addon_offline_cache),
                cacheSummary, null, cachedCount > 0, v -> showOfflineCacheDialog(settings, activity));
    }

    private static void showOfflineCacheDialog(MeeTuneSettings settings, Activity activity) {
        List<com.newtube.mobile.addons.AddonModels.AddonTrack> tracks =
                com.newtube.mobile.addons.AddonOfflineCache.listCachedTracks(activity);
        if (tracks.isEmpty()) {
            Toast.makeText(activity, R.string.meetune_addon_offline_cache_empty, Toast.LENGTH_SHORT).show();
            return;
        }
        CharSequence[] items = new CharSequence[tracks.size()];
        for (int i = 0; i < tracks.size(); i++) {
            com.newtube.mobile.addons.AddonModels.AddonTrack t = tracks.get(i);
            items[i] = t.title + " — " + t.artist + " (" + t.effectiveQualityLabel() + ")";
        }
        new MaterialAlertDialogBuilder(activity, R.style.MobileAlertDialog)
                .setTitle(R.string.meetune_addon_offline_cache)
                .setItems(items, (d, which) -> {
                    com.newtube.mobile.addons.AddonModels.AddonTrack picked = tracks.get(which);
                    com.newtube.mobile.addons.AddonOfflineCache.removeCachedTrack(activity, picked.addonUri());
                    settings.rebuild();
                })
                .setPositiveButton(R.string.meetune_addon_offline_clear_all, (d, w) -> {
                    com.newtube.mobile.addons.AddonOfflineCache.clearAll(activity);
                    settings.rebuild();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private static void showManagePicker(
            MeeTuneSettings settings,
            Activity activity,
            AddonRegistry registry,
            List<AddonManifest> installed) {
        if (installed.size() == 1) {
            showManageDialog(settings, activity, registry, installed.get(0), 0, 1);
            return;
        }
        String[] names = new String[installed.size()];
        for (int i = 0; i < installed.size(); i++) {
            names[i] = (i + 1) + ". " + installed.get(i).name;
        }
        new MaterialAlertDialogBuilder(activity, R.style.MobileAlertDialog)
                .setTitle(R.string.meetune_addon_manage_all)
                .setItems(names, (d, which) ->
                        showManageDialog(settings, activity, registry, installed.get(which), which, installed.size()))
                .show();
    }

    private static void showManageDialog(
            MeeTuneSettings settings,
            Activity activity,
            AddonRegistry registry,
            AddonManifest m,
            int index,
            int count) {
        List<String> labels = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();

        labels.add(activity.getString(R.string.meetune_addon_test_connection));
        actions.add(() -> testConnection(activity, registry, m));

        labels.add(activity.getString(R.string.meetune_addon_edit));
        actions.add(() -> showEditDialog(settings, activity, registry, m));

        labels.add(activity.getString(R.string.meetune_addon_view_json));
        actions.add(() -> showJsonPreviewDialog(activity, m));

        if (index > 0) {
            labels.add(activity.getString(R.string.meetune_addon_move_up));
            actions.add(() -> {
                registry.moveUp(m.id);
                settings.rebuild();
            });
        }
        if (index + 1 < count) {
            labels.add(activity.getString(R.string.meetune_addon_move_down));
            actions.add(() -> {
                registry.moveDown(m.id);
                settings.rebuild();
            });
        }
        labels.add(activity.getString(R.string.meetune_addon_remove));
        actions.add(() -> {
            registry.remove(m.id);
            settings.rebuild();
        });

        new MaterialAlertDialogBuilder(activity, R.style.MobileAlertDialog)
                .setTitle(m.name)
                .setItems(labels.toArray(new String[0]), (d, which) -> actions.get(which).run())
                .show();
    }

    private static void testConnection(Activity activity, AddonRegistry registry, AddonManifest m) {
        MusicAddonProvider provider = registry.createProvider(m);
        MeeTune.run(activity, () -> {
            long start = System.currentTimeMillis();
            boolean ok = provider.testConnection();
            long elapsed = Math.max(1L, System.currentTimeMillis() - start);
            return ok ? elapsed : -1L;
        }, (elapsed, error) -> {
            if (error == null && elapsed != null && elapsed > 0) {
                Toast.makeText(activity, activity.getString(R.string.meetune_addon_test_ok, m.name, elapsed.intValue()),
                        Toast.LENGTH_SHORT).show();
            } else {
                String msg = error != null && error.getMessage() != null ? error.getMessage() : "HTTP error";
                Toast.makeText(activity, activity.getString(R.string.meetune_addon_test_failed, m.name, msg),
                        Toast.LENGTH_LONG).show();
            }
        });
    }

    private static void showEditDialog(
            MeeTuneSettings settings,
            Activity activity,
            AddonRegistry registry,
            AddonManifest m) {
        if (AddonManifest.TYPE_OPENSUBSONIC.equals(m.type)) {
            showSubsonicDialog(settings, activity, registry, m);
            return;
        }
        LinearLayout form = formContainer(activity);
        EditText nameInput = addField(activity, form, "Source name", m.name, false);
        EditText urlInput = addField(activity, form, "Base URL (e.g. https://hires.example.com)", m.baseUrl, false);
        EditText tokenInput = addField(activity, form, "Bearer Token / API Key", m.secret, true);
        new MaterialAlertDialogBuilder(activity, R.style.MobileAlertDialog)
                .setTitle(R.string.meetune_addon_edit)
                .setView(wrapScroll(form))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (d, w) -> {
                    String name = nameInput.getText().toString().trim();
                    String url = urlInput.getText().toString().trim();
                    if (!name.isEmpty() && !url.isEmpty()) {
                        registry.installOrUpdate(m.withConfig(name, url, m.username,
                                tokenInput.getText().toString(), false));
                        settings.rebuild();
                    }
                })
                .show();
    }

    private static void showSubsonicDialog(
            MeeTuneSettings settings,
            Activity activity,
            AddonRegistry registry,
            AddonManifest existing) {
        LinearLayout form = formContainer(activity);
        EditText nameInput = addField(activity, form, "Server name (e.g. Home Navidrome)",
                existing != null ? existing.name : "", false);
        EditText urlInput = addField(activity, form, "Server URL (https:// or http://)",
                existing != null ? existing.baseUrl : "https://", false);
        EditText userInput = addField(activity, form, "Username",
                existing != null ? existing.username : "", false);
        EditText passInput = addField(activity, form, "Password / Subsonic API key",
                existing != null ? existing.secret : "", true);
        CheckBox legacyBox = new CheckBox(activity);
        legacyBox.setText("Legacy plaintext hex auth (old Subsonic servers)");
        legacyBox.setChecked(existing != null && existing.legacyAuth);
        form.addView(legacyBox);

        new MaterialAlertDialogBuilder(activity, R.style.MobileAlertDialog)
                .setTitle(existing != null ? R.string.meetune_addon_edit : R.string.meetune_addon_add_subsonic)
                .setView(wrapScroll(form))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (d, w) -> {
                    String name = nameInput.getText().toString().trim();
                    String url = urlInput.getText().toString().trim();
                    String user = userInput.getText().toString().trim();
                    String pass = passInput.getText().toString();
                    if (name.isEmpty() || url.isEmpty()) return;
                    AddonManifest next = existing != null
                            ? existing.withConfig(name, url, user, pass, legacyBox.isChecked())
                            : AddonManifest.openSubsonicTemplate(name, url, user, pass);
                    if (existing == null && legacyBox.isChecked()) {
                        next = next.withConfig(name, url, user, pass, true);
                    }
                    registry.installOrUpdate(next);
                    settings.rebuild();
                    Toast.makeText(activity, activity.getString(R.string.meetune_addon_installed, next.name),
                            Toast.LENGTH_SHORT).show();
                })
                .show();
    }

    private static void showRestJsonDialog(
            MeeTuneSettings settings,
            Activity activity,
            AddonRegistry registry) {
        LinearLayout form = formContainer(activity);
        EditText nameInput = addField(activity, form, "Source name (e.g. Community Lossless)", "", false);
        EditText urlInput = addField(activity, form, "Base URL (e.g. https://api.example.com)", "https://", false);
        EditText tokenInput = addField(activity, form, "Bearer token / API key (optional)", "", true);

        new MaterialAlertDialogBuilder(activity, R.style.MobileAlertDialog)
                .setTitle(R.string.meetune_addon_add_rest)
                .setView(wrapScroll(form))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (d, w) -> {
                    String name = nameInput.getText().toString().trim();
                    String url = urlInput.getText().toString().trim();
                    if (name.isEmpty() || url.isEmpty()) return;
                    AddonManifest next = AddonManifest.restJsonTemplate(name, url, tokenInput.getText().toString());
                    registry.installOrUpdate(next);
                    settings.rebuild();
                    Toast.makeText(activity, activity.getString(R.string.meetune_addon_installed, next.name),
                            Toast.LENGTH_SHORT).show();
                })
                .show();
    }

    private static void showInstallUrlDialog(
            MeeTuneSettings settings,
            Activity activity,
            AddonRegistry registry) {
        LinearLayout form = formContainer(activity);
        EditText urlInput = addField(activity, form, "https://example.com/tunedac-addon.json", "https://", false);
        new MaterialAlertDialogBuilder(activity, R.style.MobileAlertDialog)
                .setTitle(R.string.meetune_addon_install_url)
                .setView(wrapScroll(form))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (d, w) -> {
                    String url = urlInput.getText().toString().trim();
                    if (url.isEmpty()) return;
                    MeeTune.run(activity, () -> registry.fetchAndInstallFromUrl(url), (manifest, error) -> {
                        if (manifest != null) {
                            settings.rebuild();
                            Toast.makeText(activity, activity.getString(R.string.meetune_addon_installed, manifest.name),
                                    Toast.LENGTH_SHORT).show();
                        } else {
                            String msg = error != null && error.getMessage() != null ? error.getMessage() : "Error";
                            Toast.makeText(activity, activity.getString(R.string.meetune_addon_install_failed, msg),
                                    Toast.LENGTH_LONG).show();
                        }
                    });
                })
                .show();
    }

    private static void showInstallJsonDialog(
            MeeTuneSettings settings,
            Activity activity,
            AddonRegistry registry) {
        EditText input = new EditText(activity);
        input.setMinLines(6);
        input.setMaxLines(14);
        input.setHint("{\"name\":\"Home FLAC\",\"type\":\"opensubsonic\",\"baseUrl\":\"https://...\",\"username\":\"...\",\"secret\":\"...\"}");
        ClipboardManager cm = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null && cm.hasPrimaryClip() && cm.getPrimaryClip() != null && cm.getPrimaryClip().getItemCount() > 0) {
            CharSequence clip = cm.getPrimaryClip().getItemAt(0).coerceToText(activity);
            if (clip != null && clip.toString().trim().startsWith("{")) {
                input.setText(clip);
            }
        }
        LinearLayout form = formContainer(activity);
        form.addView(input, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        new MaterialAlertDialogBuilder(activity, R.style.MobileAlertDialog)
                .setTitle(R.string.meetune_addon_install_json)
                .setView(wrapScroll(form))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (d, w) -> {
                    try {
                        AddonManifest manifest = registry.installFromJson(input.getText().toString().trim());
                        settings.rebuild();
                        Toast.makeText(activity, activity.getString(R.string.meetune_addon_installed, manifest.name),
                                Toast.LENGTH_SHORT).show();
                    } catch (Exception e) {
                        String msg = e.getMessage() != null ? e.getMessage() : "Invalid JSON";
                        Toast.makeText(activity, activity.getString(R.string.meetune_addon_install_failed, msg),
                                Toast.LENGTH_LONG).show();
                    }
                })
                .show();
    }

    private static void showJsonPreviewDialog(Activity activity, AddonManifest m) {
        String formatted;
        try {
            formatted = m.toJson().toString(2);
        } catch (Exception e) {
            formatted = "{}";
        }
        String text = formatted;
        TextView body = new TextView(activity);
        body.setText(text);
        body.setTextIsSelectable(true);
        body.setTypeface(android.graphics.Typeface.MONOSPACE);
        body.setTextSize(12f);
        LinearLayout wrap = formContainer(activity);
        wrap.addView(body);
        new MaterialAlertDialogBuilder(activity, R.style.MobileAlertDialog)
                .setTitle(m.name)
                .setView(wrapScroll(wrap))
                .setNeutralButton(android.R.string.copy, (d, w) -> {
                    ClipboardManager cm = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) cm.setPrimaryClip(ClipData.newPlainText(m.name, text));
                })
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }

    private static LinearLayout formContainer(Context context) {
        int pad = Math.round(20 * context.getResources().getDisplayMetrics().density);
        LinearLayout form = new LinearLayout(context);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(pad, pad / 2, pad, 0);
        return form;
    }

    private static ScrollView wrapScroll(LinearLayout form) {
        ScrollView sv = new ScrollView(form.getContext());
        sv.addView(form);
        return sv;
    }

    private static EditText addField(
            Context context,
            LinearLayout parent,
            String hint,
            String initial,
            boolean password) {
        EditText input = new EditText(context);
        input.setHint(hint);
        input.setText(initial);
        if (password) {
            input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = Math.round(8 * context.getResources().getDisplayMetrics().density);
        parent.addView(input, lp);
        return input;
    }
}
