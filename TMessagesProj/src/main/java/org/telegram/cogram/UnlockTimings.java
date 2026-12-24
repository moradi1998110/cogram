package org.telegram.cogram;

import org.telegram.messenger.Utilities;

import java.util.Map;
import java.util.WeakHashMap;

/**
 * How media loads after the app opens again, for the app's report: a few lines in the lock's log ({@link LockLog}) with
 * counts and times only, never a name, a chat or a file. They tell apart a load that waits in Telegram's queue, one that
 * waits for the gateway's threads, one that waits for the backend's lock, and one that ended without its file.
 */
public final class UnlockTimings {

    public static final int DONE = 0;
    /** Told as done, without the file being there. */
    public static final int MISSING = 1;
    public static final int FAILED = 2;
    public static final int CANCELLED = 3;

    /** What of the backend is timed. */
    static final int LOOKUP = 0;
    static final int SYNC = 1;
    static final int HISTORY = 2;

    private static final int[] REPORT_SECONDS = {10, 30, 60, 120, 300};
    private static final UnlockTimings CURRENT = new UnlockTimings();

    /** How often something happened and how long it took, in milliseconds. */
    private static final class Times {
        private int count;
        private long total;
        private long most;

        void add(long millis) {
            count++;
            total += millis;
            most = Math.max(most, millis);
        }

        @Override
        public String toString() {
            return count == 0 ? "0" : count + " (average " + total / count + ", longest " + most + " ms)";
        }
    }

    // Loads not ended yet, with when they were asked for. Weak, so one Telegram drops without a word does not stay.
    private final Map<Object, Long> loading = new WeakHashMap<>();
    private int run;
    private boolean open;
    private boolean changed;
    private long started;
    private int[] ended;
    private Times loads;
    private int partsAsked;
    private int partsFetched;
    private int partsRefused;
    private Times partsWaited;
    private Times partsRead;
    private Times[] backend;

    UnlockTimings() {
        reset(0);
    }

    private void reset(long now) {
        started = now;
        changed = false;
        ended = new int[4];
        loads = new Times();
        partsAsked = partsFetched = partsRefused = 0;
        partsWaited = new Times();
        partsRead = new Times();
        backend = new Times[]{new Times(), new Times(), new Times()};
    }

    // ---- what the app tells ----

    /** The lock screen let the app in: counting starts anew, and the log hears of it a few times. */
    static void unlocked() {
        int run = CURRENT.open(now());
        for (int seconds : REPORT_SECONDS) {
            Utilities.globalQueue.postRunnable(() -> write(CURRENT.report(run, now())), seconds * 1000L);
        }
    }

    /** The app locks: what was counted since the last line is told, and no more until it opens. */
    static void locking() {
        write(CURRENT.close(now()));
    }

    /** Telegram's loader took on a file. */
    public static void loadAsked(Object load) {
        CURRENT.asked(load, now());
    }

    /** Telegram's loader is through with a file; only the first word on each counts. */
    public static void loadEnded(Object load, int how) {
        CURRENT.ended(load, how, now());
    }

    /** A part of a chat's file was asked of the gateway. */
    static void partAsked() {
        CURRENT.askedPart();
    }

    /** It was answered, or left to a download from the server (fetched), or refused. */
    static void partAnswered(long waited, long read, boolean fetched, boolean refused) {
        CURRENT.answeredPart(waited, read, fetched, refused);
    }

    static void took(int what, long millis) {
        CURRENT.add(what, millis);
    }

    private static long now() {
        return android.os.SystemClock.elapsedRealtime();
    }

    private static void write(String line) {
        if (line != null) {
            LockLog.event(line);
        }
    }

    // ---- counting ----

    synchronized int open(long now) {
        reset(now);
        open = true;
        return ++run;
    }

    synchronized String close(long now) {
        String line = report(run, now);
        open = false;
        return line;
    }

    synchronized void asked(Object load, long now) {
        loading.put(load, now);
        changed = true;
    }

    synchronized void ended(Object load, int how, long now) {
        Long asked = loading.remove(load);
        if (asked == null) {
            return;
        }
        ended[how]++;
        if (how == DONE) {
            loads.add(now - asked);
        }
        changed = true;
    }

    synchronized void askedPart() {
        partsAsked++;
    }

    synchronized void answeredPart(long waited, long read, boolean fetched, boolean refused) {
        partsWaited.add(waited);
        partsRead.add(read);
        partsFetched += fetched ? 1 : 0;
        partsRefused += refused ? 1 : 0;
    }

    synchronized void add(int what, long millis) {
        backend[what].add(millis);
    }

    /** The line to log, or null where the app locked since, or nothing loads and nothing changed since the last one. */
    synchronized String report(int asking, long now) {
        if (!open || asking != run || !changed && loading.isEmpty()) {
            return null;
        }
        changed = false;
        long oldest = 0;
        int earlier = 0;
        for (long asked : loading.values()) {
            oldest = Math.max(oldest, now - asked);
            earlier += asked < started ? 1 : 0;
        }
        return "media " + (now - started) / 1000 + " s after opening: loaded " + loads + ", without a file " + ended[MISSING]
                + ", failed " + ended[FAILED] + ", cancelled " + ended[CANCELLED] + ", still loading " + loading.size()
                + (loading.isEmpty() ? "" : " (for up to " + oldest + " ms, asked before opening " + earlier + ")")
                + "; chat parts asked " + partsAsked + ", waited " + partsWaited + ", read " + partsRead
                + ", left to a download " + partsFetched + ", refused " + partsRefused
                + "; lookups " + backend[LOOKUP] + ", syncs " + backend[SYNC] + ", histories " + backend[HISTORY];
    }
}
