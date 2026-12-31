package org.telegram.cogram;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class RetryLaterTest {

    private final RetryLater failures = new RetryLater();

    @Test
    public void whatNeverFailedIsTried() {
        assertFalse(failures.tooSoon("a", 0));
    }

    @Test
    public void waitsLongerAfterEachFailureUpToTheLongest() {
        assertEquals(2_000, failures.failed("a", false, 0));
        assertEquals(4_000, failures.failed("a", false, 0));
        assertEquals(8_000, failures.failed("a", false, 0));
        for (int i = 0; i < 100; i++) {
            failures.failed("a", false, 0);
        }
        assertEquals(RetryLater.LONGEST_MS, failures.failed("a", false, 0));
    }

    @Test
    public void isTriedAgainOnceItsWaitIsOver() {
        long wait = failures.failed("a", false, 1_000);
        assertTrue(failures.tooSoon("a", 1_000 + wait - 1));
        assertFalse(failures.tooSoon("a", 1_000 + wait));
        assertFalse(failures.tooSoon("b", 1_000));
    }

    @Test
    public void waitsLongForWhatTheServerRefused() {
        assertEquals(RetryLater.REFUSED_MS, failures.failed("a", true, 0));
    }

    @Test
    public void startsOverOnceItWorked() {
        failures.failed("a", false, 0);
        failures.failed("a", false, 0);
        failures.worked("a");
        assertFalse(failures.tooSoon("a", 0));
        assertEquals(RetryLater.FIRST_MS, failures.failed("a", false, 0));
    }

    @Test
    public void keepsOnlySoMany() {
        for (int i = 0; i <= RetryLater.MOST_KEPT; i++) {
            failures.failed("file " + i, true, 0);
        }
        assertFalse(failures.tooSoon("file 0", 1));
        assertTrue(failures.tooSoon("file 1", 1));
    }

    @Test
    public void saysWhatFailedUntilItWorks() {
        RetryLater later = new RetryLater();
        assertFalse(later.isFailed("a"));
        long wait = later.failed("a", false, 0);
        assertFalse(later.tooSoon("a", wait));
        assertTrue(later.isFailed("a"));
        later.worked("a");
        assertFalse(later.isFailed("a"));
    }
}
