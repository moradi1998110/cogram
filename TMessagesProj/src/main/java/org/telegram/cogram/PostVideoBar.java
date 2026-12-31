package org.telegram.cogram;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.LinearLayout;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.VideoPlayer;
import org.telegram.ui.Components.VideoPlayerSeekBar;

/**
 * The row along the bottom of a post's video, in the feed and on a whole screen: Telegram's seek bar with what was
 * played and what is downloaded, how far the download is on the reading side, and a button of the page's, if any, on
 * the other. While the video plays it keeps the screen on (see StayAwake).
 */
@SuppressLint("ViewConstructor")
final class PostVideoBar extends LinearLayout {

    static final int HEIGHT_DP = 32;
    private static final int GAP_DP = 6;
    private static final int TICK_MS = 200;

    final MediaProgressView download;
    private final Track track;
    private final StayAwake awake = new StayAwake();
    private VideoPlayer player;
    private MessageObject video;
    // The whole file is here.
    private boolean whole;

    PostVideoBar(Context context, View button, Runnable onRetry) {
        super(context);
        setGravity(Gravity.CENTER_VERTICAL);
        track = new Track(context);
        download = new MediaProgressView(context, true, onRetry);
        boolean rtl = LocaleController.isRTL;
        if (button != null) {
            addView(button, LayoutHelper.createLinear(HEIGHT_DP, HEIGHT_DP, 0, 0, rtl ? GAP_DP : 0, 0));
        }
        addView(track, rtl ? -1 : 0, LayoutHelper.createLinear(0, HEIGHT_DP, 1f, 0, 0, rtl || button == null ? 0 : GAP_DP, 0));
        addView(download, rtl ? -1 : 0, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                rtl ? GAP_DP : 0, 0, rtl ? 0 : GAP_DP, 0));
    }

    /** Shows another video, by the id Telegram knows its file by, from its start. */
    void set(long id) {
        download.set(id, false);
        if (player == null) {
            track.show(0, 0);
        }
    }

    /** This player plays the video from now until {@link #stop}; whole: its file is here already. */
    void play(VideoPlayer player, MessageObject video, boolean whole) {
        this.player = player;
        this.video = video;
        this.whole = whole;
        touched();
        removeCallbacks(tick);
        tick.run();
    }

    void stop() {
        removeCallbacks(tick);
        track.letGo();
        player = null;
        video = null;
        setKeepScreenOn(false);
    }

    /** The page was touched: somebody watches. */
    void touched() {
        awake.touched(SystemClock.elapsedRealtime());
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (player == null) {
                return;
            }
            long position = player.getCurrentPosition();
            long duration = duration();
            track.show(duration > 0 ? Math.min(1f, position / (float) duration) : 0f, here());
            setKeepScreenOn(awake.isOn(player.isPlaying(), position, duration, SystemClock.elapsedRealtime()));
            postDelayed(this, TICK_MS);
        }
    };

    /** How long the video is in milliseconds, as its post says until the player knows. */
    private long duration() {
        long duration = player.getDuration();
        return duration > 0 ? duration : (long) (video.getDuration() * 1000);
    }

    /** How much of the file is here, 0 to 1. */
    private float here() {
        if (!whole) {
            long id = PostMedia.idOf(video);
            PostMedia.Progress progress = PostMedia.progress(id);
            if (progress != null) {
                return progress.share();
            }
            whole = PostMedia.isHere(getContext(), id, 1f);
        }
        return whole ? 1f : 0f;
    }

    /** Telegram's seek bar on a dark ground, so it reads over any video. */
    private final class Track extends View implements VideoPlayerSeekBar.SeekBarDelegate {

        private static final int INSET_DP = 4;
        // The seek bar's own thumb, which its progress leaves room for.
        private static final int THUMB_DP = 24;
        private final VideoPlayerSeekBar bar = new VideoPlayerSeekBar(this);
        private final Paint ground = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int slop;
        private float downX;
        private float downY;
        private boolean dragging;
        private float played;

        Track(Context context) {
            super(context);
            slop = ViewConfiguration.get(context).getScaledTouchSlop();
            ground.setColor(0x66000000);
            bar.setColors(0x40ffffff, 0x80ffffff, 0xffffffff, 0xffffffff, 0xffffffff, 0xffffffff);
            bar.setDelegate(this);
        }

        void show(float played, float here) {
            this.played = played;
            bar.setBufferedProgress(here);
            if (!bar.isDragging()) {
                bar.setProgress(played);
            }
            invalidate();
        }

        /** The finger on it, if any, no longer moves the video. */
        void letGo() {
            bar.onTouch(MotionEvent.ACTION_CANCEL, 0, 0);
        }

        private int barWidth() {
            return getWidth() - 2 * AndroidUtilities.dp(INSET_DP);
        }

        /** Too narrow, beside a long word on the download, to show or to seek on. */
        private boolean hasRoom() {
            return barWidth() >= 2 * AndroidUtilities.dp(THUMB_DP);
        }

        @Override
        protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
            bar.setSize(barWidth(), height);
            // Its thumb is where the width it had put it.
            bar.setProgress(played);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (!hasRoom()) {
                return;
            }
            float radius = getHeight() / 2f;
            canvas.drawRoundRect(0, 0, getWidth(), getHeight(), radius, radius, ground);
            canvas.save();
            canvas.translate(AndroidUtilities.dp(INSET_DP), 0);
            bar.draw(canvas, this);
            canvas.restore();
        }

        @SuppressLint("ClickableViewAccessibility")
        @Override
        public boolean onTouchEvent(MotionEvent event) {
            int action = event.getActionMasked();
            // The bar takes a touch on its last half thumb for one far off, so none goes past that thumb's middle.
            int thumb = AndroidUtilities.dp(THUMB_DP);
            float x = Math.min(event.getX() - AndroidUtilities.dp(INSET_DP), barWidth() - thumb + thumb / 2);
            if (action == MotionEvent.ACTION_DOWN) {
                if (player == null || duration() <= 0 || !hasRoom() || !bar.onTouch(action, x, event.getY())) {
                    return false;
                }
                downX = event.getX();
                downY = event.getY();
                dragging = false;
                getParent().requestDisallowInterceptTouchEvent(true);
            } else if (bar.isDragging()) {
                float movedX = Math.abs(event.getX() - downX);
                float movedY = Math.abs(event.getY() - downY);
                if (action == MotionEvent.ACTION_MOVE && !dragging && movedY > slop && movedY > movedX) {
                    // Swiped up or down from here: the page scrolls, and the video goes on where it was.
                    letGo();
                    getParent().requestDisallowInterceptTouchEvent(false);
                } else {
                    dragging |= movedX > slop;
                    bar.onTouch(action, x, event.getY());
                }
            }
            invalidate();
            return true;
        }

        @Override
        public void onSeekBarDrag(float progress) {
            if (player != null) {
                player.seekTo((long) (progress * duration()));
            }
        }
    }
}
