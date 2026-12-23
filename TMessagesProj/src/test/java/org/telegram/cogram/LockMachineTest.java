package org.telegram.cogram;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** The strict lock's order of steps. Tools/db-benchmark's LockMachineCheck adds many threads at once, on emulators. */
public class LockMachineTest {

    private final List<String> steps = Collections.synchronizedList(new ArrayList<>());
    private final List<String> problems = Collections.synchronizedList(new ArrayList<>());
    private final FakeKey key = new FakeKey();
    private final FakeScreen screen = new FakeScreen();

    @Test
    public void startsAsTheKeyIs() {
        assertEquals(LockMachine.State.OPEN, machine().state());
        assertFalse(machine().isClosed());
        key.open = false;
        assertEquals(LockMachine.State.LOCKED, machine().state());
        assertTrue(machine().isClosed());
        key.passcode = false;
        assertEquals(LockMachine.State.OFF, machine().state());
        assertFalse(machine().isClosed());
    }

    @Test
    public void everyGateClosesBeforeTheKeyGoes() throws InterruptedException {
        LockMachine machine = machine("a", "b");
        machine.lock("test");
        idle(machine);
        assertEquals(Arrays.asList("a close", "b close", "key gone", "a afterLock", "b afterLock"), steps);
        assertEquals(LockMachine.State.LOCKED, machine.state());
        assertTrue(machine.isClosed());
        assertTrue(problems.isEmpty());
    }

    @Test
    public void lockingTwiceClosesOnce() throws InterruptedException {
        LockMachine machine = machine("a");
        machine.lock("test");
        machine.lock("again");
        idle(machine);
        assertEquals(Arrays.asList("a close", "key gone", "a afterLock"), steps);
    }

    @Test
    public void unlockingOpensEveryPart() throws InterruptedException {
        LockMachine machine = machine("a", "b");
        machine.lock("test");
        idle(machine);
        steps.clear();
        key.openNow();
        machine.opened();
        // Heard twice, as when a fingerprint and the passcode come together.
        machine.opened();
        idle(machine);
        assertEquals(Arrays.asList("a open", "b open"), steps);
        assertEquals(LockMachine.State.OPEN, machine.state());
    }

    @Test
    public void anUnlockHeardWithTheKeyShutOpensNothing() throws InterruptedException {
        LockMachine machine = machine("a");
        machine.lock("test");
        machine.opened();
        idle(machine);
        assertFalse(steps.contains("a open"));
        assertEquals(LockMachine.State.LOCKED, machine.state());
    }

    @Test
    public void aKeyOpenedWhileLockingStays() throws InterruptedException {
        LockMachine machine = machine("a");
        machine.addPart(new LockMachine.Part() {
            @Override
            public void close() {
                key.openNow();
            }
        });
        machine.lock("test");
        idle(machine);
        assertEquals(Arrays.asList("a close", "a open"), steps);
        assertTrue(key.isOpen());
        assertEquals(LockMachine.State.OPEN, machine.state());
    }

    @Test
    public void aPartThatFailsToCloseDoesNotKeepTheKey() throws InterruptedException {
        for (Throwable failure : new Throwable[]{new IllegalStateException("test"), new OutOfMemoryError("test")}) {
            steps.clear();
            problems.clear();
            key.open = true;
            LockMachine machine = machine();
            machine.addPart(new LockMachine.Part() {
                @Override
                public void close() {
                    if (failure instanceof Error) {
                        throw (Error) failure;
                    }
                    throw (RuntimeException) failure;
                }
            });
            machine.addPart(new RecordingPart("after"));
            machine.lock("test");
            idle(machine);
            assertEquals(Arrays.asList("after close", "key gone", "after afterLock"), steps);
            assertEquals(LockMachine.State.LOCKED, machine.state());
            assertEquals(1, problems.size());
        }
    }

    @Test
    public void aPartThatFailsAfterLockingDoesNotStopTheOthers() throws InterruptedException {
        LockMachine machine = machine();
        machine.addPart(new LockMachine.Part() {
            @Override
            public void afterLock() {
                throw new IllegalStateException("test");
            }
        });
        machine.addPart(new RecordingPart("after"));
        machine.lock("test");
        idle(machine);
        assertTrue(steps.contains("after afterLock"));
        assertEquals(LockMachine.State.LOCKED, machine.state());
        assertEquals(1, problems.size());
    }

