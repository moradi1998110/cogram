package org.telegram.cogram;

import android.os.SystemClock;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Where the time of a message to a large room goes, one line each in the app's report: waiting its turn, getting the
 * members' keys, encrypting for each device, and the server's answer. Numbers only, never a name, an address or text.
 */
final class SendTimings {

    /** Smaller rooms are not logged unless slow, so they do not push the lock's lines out of the report. */
    private static final int LARGE_ROOM = 50;
    private static final long SLOW_MS = 5_000;
    private static final int MAX_WAITING = 64;
    private static final long SENDING_MS = 60_000;

    private static final class Timing {
        final int members;
        final long queued;
        long turn;
        long ready;
        long encrypted;
        int keys;
        int keyBytes;
        long encryptMs;

        Timing(int members, long queued) {
            this.members = members;
            this.queued = queued;
        }
    }

    private final Map<String, Timing> timings = new LinkedHashMap<String, Timing>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Timing> eldest) {
            return size() > MAX_WAITING;
        }
    };

    synchronized void queued(String uuid, int members) {
        timings.put(uuid, new Timing(members, SystemClock.elapsedRealtime()));
    }

    synchronized void turn(String uuid) {
        Timing timing = timings.get(uuid);
        if (timing != null) {
            timing.turn = SystemClock.elapsedRealtime();
        }
    }

    synchronized void ready(String uuid) {
        Timing timing = timings.get(uuid);
        if (timing != null) {
            timing.ready = SystemClock.elapsedRealtime();
        }
    }

    synchronized void encrypted(String uuid, int keys, int keyBytes, long millis) {
        Timing timing = timings.get(uuid);
        if (timing != null) {
            timing.encrypted = SystemClock.elapsedRealtime();
            timing.keys = keys;
            timing.keyBytes = keyBytes;
            timing.encryptMs = millis;
        }
    }

    /** Whether a message is on its way to a room. One that takes longer than this, as when offline, does not count. */
    synchronized boolean isSending() {
        long now = SystemClock.elapsedRealtime();
        for (Timing timing : timings.values()) {
            if (now - timing.queued < SENDING_MS) {
                return true;
            }
        }
        return false;
    }

    /** The room sent the message back, or it failed. */
    void finished(String uuid, boolean delivered) {
        Timing timing;
        synchronized (this) {
            timing = timings.remove(uuid);
        }
        if (timing == null) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (timing.members < LARGE_ROOM && now - timing.queued < SLOW_MS) {
            return;
        }
        LockLog.event("room message " + (delivered ? "sent" : "failed") + " in " + (now - timing.queued) + " ms: members "
                + timing.members + ", waited its turn " + between(timing.queued, timing.turn)
                + ", keys ready after " + between(timing.turn, timing.ready)
                + ", encrypted for " + timing.keys + " devices in " + timing.encryptMs + " ms, keys of " + timing.keyBytes
                + " bytes, server answered after " + between(timing.encrypted, now));
    }

    private static String between(long from, long to) {
        return from == 0 || to == 0 ? "?" : (to - from) + " ms";
    }
}
