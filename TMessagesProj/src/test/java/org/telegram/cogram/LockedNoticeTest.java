package org.telegram.cogram;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Map;
import java.util.Set;

public class LockedNoticeTest {

    private static boolean hasNews(Map<String, Integer> before, Map<String, Integer> now, String... muted) {
        return LockedNotice.hasNews(before, now, Set.of(muted)::contains);
    }

    @Test
    public void aMessageInAMutedChatIsNoNews() {
        assertTrue(hasNews(Map.of(), Map.of("friend", 1)));
        assertFalse(hasNews(Map.of(), Map.of("group", 1), "group"));
        assertTrue(hasNews(Map.of("group", 4), Map.of("group", 5, "friend", 1), "group"));
    }

    @Test
    public void whatWasToldBeforeIsNoNews() {
        assertFalse(hasNews(Map.of("friend", 2), Map.of("friend", 2)));
        assertFalse(hasNews(Map.of("friend", 2), Map.of("friend", 1)));
        // A chat read on another device does not hide a message in another chat.
        assertTrue(hasNews(Map.of("friend", 3), Map.of("other", 1)));
    }
}
