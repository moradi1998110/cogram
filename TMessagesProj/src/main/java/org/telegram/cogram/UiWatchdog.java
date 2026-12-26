package org.telegram.cogram;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import org.telegram.ui.ActionBar.INavigationLayout;
import org.telegram.ui.LaunchActivity;

import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Tells the log when the screen stops answering: the main thread is asked every second to answer, and one that has not
 * after two seconds is caught where it waits, as class and method names only, so the line holds nothing anyone wrote.
 * It is written at once, since a frozen app is often closed before it would recover. A screen change that never ends,
 * which keeps every touch from reaching the page, is told too.
 */
public final class UiWatchdog implements Runnable {

    private static final long CHECK_MS = 1_000;
    private static final long STALL_MS = 2_000;
    private static final long TRANSITION_MS = 3_000;
    private static final int FRAMES = 16;
    // A run that stalls again and again would otherwise fill the log, which keeps its last lines only.
    private static final int MAX_REPORTS = 20;

    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile long answered = SystemClock.uptimeMillis();
    private long transitionSince;
    private boolean transitionTold;
    // Counted from both threads.
    private final AtomicInteger reports = new AtomicInteger();

    private UiWatchdog() {
    }

    public static void start() {
        Thread thread = new Thread(new UiWatchdog(), "UiWatchdog");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        thread.start();
    }

    @Override
    public void run() {
        Runnable answer = this::answer;
        while (reports.get() < MAX_REPORTS) {
            long asked = SystemClock.uptimeMillis();
            main.post(answer);
            if (!sleep(STALL_MS)) {
                return;
            }
            if (answered < asked) {
                stalled(asked);
            }
            sleep(CHECK_MS);
        }
    }

    /** On the main thread: it answers, and looks at whether a screen change keeps going. */
    private void answer() {
        long now = SystemClock.uptimeMillis();
        answered = now;
        LaunchActivity activity = LaunchActivity.instance;
        INavigationLayout layout = activity == null ? null : activity.getActionBarLayout();
        if (layout == null || !layout.isTransitionAnimationInProgress()) {
            transitionSince = 0;
            transitionTold = false;
            return;
        }
        if (transitionSince == 0) {
            transitionSince = now;
        } else if (!transitionTold && now - transitionSince >= TRANSITION_MS) {
            transitionTold = true;
            reports.incrementAndGet();
            LockLog.event("ui: a screen change has not ended for " + (now - transitionSince) / 1000 + " s, touches wait for it");
        }
    }

    /** The main thread did not answer: where it is, then, once it answers again, for how long. */
    private void stalled(long asked) {
        reports.incrementAndGet();
        LockLog.event("ui: the screen has not answered for " + (SystemClock.uptimeMillis() - asked) + " ms; " + resources()
                + "; waiting at " + frames(Looper.getMainLooper().getThread().getStackTrace()));
        while (answered < asked) {
            if (!sleep(CHECK_MS / 4)) {
                return;
            }
        }
        LockLog.event("ui: the screen answered again after " + (answered - asked) + " ms");
    }

    private static String frames(StackTraceElement[] stack) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < stack.length && i < FRAMES; i++) {
            if (i > 0) {
                text.append(" < ");
            }
            String name = stack[i].getClassName();
            text.append(name.substring(name.lastIndexOf('.') + 1)).append('.').append(stack[i].getMethodName());
        }
        return text.length() == 0 ? "nowhere known" : text.toString();
    }

    private static String resources() {
        Runtime runtime = Runtime.getRuntime();
        long used = (runtime.totalMemory() - runtime.freeMemory()) >> 20;
        return "threads " + threads() + ", memory " + used + " of " + (runtime.maxMemory() >> 20) + " MB";
    }

    /** The process's threads, native ones included, which Java's own count leaves out. */
    private static String threads() {
        try (BufferedReader reader = new BufferedReader(new FileReader("/proc/self/status"))) {
            for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                if (line.startsWith("Threads:")) {
                    return line.substring("Threads:".length()).trim();
                }
            }
        } catch (IOException ignored) {
            // Then only Java's count is known.
        }
        return Thread.activeCount() + " (Java)";
    }

    private static boolean sleep(long millis) {
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
