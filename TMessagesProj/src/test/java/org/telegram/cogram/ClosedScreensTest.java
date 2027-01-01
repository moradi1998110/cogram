package org.telegram.cogram;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class ClosedScreensTest {

    private static final long LATER = ClosedScreens.SETTLED_MS;

    private final ClosedScreens screens = new ClosedScreens();
    // Held here, as a leak would hold them.
    private final Object[] held = {new Object(), new Object(), new Object()};

    @Test
    public void tellsNothingLeftWithoutScreens() {
        assertEquals("0", screens.left(LATER));
    }

    @Test
    public void countsTheScreensLeftByName() {
        screens.add(held[0], "Chat", 0);
        screens.add(held[1], "view of Posts", 0);
        screens.add(held[2], "Chat", 0);
        assertEquals("3 (Chat 2, view of Posts 1)", screens.left(LATER));
    }

    @Test
    public void countsAScreenClosedAgainOnce() {
        screens.add(held[0], "Chat", 0);
        screens.add(held[0], "Chat", 0);
        assertEquals("1 (Chat 1)", screens.left(LATER));
    }

    @Test
    public void leavesAScreenJustClosedForTheNextLook() {
        screens.add(held[0], "Chat", 1);
        assertEquals("0", screens.left(LATER));
        assertEquals("1 (Chat 1)", screens.left(LATER + 1));
    }
}
