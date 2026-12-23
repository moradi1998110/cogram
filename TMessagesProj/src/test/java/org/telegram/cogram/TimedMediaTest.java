package org.telegram.cogram;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class TimedMediaTest {

    private static final int WEEK = 7 * 24 * 3600;

    @Test
    public void readsWhatItWrites() {
        check(1, "");
        check(WEEK, "caption");
        check(TimedMedia.VIEW_ONCE, "two\nlines");
        check(30, "[timed:other|5]");
    }

    private static void check(int seconds, String caption) {
        TimedMedia.Marker marker = TimedMedia.parse(TimedMedia.markerBody("file-1", seconds, caption));
        assertNotNull(marker);
        assertEquals("file-1", marker.file);
        assertEquals(seconds, marker.seconds);
        assertEquals(caption, marker.caption);
    }

    @Test
    public void refusesTimesOutsideTheLimits() {
        assertNull(TimedMedia.parse("[timed:f|0]"));
        assertNotNull(TimedMedia.parse("[timed:f|" + WEEK + "]"));
        assertNull(TimedMedia.parse("[timed:f|" + (WEEK + 1) + "]"));
        assertNull(TimedMedia.parse("[timed:f|2147483646]"));
        assertNotNull(TimedMedia.parse("[timed:f|2147483647]"));
        assertNull(TimedMedia.parse("[timed:f|2147483648]"));
        assertNull(TimedMedia.parse("[timed:f|9999999999]"));
        assertNull(TimedMedia.parse("[timed:f|10000000000]"));
        assertNull(TimedMedia.parse("[timed:f|-1]"));
    }

    @Test
    public void readsOnlyAWholeLastLine() {
        assertNull(TimedMedia.parse(null));
        assertNull(TimedMedia.parse(""));
        assertNull(TimedMedia.parse("[timed:f|5]\nmore"));
        assertNull(TimedMedia.parse("[timed:f|5]\n"));
        assertNull(TimedMedia.parse("text [timed:f|5]"));
        assertNull(TimedMedia.parse("[timed:f|5] text"));
    }

    @Test
    public void refusesFileNamesThatCannotBeIds() {
        assertNull(TimedMedia.parse("[timed:|5]"));
        assertNull(TimedMedia.parse("[timed:a b|5]"));
        assertNull(TimedMedia.parse("[timed:a]b|5]"));
        assertNotNull(TimedMedia.parse("[timed:" + TestText.repeat("a", 128) + "|5]"));
        assertNull(TimedMedia.parse("[timed:" + TestText.repeat("a", 129) + "|5]"));
    }

    @Test
    public void keepsAFileJustPastItsTime() {
        assertTrue(TimedMedia.isValid(TimedMedia.VIEW_ONCE));
        assertFalse(TimedMedia.isValid(-1));
        assertEquals(15_000, TimedMedia.keepAfterOpenedMs(10));
        assertEquals(120_000, TimedMedia.keepAfterOpenedMs(TimedMedia.VIEW_ONCE));
        // In long arithmetic, or a week would turn negative.
        assertEquals(WEEK * 1000L + 5_000, TimedMedia.keepAfterOpenedMs(WEEK));
    }
}
