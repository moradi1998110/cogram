package de.gultsch.common;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class PatternsTest {

    private static final int LONG = 65_000;

    @Test
    public void matchesUris() {
        assertTrue(Patterns.URI_GEO.matcher("geo:33.3,44.4?q=33.3,44.4(Baghdad)").matches());
        assertTrue(Patterns.URI_GENERIC.matcher("https://example.com/a_(b)_(c)d").matches());
        assertFalse(Patterns.URI_GENERIC.matcher("https://example.com/a(b").matches());
        assertFalse(Patterns.URI_GEO.matcher("geo:").matches());
    }

    @Test
    public void matchesPhoneNumbers() {
        assertTrue(Patterns.URI_TEL.matcher("tel:+964-770.123/4567").matches());
        assertTrue(Patterns.URI_TEL.matcher("tel:123;ext=4").matches());
        assertFalse(Patterns.URI_TEL.matcher("tel:12--3").matches());
        assertFalse(Patterns.URI_TEL.matcher("tel:123-").matches());
    }

    @Test
    public void findsUriInText() {
        final var matcher = Patterns.URIS_GENERIC_IN_TEXT.matcher("see https://example.com/a(b)c.");
        assertTrue(matcher.find());
        assertEquals("https://example.com/a(b)c", matcher.group());
    }

    @Test(timeout = 5_000)
    public void rejectsLongTextQuickly() {
        assertFalse(Patterns.URI_GEO.matcher("geo:" + "a".repeat(LONG) + "\"").matches());
        assertFalse(Patterns.URI_TEL.matcher("tel:" + "1".repeat(500) + "a").matches());
    }

    @Test
    public void rejectsUriOverLimit() {
        assertNull(MiniUri.getOrNull("geo:1,1?q=" + "a".repeat(MiniUri.MAX_LENGTH)));
    }
}
