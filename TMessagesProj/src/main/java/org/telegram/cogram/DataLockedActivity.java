package org.telegram.cogram;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.telegram.messenger.R;
import org.telegram.ui.LaunchActivity;

/**
 * Shown instead of the app when the key of its data does not open ({@link DataKey}). Nothing is deleted unless the
 * person asks for it twice. It runs in the crash report's process, where neither Telegram nor the engine starts, so it
 * uses only Android's own views.
 */
public class DataLockedActivity extends Activity {

    /** Opens it when the app must not start, and says so. */
    public static boolean showIfLocked(Activity activity) {
        if (!DataKey.of(activity).isLocked()) {
            return false;
        }
        activity.startActivity(new Intent(activity, DataLockedActivity.class));
        return true;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        int padding = (int) (24 * getResources().getDisplayMetrics().density);
        column.setPadding(padding, padding, padding, padding);
        column.addView(createText(R.string.PhogramDataLockedTitle, 22));
        column.addView(createText(R.string.PhogramDataLockedText, 16));
        column.addView(createButton(R.string.PhogramDataLockedRetry, this::retry));
        column.addView(createButton(R.string.PhogramDataLockedErase, this::askToErase));

        ScrollView scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);
        scroll.setFillViewport(true);
        column.setGravity(Gravity.CENTER_VERTICAL);
        scroll.addView(column);
        setContentView(scroll);
    }

    private TextView createText(int text, int size) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, size);
        view.setTextAlignment(View.TEXT_ALIGNMENT_VIEW_START);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.bottomMargin = (int) (16 * getResources().getDisplayMetrics().density);
        view.setLayoutParams(params);
        return view;
    }

    private Button createButton(int text, Runnable action) {
        Button button = new Button(this);
        button.setText(text);
        button.setOnClickListener(view -> action.run());
        return button;
    }

    /** The app tries the key again as it opens, and comes back here if it still does not work. */
    private void retry() {
        startActivity(new Intent(this, LaunchActivity.class));
        finish();
    }

    private void askToErase() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.PhogramDataLockedErase)
                .setMessage(R.string.PhogramDataLockedEraseText)
                .setPositiveButton(R.string.PhogramDataLockedEraseConfirm, (dialog, which) -> erase())
                .setNegativeButton(R.string.Cancel, null)
                .show();
    }

    /** Android erases the app's files, settings and keystore keys together, and stops the app. */
    private void erase() {
        ActivityManager manager = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
        if (!manager.clearApplicationUserData()) {
            Toast.makeText(this, R.string.PhogramDataLockedEraseFailed, Toast.LENGTH_LONG).show();
        }
    }
}
