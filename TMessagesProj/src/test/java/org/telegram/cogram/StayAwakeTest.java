package org.telegram.cogram;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Before;
import org.junit.Test;

public class StayAwakeTest {

    private static final long DURATION = 180_000;

    private final StayAwake awake = new StayAwake();

    @Before
    public void starts() {
        awake.touched(0);
    }

    @Test
    public void staysOnWhileTheVideoPlays() {
        for (long at = 0; at <= DURATION; at += 200) {
            assertTrue(awake.isOn(true, at, DURATION, at));
        }
    }

    @Test
    public void letsGoWhilePaused() {
        assertFalse(awake.isOn(false, 1_000, DURATION, 1_000));
        assertTrue(awake.isOn(true, 1_000, DURATION, 2_000));
    }

    @Test
    public void letsGoOnceTheVideoWentRound() {
        assertTrue(awake.isOn(true, DURATION - 100, DURATION, DURATION));
        assertFalse(awake.isOn(true, 100, DURATION, DURATION + 200));
        assertFalse(awake.isOn(true, 50_000, DURATION, DURATION + 50_000));
    }

    @Test
    public void staysOnAgainOnceTouched() {
        awake.isOn(true, DURATION - 100, DURATION, DURATION);
        awake.isOn(true, 100, DURATION, DURATION + 200);
        awake.touched(DURATION + 300);
        assertTrue(awake.isOn(true, 400, DURATION, DURATION + 400));
    }

    @Test
    public void draggedBackIsNotTakenForGoingRound() {
        awake.isOn(true, DURATION - 100, DURATION, 1_000);
        awake.touched(1_100);
        assertTrue(awake.isOn(true, 0, DURATION, 1_200));
    }

    @Test
    public void doesNotWaitForeverForADownload() {
        long end = DURATION + StayAwake.PATIENCE_MS;
        assertTrue(awake.isOn(true, 5_000, DURATION, end - 1));
        assertFalse(awake.isOn(true, 5_000, DURATION, end));
    }

    @Test
    public void anUnknownLengthStillLetsGo() {
        assertTrue(awake.isOn(true, 5_000, -1, StayAwake.PATIENCE_MS - 1));
        assertFalse(awake.isOn(true, 5_000, -1, StayAwake.PATIENCE_MS));
    }
}
