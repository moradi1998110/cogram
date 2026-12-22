package org.telegram.cogram;

import com.google.common.util.concurrent.MoreExecutors;

import org.telegram.messenger.FileLog;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Runs what each chat sends one after the other, so its messages keep their order, while a chat that waits for its
 * members' keys does not hold back the others.
 */
final class ChatQueues {

    private static final int THREADS = 8;
    private static final long IDLE_SECONDS = 30;

    private final Executor threads;
    private final Map<String, Executor> queues = new ConcurrentHashMap<>();
    private volatile boolean stopped;

    ChatQueues() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(THREADS, THREADS, IDLE_SECONDS, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
        pool.allowCoreThreadTimeOut(true);
        threads = pool;
    }

    /** For good, once the account signed out: what waits its turn is dropped, and what runs no longer finds the engine. */
    void stop() {
        stopped = true;
    }

    void execute(String chat, Runnable work) {
        queues.computeIfAbsent(chat, key -> MoreExecutors.newSequentialExecutor(threads)).execute(() -> {
            if (stopped) {
                return;
            }
            try {
                work.run();
            } catch (RuntimeException e) {
                FileLog.e(e);
                if (stopped) {
                    return;
                }
                // As on the single thread this replaces, it is not hidden: it reaches the crash report.
                Thread thread = Thread.currentThread();
                Thread.UncaughtExceptionHandler handler = thread.getUncaughtExceptionHandler();
                if (handler != null) {
                    handler.uncaughtException(thread, e);
                }
            }
        });
    }
}
