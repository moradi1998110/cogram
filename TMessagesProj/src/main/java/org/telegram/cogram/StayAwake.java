package org.telegram.cogram;

/**
 * Whether the screen stays on for a video that plays over and over: until it played to its end once with nobody
 * touching the page, so that a phone left on a post still turns off and locks. A video that never gets there, its
 * download being slow, holds the screen for a while only.
 */
final class StayAwake {

    /** How much longer than the video itself the screen waits for it, untouched. */
    static final long PATIENCE_MS = 5 * 60 * 1000;

    private long since;
    private long last;
    private boolean ended;

    /** The video starts, or the page was touched. */
    void touched(long now) {
        since = now;
        last = 0;
        ended = false;
    }

    /** Asked again and again while the video is on, with where it is and how long it is in milliseconds. */
    boolean isOn(boolean playing, long position, long duration, long now) {
        // Back near its start: it went round.
        if (duration > 0 && last - position > duration / 2) {
            ended = true;
        }
        last = position;
        return playing && !ended && now - since < Math.max(0, duration) + PATIENCE_MS;
    }
}
