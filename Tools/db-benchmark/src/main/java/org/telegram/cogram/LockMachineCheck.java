package org.telegram.cogram;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Checks {@link LockMachine}: each change in order, a passcode coming while a lock is on its way, failing parts, and
 * many locks and unlocks from several threads at once while readers keep checking that no gate is open over a shut
 * key.
 */
public final class LockMachineCheck {

    private final Map<String, String> checks = new LinkedHashMap<>();

    private LockMachineCheck() {
    }

    public static Map<String, String> run() {
        LockMachineCheck check = new LockMachineCheck();
        try {
            check.inOrder();
            check.unlockWhileLocking();
            check.failingPart();
            check.errorInPart();
            check.withoutPasscode();
            check.screenWithShutKey();
            check.erasing();
            check.concurrent();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            check.checks.put("lock_machine", "interrupted");
        } catch (RuntimeException e) {
            check.checks.put("lock_machine", e.toString());
        }
        return check.checks;
    }

    /** Locks, then unlocks: the gates close before the key goes, and open only once it is back. */
    private void inOrder() throws InterruptedException {
        FakeKey key = new FakeKey(true, true);
        Recorder log = new Recorder();
        FakeScreen screen = new FakeScreen();
        LockMachine machine = new LockMachine(key, log, screen, System::currentTimeMillis);
        GatePart part = new GatePart(key);
        machine.addPart(part);
        check("lock_starts_open", machine.state() == LockMachine.State.OPEN && !machine.isClosed());
        screen.unlocked = false;
        machine.lock("test");
        machine.awaitIdle(5_000);
        check("lock_locks", machine.state() == LockMachine.State.LOCKED && !key.isOpen() && part.closed);
        check("lock_closes_before_the_key_goes", part.keyOpenAtClose && !part.keyOpenAtAfterLock);
        machine.lock("again");
        machine.awaitIdle(5_000);
        check("lock_twice_changes_nothing", machine.state() == LockMachine.State.LOCKED && part.closes == 1);
        key.open();
        machine.opened();
        screen.unlocked = true;
        machine.screenUnlocked();
        machine.awaitIdle(5_000);
        check("lock_unlocks", machine.state() == LockMachine.State.OPEN && !part.closed && part.keyOpenAtOpen);
        check("lock_log_clean", log.problems.isEmpty());
    }

    /** The passcode comes while the parts close: the app stays open, and the key with it. */
    private void unlockWhileLocking() throws InterruptedException {
        FakeKey key = new FakeKey(true, true);
        Recorder log = new Recorder();
        LockMachine machine = new LockMachine(key, log, new FakeScreen(), System::currentTimeMillis);
        GatePart part = new GatePart(key) {
            @Override
            public void close() {
                super.close();
                // As a fingerprint would, on another thread, while this part still closes.
                key.open();
            }
        };
        machine.addPart(part);
        machine.lock("test");
        machine.opened();
        machine.awaitIdle(5_000);
        check("lock_unlock_meanwhile_wins", machine.state() == LockMachine.State.OPEN && key.isOpen() && !part.closed);
        check("lock_unlock_meanwhile_logged", log.events.toString().contains("unlocked while locking"));
    }

    /** A part that fails as it closes does not keep the key in memory. */
    private void failingPart() throws InterruptedException {
        FakeKey key = new FakeKey(true, true);
        Recorder log = new Recorder();
        LockMachine machine = new LockMachine(key, log, new FakeScreen(), System::currentTimeMillis);
        machine.addPart(new LockMachine.Part() {
            @Override
            public void close() {
                throw new IllegalStateException("test");
            }
        });
        GatePart after = new GatePart(key);
        machine.addPart(after);
        machine.lock("test");
        machine.awaitIdle(5_000);
        check("lock_fails_closed", !key.isOpen() && machine.state() == LockMachine.State.LOCKED && after.closed
                && log.problems.size() == 1);
    }

    /** An Error (out of memory) as a part closes still takes the key out of memory, and the machine goes on. */
    private void errorInPart() throws InterruptedException {
        FakeKey key = new FakeKey(true, true);
        LockMachine machine = new LockMachine(key, new Recorder(), new FakeScreen(), System::currentTimeMillis);
        machine.addPart(new LockMachine.Part() {
            @Override
            public void close() {
                throw new OutOfMemoryError("test");
            }
        });
        machine.lock("test");
        machine.awaitIdle(5_000);
        boolean wiped = !key.isOpen() && machine.state() == LockMachine.State.LOCKED;
        key.open();
        machine.opened();
        boolean goesOn = machine.awaitIdle(5_000) && machine.state() == LockMachine.State.OPEN;
        check("lock_error_still_wipes", wiped && goesOn);
    }

    /** Without a passcode, nothing is locked and the key stays. */
    private void withoutPasscode() throws InterruptedException {
        FakeKey key = new FakeKey(false, true);
        LockMachine machine = new LockMachine(key, new Recorder(), new FakeScreen(), System::currentTimeMillis);
        GatePart part = new GatePart(key);
        machine.addPart(part);
        machine.lock("test");
        machine.awaitIdle(5_000);
        check("lock_off_without_passcode", machine.state() == LockMachine.State.OFF && key.isOpen() && part.closes == 0);
    }

    /** The app shown unlocked over a shut key: the lock screen comes back. */
    private void screenWithShutKey() throws InterruptedException {
        FakeKey key = new FakeKey(true, false);
        Recorder log = new Recorder();
        FakeScreen screen = new FakeScreen();
        screen.unlocked = true;
        LockMachine machine = new LockMachine(key, log, screen, System::currentTimeMillis);
        machine.screenUnlocked();
        machine.awaitIdle(5_000);
        check("lock_screen_follows_the_key", screen.shown == 1 && log.problems.size() == 1);
    }

