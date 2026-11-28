package org.telegram.cogram;

import static org.telegram.messenger.AndroidUtilities.dp;
import static org.telegram.messenger.LocaleController.getString;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.telegram.messenger.Emoji;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.ScaleStateListAnimator;

/**
 * What a driver can report on the road, and the sheet they pick it from: Telegram's bottom sheet with the kinds as
 * large tiles, then the detail in Telegram's list. A report stays on this phone until the reports service exists.
 */
final class RoadReports {

    private RoadReports() {
    }

    static final int TRAFFIC = 0, ACCIDENT = 1, HAZARD = 2, CLOSURE = 3, CAMERA = 4;
    static final int COUNT = 5;

    private static final String[] EMOJI = { "🚗", "💥", "⚠️", "⛔", "📷" };
    private static final int[] NAMES = {
            R.string.PhogramReportTraffic, R.string.PhogramReportAccident, R.string.PhogramReportHazard,
            R.string.PhogramReportClosure, R.string.PhogramReportCamera };
    /** Each kind's details, none for a closed road. */
    private static final int[][] DETAILS = {
            { R.string.PhogramReportTrafficModerate, R.string.PhogramReportTrafficHeavy, R.string.PhogramReportTrafficStandstill },
            { R.string.PhogramReportAccidentMinor, R.string.PhogramReportAccidentMajor, R.string.PhogramReportAccidentOtherSide },
            { R.string.PhogramReportHazardObject, R.string.PhogramReportHazardPothole, R.string.PhogramReportHazardVehicle,
                    R.string.PhogramReportHazardRoadworks, R.string.PhogramReportHazardFlood, R.string.PhogramReportHazardFog },
            {},
            { R.string.PhogramNavWarnCamera, R.string.PhogramReportCameraRedLight },
    };

    interface Callback {
        /** The kind picked and its detail, -1 for a kind without details. */
        void onReport(int type, int detail);
    }

    static String emoji(int type) {
        return EMOJI[type];
    }

    static String name(int type, int detail) {
        return getString(detail >= 0 ? DETAILS[type][detail] : NAMES[type]);
    }

    /** The kinds, three to a row; a kind with details then opens their list. */
    static void pick(BaseFragment fragment, Callback callback) {
        final Context context = fragment.getParentActivity();
        if (context == null) return;
        final BottomSheet sheet = new BottomSheet(context, false);
        sheet.setTitle(getString(R.string.PhogramReportTitle), true);
        final LinearLayout grid = new LinearLayout(context);
        grid.setOrientation(LinearLayout.VERTICAL);
        grid.setPadding(dp(12), dp(4), dp(12), dp(16));
        LinearLayout row = null;
        for (int type = 0; type < COUNT; type++) {
            if (type % 3 == 0) {
                row = new LinearLayout(context);
                grid.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, type > 0 ? 8 : 0, 0, 0));
            }
            final int picked = type;
            final View tile = tile(context, type);
            tile.setOnClickListener(v -> {
                sheet.dismiss();
                if (DETAILS[picked].length == 0) {
                    callback.onReport(picked, -1);
                } else {
                    pickDetail(fragment, picked, callback);
                }
            });
            row.addView(tile, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 4, 0, 4, 0));
        }
        // The last row keeps the tiles' width.
        for (int i = COUNT % 3; i > 0 && i < 3; i++) {
            row.addView(new View(context), LayoutHelper.createLinear(0, 0, 1f, 4, 0, 4, 0));
        }
        sheet.setCustomView(grid);
        fragment.showDialog(sheet);
    }

    private static void pickDetail(BaseFragment fragment, int type, Callback callback) {
        final CharSequence[] items = new CharSequence[DETAILS[type].length];
        for (int i = 0; i < items.length; i++) {
            items[i] = getString(DETAILS[type][i]);
        }
        final BottomSheet.Builder builder = new BottomSheet.Builder(fragment.getParentActivity());
        builder.setTitle(name(type, -1), true);
        builder.setItems(items, (dialog, which) -> callback.onReport(type, which));
        fragment.showDialog(builder.create());
    }

    private static View tile(Context context, int type) {
        final LinearLayout tile = new LinearLayout(context);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setGravity(Gravity.CENTER_HORIZONTAL);
        tile.setPadding(0, dp(14), 0, dp(12));
        final GradientDrawable background = new GradientDrawable();
        background.setCornerRadius(dp(14));
        background.setColor(Theme.getColor(Theme.key_windowBackgroundGray));
        tile.setBackground(background);
        final TextView icon = new TextView(context);
        icon.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 32);
        icon.setText(Emoji.replaceEmoji(EMOJI[type], icon.getPaint().getFontMetricsInt(), false));
        tile.addView(icon, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL));
        final TextView label = new TextView(context);
        label.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        label.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        label.setGravity(Gravity.CENTER);
        label.setSingleLine(true);
        label.setText(getString(NAMES[type]));
        tile.addView(label, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 4, 6, 4, 0));
        ScaleStateListAnimator.apply(tile, 0.04f, 1.2f);
        return tile;
    }
}
