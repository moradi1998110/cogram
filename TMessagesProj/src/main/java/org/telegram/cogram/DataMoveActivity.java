package org.telegram.cogram;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import org.telegram.messenger.R;
import org.telegram.ui.LaunchActivity;

/**
 * Shown while the app's data is encrypted ({@link DataVault#move}), which takes a few seconds, once. It runs in the crash
 * report's process, as the app's own is stopped meanwhile. Whether that went well or not, the app opens after it.
 */
public class DataMoveActivity extends Activity {

    private static boolean running;
    private static DataMoveActivity shown;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        int padding = (int) (24 * getResources().getDisplayMetrics().density);
        TextView text = new TextView(this);
        text.setText(new ReportText(this).get(R.string.PhogramDataMoving));
        text.setTextSize(16);
        text.setGravity(Gravity.CENTER);
        text.setPadding(0, padding, 0, 0);
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setGravity(Gravity.CENTER);
        column.setPadding(padding, padding, padding, padding);
        column.addView(new ProgressBar(this));
        column.addView(text);
        setContentView(column);

        shown = this;
        if (!running) {
            running = true;
            Context context = getApplicationContext();
            new Thread(() -> {
                DataVault.move(context);
                runOnUiThread(DataMoveActivity::finishMove);
            }, "DataMove").start();
        }
    }

    private static void finishMove() {
        running = false;
        // Gone when the person left meanwhile; the app then opens the next time they want it.
        if (shown != null) {
            shown.startActivity(new Intent(shown, LaunchActivity.class));
            shown.finish();
        }
    }

    @Override
    protected void onDestroy() {
        if (shown == this) {
            shown = null;
        }
        super.onDestroy();
    }
}