    @Test
    public void aPartThatFailsToOpenDoesNotStopTheOthers() throws InterruptedException {
        LockMachine machine = machine();
        machine.addPart(new LockMachine.Part() {
            @Override
            public void open() {
                throw new IllegalStateException("test");
            }
        });
        machine.addPart(new RecordingPart("after"));
        machine.lock("test");
        idle(machine);
        key.openNow();
        machine.opened();
        idle(machine);
        assertTrue(steps.contains("after open"));
        assertEquals(LockMachine.State.OPEN, machine.state());
        assertEquals(1, problems.size());
    }

    @Test
    public void withoutAPasscodeNothingLocks() throws InterruptedException {
        key.passcode = false;
        LockMachine machine = machine("a");
        machine.lock("test");
        idle(machine);
        assertTrue(steps.isEmpty());
        assertTrue(key.isOpen());
        assertEquals(LockMachine.State.OFF, machine.state());
    }

    @Test
    public void removingThePasscodeOpensWhatWasClosed() throws InterruptedException {
        LockMachine machine = machine("a");
        machine.lock("test");
        idle(machine);
        steps.clear();
        key.openNow();
        key.passcode = false;
        machine.opened();
        idle(machine);
        assertEquals(Collections.singletonList("a open"), steps);
        assertEquals(LockMachine.State.OFF, machine.state());
    }

    @Test
    public void aPasscodeSetLaterIsLocked() throws InterruptedException {
        key.passcode = false;
        LockMachine machine = machine("a");
        key.passcode = true;
        machine.opened();
        machine.lock("test");
        idle(machine);
        assertFalse(key.isOpen());
        assertEquals(LockMachine.State.LOCKED, machine.state());
    }

    @Test
    public void aPartThatJoinsOpensOnlyWhileOpen() throws InterruptedException {
        LockMachine machine = machine();
        machine.reopen(new RecordingPart("open"));
        machine.lock("test");
        machine.reopen(new RecordingPart("locked"));
        idle(machine);
        assertEquals(Arrays.asList("open open", "key gone"), steps);
    }

    @Test
    public void aScreenShownUnlockedOverAShutKeyIsLockedAgain() throws InterruptedException {
        key.open = false;
        screen.unlocked = true;
        LockMachine machine = machine();
        machine.screenUnlocked();
        idle(machine);
        assertEquals(1, screen.shown);
        assertEquals(1, problems.size());
    }

    @Test
    public void aKeyGoneWithoutALockClosesTheGates() throws InterruptedException {
        LockMachine machine = machine("a");
        key.open = false;
        machine.check("test");
        idle(machine);
        assertEquals(Arrays.asList("a close", "a afterLock"), steps);
        assertEquals(LockMachine.State.LOCKED, machine.state());
        assertEquals(0, screen.shown);
    }

    @Test
    public void aCheckChangesNothingWhenAllAgree() throws InterruptedException {
        screen.unlocked = true;
        LockMachine machine = machine("a");
        machine.check("test");
        idle(machine);
        assertTrue(steps.isEmpty());
        assertTrue(problems.isEmpty());
        assertEquals(0, screen.shown);
    }

    @Test
    public void onceErasingNothingOpens() throws InterruptedException {
        key.open = false;
        LockMachine machine = machine("a");
        machine.erasing();
        key.openNow();
        machine.opened();
        machine.lock("test");
        machine.check("test");
        idle(machine);
        assertTrue(steps.isEmpty());
        assertEquals(LockMachine.State.ERASING, machine.state());
        assertTrue(machine.isClosed());
    }

    private LockMachine machine(String... parts) {
        LockMachine machine = new LockMachine(key, new LockMachine.Log() {
            @Override
            public void event(String line) {
            }

            @Override
            public void problem(String line) {
                problems.add(line);
            }
        }, screen, () -> 0);
        for (String part : parts) {
            machine.addPart(new RecordingPart(part));
        }
        return machine;
    }

    private static void idle(LockMachine machine) throws InterruptedException {
        assertTrue("the machine is stuck", machine.awaitIdle(10_000));
    }

    private final class RecordingPart implements LockMachine.Part {
        private final String name;

        RecordingPart(String name) {
            this.name = name;
        }

        @Override
        public void close() {
            steps.add(name + " close");
        }

        @Override
        public void afterLock() {
            steps.add(name + " afterLock");
        }

        @Override
        public void open() {
            steps.add(name + " open");
        }
    }

    private final class FakeKey implements LockMachine.Key {
        volatile boolean passcode = true;
        volatile boolean open = true;
        private long opens;

        synchronized void openNow() {
            open = true;
            opens++;
        }

        @Override
        public boolean needsPasscode() {
            return passcode;
        }

        @Override
        public boolean isOpen() {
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
            steps.add("key gone");
            return true;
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
