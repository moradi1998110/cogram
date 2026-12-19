package org.telegram.cogram;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * The one owner of the strict lock's state: every lock and unlock goes through its single thread, in the order asked,
 * so that no two of them ever run at once.
 *
 * <p>What it keeps true:
 * <ol>
 * <li>The app shown unlocked means the content key open (a break is set right at once: the lock screen comes back).</li>
 * <li>The key shut means every part's gate closed.</li>
 * <li>Nothing reads text with the key once its gate closed: each part closes its gate before the key leaves memory.</li>
 * <li>The latest wins: a key opened while a lock was on its way keeps the app open; a lock asked during an unlock
 * runs after it.</li>
 * <li>A lock that fails on the way still takes the key out of memory.</li>
 * </ol>
 *
 * <p>The key leaves memory as soon as the gates closed, before what is still readable in memory is put away: that
 * work comes after, sealed to the key's public half, which needs no secret (see ContentColumns). So the lock takes
 * a moment, however much the engine holds.
 *
 * <p>Plain Java, without Android, so that the db-benchmark tool checks it on its own (LockMachineCheck).
 */
public final class LockMachine {

    public enum State {
        /** No passcode wraps the key: nothing to lock. */
        OFF,
        OPEN,
        /** Gates closing; the key is still in memory. */
        LOCKING,
        LOCKED,
        /** The key opened; what was put away is read again, then the gates open. */
        UNLOCKING,
        /** Everything is being erased: nothing opens any more. */
        ERASING
    }

    /** The content key, as the machine needs it. */
    public interface Key {
        boolean needsPasscode();

        boolean isOpen();

        /** How many times it was opened. */
        long opens();

        /** Forgets the key unless it was opened again since {@code since}; answers whether it did. */
        boolean lockUnlessOpenedSince(long since);
    }

    /** What holds text read with the key. Each step runs on the machine's thread, part after part, in order. */
    public interface Part {
        /** The gate closes: once this returns, nothing reads text with the key here. The key is still open. */
        default void close() {
        }

        /** The key left memory: what is still readable is put away (it seals now), what was read is let go. */
        default void afterLock() {
        }

        /** The key is open again: what was put away is read again, and the gate opens. */
        default void open() {
        }
    }

    /** The lock's log; it names no text, no code and no key. */
    public interface Log {
        void event(String line);

        void problem(String line);
    }

    /** The lock screen. */
    public interface Screen {
        /** Whether the app shows itself unlocked now. */
        boolean isUnlocked();

        /** Shows the lock screen, as a lock does. */
        void showLock(String reason);
    }

    /** Monotonic milliseconds; the app's is SystemClock.elapsedRealtime. */
    public interface Clock {
        long millis();
    }

    private final Key key;
    private final Log log;
    private final Screen screen;
    private final Clock clock;
    private final List<Part> parts = new CopyOnWriteArrayList<>();
    private final ExecutorService owner = Executors.newSingleThreadExecutor(work -> {
        Thread thread = new Thread(work, "LockMachine");
        thread.setDaemon(true);
        return thread;
    });
    private volatile State state;

    public LockMachine(Key key, Log log, Screen screen, Clock clock) {
        this.key = key;
        this.log = log;
        this.screen = screen;
        this.clock = clock;
        state = !key.needsPasscode() ? State.OFF : key.isOpen() ? State.OPEN : State.LOCKED;
    }

    public State state() {
        return state;
    }

    /** Whether the gates are closed now: from the moment a lock begins until an unlock has read everything again. */
    public boolean isClosed() {
        State now = state;
        return now != State.OPEN && now != State.OFF;
    }

    /** Parts added later take part from the next change on; a part added while locked opens with the next unlock. */
    public void addPart(Part part) {
        parts.add(part);
    }

    /** Locks: the gates close and the key leaves memory. Nothing changes once locked, or without a passcode. */
    public void lock(String reason) {
        owner.execute(() -> runLock(reason));
    }

    /** The key was opened (passcode, fingerprint, a new passcode): the parts read again and open. */
    public void opened() {
        owner.execute(this::runOpen);
    }

    /** A part that joined while the app was open reads what it holds again, if the app is open still. */
    public void reopen(Part part) {
        owner.execute(() -> {
            if (state == State.OPEN && key.isOpen()) {
                try {
                    part.open();
                } catch (RuntimeException e) {
                    log.problem("a part did not open as it joined: " + e.getClass().getSimpleName());
                }
            }
        });
    }

