package com.newtube.mobile.ui.settings;

import android.content.Context;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import com.google.android.material.bottomsheet.BottomSheetBehavior;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.liskovsoft.smartyoutubetv2.tv.R;
import com.newtube.mobile.player.ParametricEq;
import com.newtube.mobile.ui.common.FocusRing;
import com.newtube.mobile.ui.common.Haptics;
import com.newtube.mobile.ui.common.MobileSheets;

/**
 * Studio 64-bit Parametric Equalizer bottom sheet backed natively by Rust DSP ({@link ParametricEq}).
 */
public final class EqualizerSheet {
    private EqualizerSheet() {
    }

    static void show(SettingsPageFragment page) {
        BottomSheetDialog sheet = create(page.requireContext());
        sheet.setOnDismissListener(dialog -> page.rebuild());
        page.showDialog(sheet);
        sheet.show();
    }

    /** Opens the Parametric Equalizer sheet from player settings or gear menu. */
    public static BottomSheetDialog create(Context context) {
        BottomSheetDialog sheet = Haptics.watch(new BottomSheetDialog(context));
        Context themed = sheet.getContext();
        View content = LayoutInflater.from(themed).inflate(R.layout.sheet_mobile_equalizer, null);
        ViewGroup container = content.findViewById(R.id.equalizer_panel_container);
        ParametricEqPanel panel = new ParametricEqPanel(themed, container, null);
        container.addView(panel.getRoot());
        content.findViewById(R.id.equalizer_reset).setOnClickListener(v -> {
            Haptics.tick(v);
            panel.resetToFlat();
        });
        sheet.setContentView(content);
        sheet.setOnShowListener(dialog -> MobileSheets.expandTo(sheet, 0.90f));
        sheet.getBehavior().setSkipCollapsed(true);
        sheet.getBehavior().setState(BottomSheetBehavior.STATE_EXPANDED);
        FocusRing.install(sheet.getWindow());
        FocusRing.focusFirstRow(sheet.getWindow());
        return sheet;
    }

    public static CharSequence summary(Context context) {
        return ParametricEq.summary(context);
    }
}
