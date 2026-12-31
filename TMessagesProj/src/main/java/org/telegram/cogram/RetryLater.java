package org.telegram.cogram;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * What failed, and until when it is not tried again: twice as long after each failure, and long for what the server
 * refused, which asking again does not change. Times are milliseconds of any clock that only goes forward.
 */
final class RetryLater {

    static final long FIRST_MS = 2_000;
    static final long LONGEST_MS = 60_000;
    static final long REFUSED_MS = 10 * 60_000;
    static final int MOST_KEPT = 200;

    private static final class Failure {
        int count;
        long until;
    }

    private final Map<String, Failure> failures = new LinkedHashMap<String, Failure>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Failure> eldest) {
            return size() > MOST_KEPT;
        }
    };

    /** Whether it failed and its wait is not over. */
    synchronized boolean tooSoon(String key, long now) {
        Failure failure = failures.get(key);
        return failure != null && now < failure.until;
    }

    /** Whether it failed the last time it was tried. */
    synchronized boolean isFailed(String key) {
        return failures.containsKey(key);
    }

    /** Notes a failure, and answers how long to wait before the next try. */
    synchronized long failed(String key, boolean refused, long now) {
        Failure failure = failures.computeIfAbsent(key, k -> new Failure());
        failure.count++;
        long wait = refused ? REFUSED_MS : Math.min(LONGEST_MS, FIRST_MS << Math.min(failure.count - 1, 10));
        failure.until = now + wait;
        return wait;
    }

    synchronized void worked(String key) {
        failures.remove(key);
    }
}
