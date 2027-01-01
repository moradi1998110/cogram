package org.telegram.cogram;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.SystemClock;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.R;
import org.telegram.messenger.video.VideoPlayerRewinder;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.SeekSpeedDrawable;
import org.telegram.ui.Components.VideoPlayer;

import java.util.Collections;

/**
 * What lies over a post's video, in the feed and on a whole screen: a tap pauses it and plays it on, holding it speeds
 * it up as in Telegram's gallery, and a thin line along its bottom edge tells what was played and what is downloaded,
 * and seeks. Over the line are how far the download is, on the reading side, and the page's buttons, if any, on the
 * other. While the video plays it keeps the screen on (see StayAwake).
 */
@SuppressLint("ViewConstructor")
final class PostVideoControls extends FrameLayout {

    /** How much of the bottom the line and what is over it take. */
    static final int BOTTOM_DP = 48;
    private static final int ROW_DP = 32;
    private static final int MARK_DP = 64;
    private static final int TICK_MS = 50;

    final MediaProgressView download;
    private final Track track;
    private final StayAwake awake = new StayAwake();
    private final Runnable onTap;
    private final GestureDetector gestures;
    // Made when a video is first held.
    private SeekSpeedDrawable speed;
    // Forward only: back again is what the line is for, and would need frames the download let go of.
    private final VideoPlayerRewinder rewinder = new VideoPlayerRewinder(null) {
        @Override
        public float getRewindSpeed() {
            return Math.max(1f, super.getRewindSpeed());
        }
    };
    private final Drawable playIcon;
    private final Paint ground = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint timePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    // Where the finger on the line is, as "0:42 / 3:05"; null while none is. Drawn, as a view's new text would lay the
    // whole feed out again at each move.
    private String time;
    private VideoPlayer player;
    private MessageObject video;
    // The whole file is here.
    private boolean whole;
    private boolean paused;

