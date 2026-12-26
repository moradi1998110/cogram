package org.telegram.cogram;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class UnlockTimingsTest {

    private final UnlockTimings timings = new UnlockTimings();
    private final Object load = new Object();
    private final Object other = new Object();

    @Test
    public void tellsHowLoadsEndedAndWhatStillLoads() {
        int run = timings.open(1000);
        timings.asked(load, 1000);
        timings.asked(other, 2000);
        timings.ended(load, UnlockTimings.DONE, 1500);
        String line = timings.report(run, 11000);
        assertTrue(line, line.startsWith("media 10 s after opening: loaded 1 (average 500, longest 500 ms)"));
        assertTrue(line, line.contains("still loading 1 (for up to 9000 ms, asked before opening 0)"));
    }

    @Test
    public void aLoadEndsOnce() {
        int run = timings.open(0);
        timings.asked(load, 0);
        timings.ended(load, UnlockTimings.CANCELLED, 10);
        timings.ended(load, UnlockTimings.FAILED, 20);
        String line = timings.report(run, 1000);
        assertTrue(line, line.contains("failed 0, cancelled 1, still loading 0;"));
    }

    @Test
    public void countsFailedLoadsByKindWhoAskedAndFile() {
        int run = timings.open(0);
        Object third = new Object();
        timings.asked(load, "photo of User", 7, 0);
        timings.asked(other, "photo of User", 7, 0);
        timings.asked(third, "story video of TL_storyItem", 9, 0);
        timings.noted(load, "DialogCell.onDraw");
        timings.ended(load, UnlockTimings.FAILED, 10);
        timings.ended(other, UnlockTimings.FAILED, 10);
        timings.ended(third, UnlockTimings.FAILED, 10);
        String line = timings.report(run, 1000);
        assertTrue(line, line.contains("failed files 2, failed by kind: photo of User 2, story video of TL_storyItem 1;"));
        assertTrue(line, line.contains("failed by who asked: DialogCell.onDraw 1;"));
    }

    @Test
    public void aLoadAskedWhileLockedIsStillToldOf() {
        timings.asked(load, 0);
        String line = timings.report(timings.open(5000), 6000);
        assertTrue(line, line.contains("still loading 1 (for up to 6000 ms, asked before opening 1)"));
    }

    @Test
    public void saysNothingWithoutNewsOrOnceLocked() {
        int first = timings.open(0);
        assertNull(timings.report(first, 1000));
        timings.asked(load, 1000);
        timings.ended(load, UnlockTimings.DONE, 1100);
        assertNotNull(timings.report(first, 2000));
        assertNull(timings.report(first, 3000));
        timings.asked(load, 3000);
        assertNotNull(timings.close(4000));
        assertNull(timings.report(first, 5000));
        int second = timings.open(6000);
        assertNull(timings.report(first, 7000));
        assertEquals(first + 1, second);
        assertNotNull(timings.report(second, 7000));
    }
}
