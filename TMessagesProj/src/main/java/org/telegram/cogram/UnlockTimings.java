package org.telegram.cogram;

import android.os.Debug;

import org.telegram.messenger.MessageObject;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
    /** How many loads a run takes who asked for, since finding it out costs a stack. */
    private static final int ORIGINS = 40;
    private static final int ORIGIN_FRAMES = 4;
    private static final int TOP = 4;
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
    // What each load is (its kind and who asked, as class and method names) and a number standing for its file.
    private final Map<Object, String> kinds = new WeakHashMap<>();
    private final Map<Object, String> origins = new WeakHashMap<>();
    private final Map<Object, Integer> files = new WeakHashMap<>();
    private Map<String, Integer> failedKinds;
    private Map<String, Integer> failedOrigins;
    private Set<Integer> failedFiles;
    private int originsTaken;
    private long allocatedAt;
    private long allocatedSince;
    private long gcsSince;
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
        failedKinds = new HashMap<>();
        failedOrigins = new HashMap<>();
        failedFiles = new HashSet<>();
        originsTaken = 0;
        allocatedAt = now;
        allocatedSince = runtimeStat("art.gc.bytes-allocated");
        gcsSince = runtimeStat("art.gc.gc-count");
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

    /** Telegram's loader took on a file: what it is, and a number standing for the file, which is never logged. */
    public static void loadAsked(Object load, String kind, int file) {
        CURRENT.asked(load, kind, file, now());
    }

    /** What a load is, in a few words: a story's or not, its type, and what it belongs to (a class's name). */
    public static String kindOf(boolean story, int type, Object parent) {
        String name;
        switch (type) {
            case ConnectionsManager.FileTypePhoto:
                name = "photo";
                break;
            case ConnectionsManager.FileTypeVideo:
                name = "video";
                break;
            case ConnectionsManager.FileTypeAudio:
                name = "audio";
                break;
            case ConnectionsManager.FileTypeFile:
                name = "file";
                break;
            default:
                name = "type " + type;
        }
        return (story ? "story " : "") + name + " of " + (parent == null ? "nothing"
                : parent instanceof MessageObject && Posts.ownerOf(-((MessageObject) parent).getDialogId()) >= 0 ? "a post"
                : parent.getClass().getSimpleName());
    }

    /**
     * Who asks for a load, as the first class and method names past the loaders, or null once the run took enough.
     * Called where the load is asked for, on the thread that asks.
     */
    public static String origin() {
        if (!CURRENT.takeOrigin()) {
            return null;
        }
        StringBuilder text = new StringBuilder();
        int taken = 0;
        for (StackTraceElement frame : new Throwable().getStackTrace()) {
            String name = frame.getClassName();
            if (name.startsWith("org.telegram.messenger.FileLoader") || name.startsWith("org.telegram.messenger.ImageLoader")
                    || name.startsWith("org.telegram.messenger.ImageReceiver") || name.startsWith("org.telegram.cogram.UnlockTimings")) {
                continue;
            }
            if (taken > 0) {
                text.append(" < ");
            }
            text.append(name.substring(name.lastIndexOf('.') + 1)).append('.').append(frame.getMethodName());
            if (++taken == ORIGIN_FRAMES) {
                break;
            }
        }
        return text.toString();
    }

    /** Who asked for the load the loader just took on, as {@link #origin()} found it. */
    public static void noteOrigin(Object load, String origin) {
        if (load != null && origin != null) {
            CURRENT.noted(load, origin);
        }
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
            LockLog.event(line + "; " + PostMedia.state());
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
        asked(load, null, 0, now);
    }

    synchronized void asked(Object load, String kind, int file, long now) {
        loading.put(load, now);
        kinds.put(load, kind);
        files.put(load, file);
        changed = true;
    }

    synchronized boolean takeOrigin() {
        return open && originsTaken++ < ORIGINS;
    }

    synchronized void noted(Object load, String origin) {
        origins.put(load, origin);
    }

    private static void count(Map<String, Integer> counts, String key) {
        if (key != null) {
            Integer count = counts.get(key);
            counts.put(key, count == null ? 1 : count + 1);
        }
    }

    /** The most counted keys, most first. */
    private static String top(Map<String, Integer> counts) {
        if (counts.isEmpty()) {
            return "none";
        }
        List<Map.Entry<String, Integer>> entries = new ArrayList<>(counts.entrySet());
        entries.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < entries.size() && i < TOP; i++) {
            if (i > 0) {
                text.append(", ");
            }
            text.append(entries.get(i).getKey()).append(' ').append(entries.get(i).getValue());
        }
        return text.toString();
    }

    private static long runtimeStat(String name) {
        try {
            String value = Debug.getRuntimeStat(name);
            return value == null ? -1 : Long.parseLong(value);
        } catch (RuntimeException e) {
            // A number Android did not give, or no Android at all, as in unit tests.
            return -1;
        }
    }

    synchronized void ended(Object load, int how, long now) {
        Long asked = loading.remove(load);
        String kind = kinds.remove(load);
        String origin = origins.remove(load);
        Integer file = files.remove(load);
        if (asked == null) {
            return;
        }
        ended[how]++;
        if (how == FAILED) {
            count(failedKinds, kind);
            count(failedOrigins, origin);
            if (file != null) {
                failedFiles.add(file);
            }
        }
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
                + "; lookups " + backend[LOOKUP] + ", syncs " + backend[SYNC] + ", histories " + backend[HISTORY]
                + "; failed files " + failedFiles.size() + ", failed by kind: " + top(failedKinds)
                + "; failed by who asked: " + top(failedOrigins) + "; " + memory(now);
    }

    /** How much the app allocated and how often memory was collected since the last line, per second. */
    private String memory(long now) {
        long allocated = runtimeStat("art.gc.bytes-allocated");
        long gcs = runtimeStat("art.gc.gc-count");
        long seconds = Math.max(1, (now - allocatedAt) / 1000);
        String text = allocated < 0 || allocatedSince < 0 ? "allocated unknown"
                : "allocated " + ((allocated - allocatedSince) >> 20) / seconds + " MB/s";
        text += gcs < 0 || gcsSince < 0 ? "" : ", collections " + (gcs - gcsSince) + " in " + seconds + " s";
        Runtime runtime = Runtime.getRuntime();
        text += ", used " + ((runtime.totalMemory() - runtime.freeMemory()) >> 20) + " of " + (runtime.maxMemory() >> 20) + " MB";
        allocatedAt = now;
        allocatedSince = allocated;
        gcsSince = gcs;
        return text;
    }
}