    PostVideoControls(Context context, View buttons, Runnable onTap, Runnable onRetry) {
        super(context);
        this.onTap = onTap;
        setWillNotDraw(false);
        // So that a tap is its own, not the list's.
        setClickable(true);
        setContentDescription(LocaleController.getString(R.string.AccActionPause));
        ground.setColor(0x66000000);
        playIcon = context.getResources().getDrawable(R.drawable.pip_play_large).mutate();
        boolean rtl = LocaleController.isRTL;
        track = new Track(context);
        addView(track, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, Track.ZONE_DP, Gravity.BOTTOM));
        if (buttons != null) {
            addView(buttons, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, ROW_DP,
                    Gravity.BOTTOM | (rtl ? Gravity.LEFT : Gravity.RIGHT), 10, 0, 10, BOTTOM_DP - ROW_DP));
        }
        download = new MediaProgressView(context, true, onRetry);
        addView(download, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                Gravity.BOTTOM | (rtl ? Gravity.RIGHT : Gravity.LEFT), 10, 0, 10, BOTTOM_DP - ROW_DP));
        timePaint.setColor(0xffffffff);
        timePaint.setTextSize(AndroidUtilities.dp(14));
        timePaint.setTypeface(AndroidUtilities.bold());
        timePaint.setTextAlign(Paint.Align.CENTER);
        gestures = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent event) {
                return true;
            }

            @Override
            public boolean onSingleTapUp(MotionEvent event) {
                return performClick();
            }

            @Override
            public void onLongPress(MotionEvent event) {
                if (player != null && player.isPlaying()) {
                    getParent().requestDisallowInterceptTouchEvent(true);
                    performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                    if (speed == null) {
                        speed = new SeekSpeedDrawable(PostVideoControls.this::invalidate, false, false);
                    }
                    rewinder.startRewind(player, true, event.getX(), 1f, speed);
                }
            }
        });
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
        rewinder.cancelRewind();
        track.letGo();
        player = null;
        video = null;
        setPaused(false);
        setKeepScreenOn(false);
    }

    /** A finger on it seeks or changes the speed, so its moves are not the page's. */
    boolean isHeld() {
        return track.touching || rewinder.rewinding;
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
            // Paused here, or by another app's sound.
            setPaused(!player.isPlaying());
            setKeepScreenOn(awake.isOn(player.isPlaying(), position, duration, SystemClock.elapsedRealtime()));
            postDelayed(this, TICK_MS);
        }
    };

    private void setPaused(boolean paused) {
        if (this.paused != paused) {
            this.paused = paused;
            setContentDescription(LocaleController.getString(paused ? R.string.AccActionPlay : R.string.AccActionPause));
            invalidate();
        }
    }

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

    @Override
    public boolean performClick() {
        super.performClick();
        onTap.run();
        return true;
    }

    @SuppressLint("ClickableViewAccessibility")
    @Override
    public boolean onTouchEvent(MotionEvent event) {
        gestures.onTouchEvent(event);
        if (rewinder.rewinding) {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_MOVE) {
                rewinder.setX(event.getX());
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                rewinder.cancelRewind();
            }
        }
        return true;
    }

    /** The marks of a paused video and of its speed, and the time over the line. */
    @Override
    protected void onDraw(Canvas canvas) {
        if (paused) {
            int x = getWidth() / 2;
            int y = getHeight() / 2;
            int half = AndroidUtilities.dp(MARK_DP) / 2;
            canvas.drawCircle(x, y, half, ground);
            int icon = half * 3 / 4;
            playIcon.setBounds(x - icon, y - icon, x + icon, y + icon);
            playIcon.draw(canvas);
        }
        if (speed != null && speed.isShown()) {
            speed.setBounds(0, getPaddingTop(), getWidth(), getHeight());
            speed.draw(canvas);
        }
        if (time != null) {
            float x = getWidth() / 2f;
            float y = getHeight() - getPaddingBottom() - AndroidUtilities.dp((BOTTOM_DP * 2 - ROW_DP) / 2f);
            float halfWidth = timePaint.measureText(time) / 2 + AndroidUtilities.dp(10);
            float halfHeight = AndroidUtilities.dp(14);
            canvas.drawRoundRect(x - halfWidth, y - halfHeight, x + halfWidth, y + halfHeight, halfHeight, halfHeight, ground);
            canvas.drawText(time, x, y - (timePaint.ascent() + timePaint.descent()) / 2, timePaint);
        }
    }

    /** The line: thin until touched, then thicker, with a thumb to drag and the time it is at over it. */
    private final class Track extends View {

        static final int ZONE_DP = 24;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int slop;
        private float downX;
        private float downY;
        private boolean touching;
        private boolean dragging;
        private float played;
        private float here;

        Track(Context context) {
            super(context);
            slop = ViewConfiguration.get(context).getScaledTouchSlop();
        }

        void show(float played, float here) {
            if (!touching && played != this.played || here != this.here) {
                this.played = touching ? this.played : played;
                this.here = here;
                invalidate();
            }
        }

        /** The finger on it, if any, no longer moves the video. */
        void letGo() {
            touching = false;
            time = null;
            PostVideoControls.this.invalidate();
            invalidate();
        }

        /** Where the finger is on the line. */
        private void moveTo(float x) {
            played = Math.max(0f, Math.min(1f, x / getWidth()));
            tellTime();
            invalidate();
        }

        private void tellTime() {
            long duration = duration();
            time = AndroidUtilities.formatShortDuration((int) (played * duration / 1000), (int) (duration / 1000));
            PostVideoControls.this.invalidate();
        }

        @Override
        protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
            if (changed && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                // The line reaches the sides, where a drag would otherwise be the phone's back gesture.
                setSystemGestureExclusionRects(Collections.singletonList(new Rect(0, 0, right - left, bottom - top)));
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float height = AndroidUtilities.dp(touching ? 4 : 2);
            float bottom = getHeight() - (touching ? AndroidUtilities.dp(6) : 0);
            paint.setColor(0x66000000);
            canvas.drawRect(0, bottom - height, getWidth(), bottom, paint);
            paint.setColor(0x66ffffff);
            canvas.drawRect(0, bottom - height, getWidth() * here, bottom, paint);
            paint.setColor(0xffffffff);
            float at = getWidth() * played;
            canvas.drawRect(0, bottom - height, at, bottom, paint);
            if (touching) {
                float radius = AndroidUtilities.dp(7);
                canvas.drawCircle(Math.max(radius, Math.min(getWidth() - radius, at)), bottom - height / 2f, radius, paint);
            }
        }

        @SuppressLint("ClickableViewAccessibility")
        @Override
        public boolean onTouchEvent(MotionEvent event) {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                if (player == null || duration() <= 0) {
                    return false;
                }
                downX = event.getX();
                downY = event.getY();
                dragging = false;
                touching = true;
                tellTime();
                getParent().requestDisallowInterceptTouchEvent(true);
                invalidate();
            } else if (touching && action == MotionEvent.ACTION_MOVE) {
                float movedX = Math.abs(event.getX() - downX);
                float movedY = Math.abs(event.getY() - downY);
                if (!dragging && movedY > slop && movedY > movedX) {
                    // Swiped up or down from here: the page scrolls, and the video goes on where it was.
                    letGo();
                    getParent().requestDisallowInterceptTouchEvent(false);
                } else if (dragging || movedX > slop) {
                    dragging = true;
                    moveTo(event.getX());
                }
            } else if (touching && action == MotionEvent.ACTION_UP) {
                moveTo(event.getX());
                player.seekTo((long) (played * duration()));
                letGo();
            } else if (action == MotionEvent.ACTION_CANCEL) {
                letGo();
            }
            return true;
        }
    }
}