    /** The app shows itself unlocked: checked against the key. */
    public void screenUnlocked() {
        owner.execute(() -> checkNow("unlock"));
    }

    /** Checks that the app, the key and the gates agree, and sets right what does not. */
    public void check(String when) {
        owner.execute(() -> checkNow(when));
    }

    /** Everything is erased: from now on nothing opens. */
    public void erasing() {
        state = State.ERASING;
    }

    /** Waits until what was asked before this call is done; for the checks. */
    public boolean awaitIdle(long millis) throws InterruptedException {
        CountDownLatch done = new CountDownLatch(1);
        owner.execute(done::countDown);
        return done.await(millis, TimeUnit.MILLISECONDS);
    }

    private void runLock(String reason) {
        if (state == State.ERASING) {
            return;
        }
        if (!key.needsPasscode()) {
            state = State.OFF;
            return;
        }
        if (!key.isOpen()) {
            // Locked already, or the app started locked.
            state = State.LOCKED;
            return;
        }
        long start = clock.millis();
        long since = key.opens();
        state = State.LOCKING;
        for (Part part : parts) {
            try {
                part.close();
            } catch (RuntimeException | Error e) {
                // The key leaves memory all the same, even out of memory: better a part left closed than text left
                // readable. An Error is not thrown on, which would end the machine's thread before the key goes.
                log.problem("a part did not close as the app locked: " + e.getClass().getSimpleName());
            }
        }
        if (!key.lockUnlessOpenedSince(since)) {
            // The passcode or a fingerprint came meanwhile: the app is open, and stays so.
            log.event("unlocked while locking: the content key stays");
            openParts();
            state = State.OPEN;
            return;
        }
        state = State.LOCKED;
        long wiped = clock.millis() - start;
        for (Part part : parts) {
            try {
                part.afterLock();
            } catch (RuntimeException e) {
                log.problem("a part did not put its text away as the app locked: " + e.getClass().getSimpleName());
            }
        }
        if (key.isOpen()) {
            log.problem("the content key is still in memory after locking");
        } else {
            log.event("locked (" + reason + "): the content key left memory after " + wiped + " ms, all done after "
                    + (clock.millis() - start) + " ms");
        }
    }

    private void runOpen() {
        if (state == State.ERASING) {
            return;
        }
        if (!key.needsPasscode()) {
            // The passcode was removed: nothing stays closed.
            if (state != State.OFF) {
                openParts();
                state = State.OFF;
            }
            return;
        }
        if (!key.isOpen() || state == State.OPEN) {
            // Locked again since it opened, or open already: the next event says.
            return;
        }
        long start = clock.millis();
        state = State.UNLOCKING;
        openParts();
        state = State.OPEN;
        log.event("unlocked: everything read again after " + (clock.millis() - start) + " ms");
        checkNow("after unlocking");
    }

    private void openParts() {
        for (Part part : parts) {
            try {
                part.open();
            } catch (RuntimeException e) {
                log.problem("a part did not open after unlocking: " + e.getClass().getSimpleName());
            }
        }
    }

    private void checkNow(String when) {
        if (state == State.ERASING || !key.needsPasscode()) {
            return;
        }
        boolean open = key.isOpen();
        if (!open && screen.isUnlocked()) {
            // The one break that would leave the app waiting for a passcode already entered.
            log.problem("the app shows itself unlocked while the content key is shut (" + when + "): locking again");
            screen.showLock("unlocked while the content key was shut");
        }
        if (!open && (state == State.OPEN || state == State.UNLOCKING)) {
            // The key left memory without a lock, as by a reset: the gates close as well.
            log.problem("the content key is shut, but the gates were open (" + when + "): closing them");
            state = State.LOCKING;
            for (Part part : parts) {
                try {
                    part.close();
                    part.afterLock();
                } catch (RuntimeException e) {
                    log.problem("a part did not close: " + e.getClass().getSimpleName());
                }
            }
            state = State.LOCKED;
        } else if (open && state == State.LOCKED) {
            // Opened without the open event having come yet; it comes and opens the parts.
            log.event("check (" + when + "): the content key is open, the unlock is on its way");
        }
    }
}
