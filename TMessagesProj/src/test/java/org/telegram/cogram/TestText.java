package org.telegram.cogram;

import org.telegram.tgnet.TLRPC;

/** Small makers of text for the tests; the module is Java 8, which has no String.repeat. */
final class TestText {

    private TestText() {
    }

    static String repeat(String text, int times) {
        StringBuilder out = new StringBuilder(text.length() * times);
        for (int i = 0; i < times; i++) {
            out.append(text);
        }
        return out.toString();
    }

    static TLRPC.TL_textWithEntities telegram(String value) {
        TLRPC.TL_textWithEntities text = new TLRPC.TL_textWithEntities();
        text.text = value;
        return text;
    }
}
