package org.telegram.cogram;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.text.TextPaint;
import android.view.View;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;

/**
 * Lies over a post's picture or video while it downloads: a ring with how much of it is here, in the middle until the
 * video plays and at the top from then on. One that failed says so, and is asked for again when tapped.
 */
final class MediaProgressView extends View {

    private static final int HEIGHT_DP = 30;
    private static final int RING_DP = 16;
    private static final int PADDING_DP = 8;

    private final Paint background = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint text = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final RectF bounds = new RectF();
    private long id;
    private boolean small;
    private boolean playing;
    private boolean failed;
    private float share;
    private String label = "";

    MediaProgressView(Context context, Runnable onRetry) {
        super(context);
        background.setColor(0x99000000);
        ring.setStyle(Paint.Style.STROKE);
        ring.setStrokeWidth(AndroidUtilities.dp(2));
        ring.setStrokeCap(Paint.Cap.ROUND);
        text.setColor(0xffffffff);
        text.setTextSize(AndroidUtilities.dp(13));
        setOnClickListener(v -> {
            PostMedia.retry(id);
            onRetry.run();
            update();
        });
        setVisibility(GONE);
    }

    /** Shows how a file is doing, by the id Telegram knows it by (0: none); small leaves out its size. */
    void set(long id, boolean small) {
        this.id = id;
        this.small = small;
        playing = false;
        update();
    }

    /** The video under it plays, or stopped. */
    void setPlaying(boolean playing) {
        this.playing = playing;
        invalidate();
    }

    /** Back in view: its download may have moved on, or ended, unseen. */
    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        update();
    }

    void update() {
        PostMedia.Progress progress = id == 0 ? null : PostMedia.progress(id);
        setVisibility(progress == null ? GONE : VISIBLE);
        if (progress == null) {
            return;
        }
        failed = progress.failed;
        // Taps go through to the post until there is something to try again.
        setClickable(failed);
        share = progress.size > 0 ? Math.min(1f, progress.here / (float) progress.size) : 0f;
        int percent = (int) (share * 100);
        String now;
        if (failed) {
            now = LocaleController.getString(small ? R.string.PhogramMediaRetry : R.string.PhogramMediaFailed);
        } else if (small) {
            now = percent + "%";
        } else if (progress.here <= 0) {
            now = LocaleController.getString(R.string.PhogramMediaWaiting);
        } else {
            now = LocaleController.formatString(R.string.PhogramMediaProgress, percent,
                    AndroidUtilities.formatFileSize(progress.here), AndroidUtilities.formatFileSize(progress.size));
        }
        if (!now.equals(label)) {
            label = now;
            setContentDescription(now);
            invalidate();
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float height = AndroidUtilities.dp(HEIGHT_DP);
        float size = AndroidUtilities.dp(RING_DP);
        float padding = AndroidUtilities.dp(PADDING_DP);
        float width = padding + size + padding + text.measureText(label) + padding;
        float left = (getWidth() - width) / 2f;
        float top = playing ? padding : (getHeight() - height) / 2f;
        bounds.set(left, top, left + width, top + height);
        canvas.drawRoundRect(bounds, height / 2f, height / 2f, background);
        boolean rtl = LocaleController.isRTL;
        float ringLeft = rtl ? left + width - padding - size : left + padding;
        float inset = ring.getStrokeWidth() / 2f;
        bounds.set(ringLeft + inset, top + (height - size) / 2f + inset, ringLeft + size - inset, top + (height + size) / 2f - inset);
        ring.setColor(failed ? 0xffff6b6b : 0x55ffffff);
        canvas.drawOval(bounds, ring);
        if (!failed && share > 0) {
            ring.setColor(0xffffffff);
            canvas.drawArc(bounds, -90, 360 * share, false, ring);
        }
        float baseline = top + (height - text.descent() - text.ascent()) / 2f;
        canvas.drawText(label, rtl ? left + padding : ringLeft + size + padding, baseline, text);
    }
}
