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

    private static final class Entry {
        final int members;
        final long queued;
        long turn;
        long ready;
        long encrypted;
        int keys;
        int keyBytes;
        long encryptMs;

        Entry(int members, long queued) {
            this.members = members;
            this.queued = queued;
        }
    }

    private final Map<String, Entry> entries = new LinkedHashMap<String, Entry>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Entry> eldest) {
            return size() > MAX_WAITING;
        }
    };

    synchronized void queued(String uuid, int members) {
        entries.put(uuid, new Entry(members, SystemClock.elapsedRealtime()));
    }

    synchronized void turn(String uuid) {
        Entry entry = entries.get(uuid);
        if (entry != null) {
            entry.turn = SystemClock.elapsedRealtime();
        }
    }

    synchronized void ready(String uuid) {
        Entry entry = entries.get(uuid);
        if (entry != null) {
            entry.ready = SystemClock.elapsedRealtime();
        }
    }

    synchronized void encrypted(String uuid, int keys, int keyBytes, long millis) {
        Entry entry = entries.get(uuid);
        if (entry != null) {
            entry.encrypted = SystemClock.elapsedRealtime();
            entry.keys = keys;
            entry.keyBytes = keyBytes;
            entry.encryptMs = millis;
        }
    }

    /** The room sent the message back, or it failed. */
    void finished(String uuid, boolean delivered) {
        Entry entry;
        synchronized (this) {
            entry = entries.remove(uuid);
        }
        if (entry == null) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (entry.members < LARGE_ROOM && now - entry.queued < SLOW_MS) {
            return;
        }
        LockLog.event("room message " + (delivered ? "sent" : "failed") + " in " + (now - entry.queued) + " ms: members "
                + entry.members + ", waited its turn " + between(entry.queued, entry.turn)
                + ", keys ready after " + between(entry.turn, entry.ready)
                + ", encrypted for " + entry.keys + " devices in " + entry.encryptMs + " ms, keys of " + entry.keyBytes
                + " bytes, server answered after " + between(entry.encrypted, now));
    }

    private static String between(long from, long to) {
        return from == 0 || to == 0 ? "?" : (to - from) + " ms";
    }
}
