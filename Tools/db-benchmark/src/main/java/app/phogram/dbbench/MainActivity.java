package app.phogram.dbbench;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** A button that measures and one that copies the report. */
public final class MainActivity extends Activity {

    private static final String TAG = "dbbench";
    private static final String EXTRA_MESSAGES = "messages";
    private static final int DEFAULT_MESSAGES = 50_000;
    private static final int MAX_MESSAGES = 200_000;

    static {
        System.loadLibrary("sqlcipher");
    }

    /** Touched on the main thread only. */
    private final StringBuilder report = new StringBuilder();
    private TextView output;
    private Button start;
    private Button copy;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(createView());
        // The emulator run starts the measurement itself: am start ... --ei messages 20000
        int messages = getIntent().getIntExtra(EXTRA_MESSAGES, 0);
        if (state == null && messages > 0) measure(Math.min(messages, MAX_MESSAGES));
    }

    private View createView() {
        TextView intro = new TextView(this);
        intro.setText("يقيس سرعة قاعدة البيانات المشفرة على هذا الهاتف ببيانات وهمية، ولا يقرأ شيئًا من فوكرام ولا يرسل شيئًا.\n"
                + "أغلق التطبيقات الأخرى، وأبقِ هذه الشاشة مفتوحة حتى يظهر السطر RESULT، ثم انسخ النتيجة وأرسلها.");
        start = new Button(this);
        start.setText("ابدأ القياس");
        start.setOnClickListener(v -> measure(DEFAULT_MESSAGES));
        copy = new Button(this);
        copy.setText("انسخ النتيجة");
        copy.setEnabled(false);
        copy.setOnClickListener(v -> getSystemService(ClipboardManager.class)
                .setPrimaryClip(ClipData.newPlainText(TAG, report.toString())));
        output = new TextView(this);
        output.setTextDirection(View.TEXT_DIRECTION_LTR);
        output.setTextAlignment(View.TEXT_ALIGNMENT_TEXT_START);
        output.setTextSize(12);
        output.setTextIsSelectable(true);

        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        int padding = Math.round(16 * getResources().getDisplayMetrics().density);
        column.setPadding(padding, padding, padding, padding);
        column.addView(intro);
        column.addView(start);
        column.addView(copy);
        column.addView(output);
        ScrollView scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);
        scroll.addView(column);
        return scroll;
    }

    private void measure(int messages) {
        start.setEnabled(false);
        copy.setEnabled(false);
        report.setLength(0);
        output.setText("جارٍ القياس…");
        new Thread(() -> {
            String result;
            try {
                result = new Benchmark(getApplicationContext(), messages, this::add).run() ? "RESULT PASS" : "RESULT FAIL";
            } catch (Exception e) {
                Log.e(TAG, "the measurement stopped", e);
                result = "RESULT FAIL " + e;
            }
            add(result);
            runOnUiThread(() -> {
                start.setEnabled(true);
                copy.setEnabled(true);
            });
        }, TAG).start();
    }

    private void add(String line) {
        Log.i(TAG, line);
        runOnUiThread(() -> {
            report.append(line).append('\n');
            output.setText(report);
        });
    }
}
