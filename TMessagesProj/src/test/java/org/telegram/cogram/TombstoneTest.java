package org.telegram.cogram;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

public class TombstoneTest {

    @Test
    public void describesTheCrashingThread() {
        Message signal = new Message().text(2, "SIGSEGV").text(4, "SEGV_MAPERR").number(9, 0x10);
        Message frame = new Message().number(1, 0x1234).text(4, "crash").number(5, 8).text(6, "/data/app/lib/libtest.so");
        Message bare = new Message().number(1, 0xff).text(6, "libc.so");
        byte[] tombstone = new Message()
                .number(6, 42)
                .message(10, signal)
                .text(14, "it broke")
                .message(15, new Message().text(1, "null pointer dereference"))
                .message(16, new Message().number(1, 7).message(2, new Message().text(2, "other")))
                .message(16, new Message().number(1, 42).message(2, new Message().text(2, "main").message(4, frame).message(4, bare)))
                .bytes();
        assertEquals("SIGSEGV SEGV_MAPERR fault addr 0x10 \n"
                + "Abort message: it broke\n"
                + "Cause: null pointer dereference\n"
                + "\n== Crashing thread 42 ==\n"
                + "name: main\n"
                + "#00 pc 0000000000001234 libtest.so (crash+8)\n"
                + "#01 pc 00000000000000ff libc.so\n", Tombstone.describeCrash(tombstone));
    }

    @Test
    public void listsNoMoreThanFortyFrames() {
        Message thread = new Message();
        for (int i = 0; i < 41; i++) {
            thread.message(4, new Message().number(1, i));
        }
        String report = Tombstone.describeCrash(new Message().number(6, 1)
                .message(16, new Message().number(1, 1).message(2, thread)).bytes());
        assertTrue(report.contains("#39 "));
        assertFalse(report.contains("#40 "));
    }

    @Test
    public void saysWhenTheThreadIsMissing() {
        assertEquals("\n== Crashing thread -1 ==\nnot found\n", Tombstone.describeCrash(new byte[0]));
        assertTrue(Tombstone.describeCrash(new Message().number(6, 42).bytes()).endsWith("not found\n"));
    }

    /** The crash report catches these and says the tombstone is unreadable. */
    @Test
    public void damagedTombstonesFailWithARuntimeException() {
        byte[] whole = new Message().number(6, 42).text(14, "it broke").bytes();
        assertThrows(RuntimeException.class, () -> Tombstone.describeCrash(Arrays.copyOf(whole, whole.length - 1)));
        assertThrows(RuntimeException.class, () -> Tombstone.describeCrash(new byte[]{(byte) 0x80}));
        // Wire type 3, which tombstones do not use.
        assertThrows(IllegalArgumentException.class, () -> Tombstone.describeCrash(new byte[]{0x0b}));
        byte[] endless = new byte[11];
        Arrays.fill(endless, (byte) 0xff);
        assertThrows(IllegalArgumentException.class, () -> Tombstone.describeCrash(endless));
    }

    /** Writes the few protobuf fields a tombstone has. */
    private static final class Message {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();

        Message number(int field, long value) {
            varint(field << 3);
            varint(value);
            return this;
        }

        Message text(int field, String value) {
            return bytes(field, value.getBytes(StandardCharsets.UTF_8));
        }

        Message message(int field, Message value) {
            return bytes(field, value.bytes());
        }

        private Message bytes(int field, byte[] value) {
            varint(field << 3 | 2);
            varint(value.length);
            out.write(value, 0, value.length);
            return this;
        }

        byte[] bytes() {
            return out.toByteArray();
        }

        private void varint(long value) {
            while ((value & ~0x7fL) != 0) {
                out.write((int) (value & 0x7f | 0x80));
                value >>>= 7;
            }
            out.write((int) value);
        }
    }
}