    /** Once erasing, nothing opens. */
    private void erasing() throws InterruptedException {
        FakeKey key = new FakeKey(true, false);
        LockMachine machine = new LockMachine(key, new Recorder(), new FakeScreen(), System::currentTimeMillis);
        GatePart part = new GatePart(key);
        part.closed = true;
        machine.addPart(part);
        machine.erasing();
        key.open();
        machine.opened();
        machine.awaitIdle(5_000);
        check("lock_erasing_opens_nothing", machine.state() == LockMachine.State.ERASING && part.closed);
    }

    /**
     * Locks and unlocks from four threads at random moments, while two readers check without pause that a gate open
     * means the key open; at the end the state, the key and the gate agree.
     */
    private void concurrent() throws InterruptedException {
        int rounds = 300;
        int failedRounds = 0;
        int brokenReads = 0;
        long reads = 0;
        Random random = new Random(20261219L);
        for (int round = 0; round < rounds; round++) {
            FakeKey key = new FakeKey(true, true);
            LockMachine machine = new LockMachine(key, new Recorder(), new FakeScreen(), System::currentTimeMillis);
            GatePart part = new GatePart(key);
            machine.addPart(part);
            AtomicBoolean running = new AtomicBoolean(true);
            AtomicInteger broken = new AtomicInteger();
            AtomicInteger readCount = new AtomicInteger();
            List<Thread> threads = new ArrayList<>();
            for (int r = 0; r < 2; r++) {
                threads.add(new Thread(() -> {
                    while (running.get()) {
                        if (!part.read()) {
                            broken.incrementAndGet();
                        }
                        readCount.incrementAndGet();
                    }
                }));
            }
            long seed = random.nextLong();
            List<Thread> actors = new ArrayList<>();
            for (int a = 0; a < 4; a++) {
                Random own = new Random(seed + a);
                actors.add(new Thread(() -> {
                    for (int step = 0; step < 25; step++) {
                        if (own.nextBoolean()) {
                            machine.lock("random");
                        } else {
                            // As the passcode does: the key opens, then the machine hears of it.
                            key.open();
                            machine.opened();
                        }
                        pause(own.nextInt(3));
                    }
                }));
            }
            for (Thread thread : threads) {
                thread.start();
            }
            for (Thread actor : actors) {
                actor.start();
            }
            for (Thread actor : actors) {
                actor.join();
            }
            machine.awaitIdle(10_000);
            running.set(false);
            for (Thread thread : threads) {
                thread.join();
            }
            brokenReads += broken.get();
            reads += readCount.get();
            LockMachine.State state = machine.state();
            boolean agree = state == LockMachine.State.OPEN ? key.isOpen() && !part.closed
                    : state == LockMachine.State.LOCKED && !key.isOpen() && part.closed;
            if (!agree) {
                failedRounds++;
            }
        }
        check("lock_concurrent_" + rounds + "_rounds_agree", failedRounds == 0);
        // The name carries the count, as the benchmark's other measures do.
        checks.put("lock_concurrent_" + reads + "_reads_none_over_a_shut_key", brokenReads == 0 ? null
                : brokenReads + " saw a gate open over a shut key");
    }

    private static void pause(int millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void check(String name, boolean passed) {
        checks.put(name, passed ? null : "not as expected");
    }

    /** A key that opens and locks as ContentKey does, under its own lock. */
    private static final class FakeKey implements LockMachine.Key {
        private final boolean passcode;
        private boolean open;
        private long opens;

        FakeKey(boolean passcode, boolean open) {
            this.passcode = passcode;
            this.open = open;
        }

        synchronized void open() {
            open = true;
            opens++;
        }

        @Override
        public boolean needsPasscode() {
            return passcode;
        }

        @Override
        public synchronized boolean isOpen() {
            return open;
        }

        @Override
        public synchronized long opens() {
            return opens;
        }

        @Override
        public synchronized boolean lockUnlessOpenedSince(long since) {
            if (opens != since) {
                return false;
            }
            open = false;
            return true;
        }
    }

    /** A part with a gate, as the engine has: reads happen under its lock, only while the gate is open. */
    private static class GatePart implements LockMachine.Part {
        private final FakeKey key;
        volatile boolean closed;
        volatile int closes;
        volatile boolean keyOpenAtClose;
        volatile boolean keyOpenAtAfterLock;
        volatile boolean keyOpenAtOpen;

        GatePart(FakeKey key) {
            this.key = key;
        }

        /** A reader: with the gate open, the key must be open. */
        synchronized boolean read() {
            return closed || key.isOpen();
        }

        @Override
        public void close() {
            synchronized (this) {
                closed = true;
                closes++;
                keyOpenAtClose = key.isOpen();
            }
        }

        @Override
        public void afterLock() {
            keyOpenAtAfterLock = key.isOpen();
        }

        @Override
        public void open() {
            synchronized (this) {
                keyOpenAtOpen = key.isOpen();
                closed = false;
            }
        }
    }

    private static final class Recorder implements LockMachine.Log {
        final List<String> events = Collections.synchronizedList(new ArrayList<>());
        final List<String> problems = Collections.synchronizedList(new ArrayList<>());

        @Override
        public void event(String line) {
            events.add(line);
        }

        @Override
        public void problem(String line) {
            problems.add(line);
        }
    }

    private static final class FakeScreen implements LockMachine.Screen {
        volatile boolean unlocked;
        volatile int shown;

        @Override
        public boolean isUnlocked() {
            return unlocked;
        }

        @Override
        public void showLock(String reason) {
            shown++;
            unlocked = false;
        }
    }
}
