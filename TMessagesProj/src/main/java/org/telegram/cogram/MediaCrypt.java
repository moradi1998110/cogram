package org.telegram.cogram;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Phogram's encrypted media file: a header of its own, then Tink's AES-GCM-HKDF streaming format, byte for byte.
 *
 * <pre>
 * [0, 256)   our header: "PGM1", version, 3 bytes zero, a random file id (16), two slots for the file's key
 * [256, 296) Tink's stream header: its length (40), a random salt (32), a random nonce prefix (7)
 * then       segments of 64 KiB (the first shorter by what comes before it), each AES-256-GCM with its own tag
 * </pre>
 *
 * Every file has a random key of its own, wrapped in a slot by {@link Keys} (with the content key while it is open,
 * sealed to its public key while it is shut). The segments' key is HKDF-SHA256(file key, salt, info = the header's first
 * 24 bytes), so a header changed anywhere there opens nothing. A segment's nonce is the prefix, its number and whether it
 * is the last, so segments cannot be reordered, moved between files, dropped from the end or added. Nothing is handed
 * back before its segment's tag is checked.
 *
 * A slot is rewritten (its key wrapped anew) without touching the segments: the other slot is written first with a
 * higher generation and synced, so a write cut short leaves the older one to open the file.
 *
 * Pure Java, so that the db-benchmark tool checks it, against Tink itself, on the emulators.
 */
final class MediaCrypt {

    /** Our header's length, which is Tink's firstSegmentOffset. */
    static final int OFFSET = 256;
    /** Tink's ciphertextSegmentSize. */
    static final int SEGMENT = 64 * 1024;
    static final int TAG = 16;
    static final int KEY = 32;
    private static final int NONCE_PREFIX = 7;
    private static final int NONCE = 12;
    /** Tink's header: its length, the salt and the nonce prefix. */
    static final int STREAM_HEADER = 1 + KEY + NONCE_PREFIX;
    static final int FIRST_PLAIN = SEGMENT - TAG - OFFSET - STREAM_HEADER;
    static final int PLAIN = SEGMENT - TAG;
    /** The smallest file there can be: both headers and an empty last segment. */
    static final int MIN_LENGTH = OFFSET + STREAM_HEADER + TAG;

    private static final byte[] MAGIC = {'P', 'G', 'M', '1'};
    private static final byte VERSION = 1;
    private static final int FILE_ID = 16;
    /** The bytes that make the segments' key; the file id is the last of them. */
    private static final int BOUND = MAGIC.length + 1 + 3 + FILE_ID;
    private static final int SLOT = 112;
    private static final int SLOT_HEADER = 4 + 1 + 2;
    private static final int SLOT_SPACE = SLOT - SLOT_HEADER;
    private static final byte[] KEY_CONTEXT = "phogram-media-key-1".getBytes(StandardCharsets.UTF_8);

    static final byte MODE_SYMMETRIC = 1;
    static final byte MODE_SEALED = 2;

    private static final SecureRandom RANDOM = new SecureRandom();

    private MediaCrypt() {
    }

    /** Wraps and unwraps a file's key. */
    interface Keys {
        /** The key wrapped for this context, with its mode first; null where it cannot be: nothing is written then. */
        byte[] wrap(byte[] fileKey, byte[] context);

        /** The key a slot holds; fails for another context, changed bytes, or a key that is shut. */
        byte[] unwrap(byte mode, byte[] wrapped, byte[] context) throws GeneralSecurityException;
    }

    /** Whether the file is in this format; says nothing yet of whether it opens. Never throws. */
    static boolean isEncrypted(File file) {
        if (file == null || file.length() < MIN_LENGTH) {
            return false;
        }
        try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
            byte[] head = new byte[MAGIC.length + 1];
            input.readFully(head);
            return startsRight(head);
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean startsRight(byte[] head) {
        for (int i = 0; i < MAGIC.length; i++) {
            if (head[i] != MAGIC[i]) {
                return false;
            }
        }
        return head[MAGIC.length] == VERSION;
    }

    /** The plaintext's length for a file of this length, or -1 where no file of ours is that long. */
    static long plainLength(long fileLength) {
        if (fileLength < MIN_LENGTH) {
            return -1;
        }
        long segments = (fileLength + SEGMENT - 1) / SEGMENT;
        long last = fileLength - (segments - 1) * SEGMENT;
        if (segments > 1 && last < TAG) {
            return -1;
        }
        return fileLength - OFFSET - STREAM_HEADER - segments * TAG;
    }

    /** The key's slot that a reading would use: the mode it was wrapped with, or 0 where none is readable. */
    static byte activeMode(File file) {
        try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
            byte[] header = new byte[OFFSET];
            input.readFully(header);
            if (!startsRight(header)) {
                return 0;
            }
            int[] order = slotOrder(header);
            return order.length == 0 ? 0 : header[slotAt(order[0]) + 4];
        } catch (IOException e) {
            return 0;
        }
    }

    // ---- writing ----

    /**
     * Encrypts what is written to it into {@code out}, under a new key wrapped for {@code name}; closing it writes the
     * last segment. Fails at once where the key cannot be wrapped, before anything is written.
     */
    static final class Writer extends OutputStream {
        private final OutputStream out;
        private final Cipher cipher;
        private final SecretKeySpec segmentKey;
        private final byte[] prefix;
        private byte[] plain = new byte[FIRST_PLAIN];
        private int held;
        private final byte[] sealed = new byte[SEGMENT];
        private int segment;
        private boolean closed;

        Writer(OutputStream out, Keys keys, String name) throws IOException {
            this(out, null, randomBytes(KEY), keys, name);
        }

        /** With a header and key given, for the db-benchmark tool's check against Tink. */
        static Writer withHeader(OutputStream out, byte[] header, byte[] fileKey) throws IOException {
            return new Writer(out, header.clone(), fileKey.clone(), null, null);
        }

        private Writer(OutputStream out, byte[] header, byte[] fileKey, Keys keys, String name) throws IOException {
            this.out = out;
            try {
                if (header == null) {
                    header = newHeader(randomBytes(FILE_ID), fileKey, keys, name);
                }
                byte[] salt = randomBytes(KEY);
                prefix = randomBytes(NONCE_PREFIX);
                byte[] derived = hkdf(fileKey, salt, Arrays.copyOf(header, BOUND));
                segmentKey = new SecretKeySpec(derived, "AES");
                wipe(derived);
                cipher = Cipher.getInstance("AES/GCM/NoPadding");
                out.write(header);
                out.write(STREAM_HEADER);
                out.write(salt);
                out.write(prefix);
            } catch (GeneralSecurityException e) {
                throw new IOException("not encrypted: " + e.getClass().getSimpleName(), e);
            } finally {
                wipe(fileKey);
            }
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[]{(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            if (closed) {
                throw new IOException("closed");
            }
            while (len > 0) {
                if (held == plain.length) {
                    // More comes, so the held segment is not the last.
                    flushSegment(false);
                }
                int taken = Math.min(len, plain.length - held);
                System.arraycopy(b, off, plain, held, taken);
                held += taken;
                off += taken;
                len -= taken;
            }
        }

        private void flushSegment(boolean last) throws IOException {
            try {
                cipher.init(Cipher.ENCRYPT_MODE, segmentKey, new GCMParameterSpec(TAG * 8, nonce(prefix, segment, last)));
                int length = cipher.doFinal(plain, 0, held, sealed, 0);
                out.write(sealed, 0, length);
            } catch (GeneralSecurityException e) {
                throw new IOException("not encrypted: " + e.getClass().getSimpleName(), e);
            }
            segment++;
            Arrays.fill(plain, 0, held, (byte) 0);
            held = 0;
            if (plain.length != PLAIN) {
                plain = new byte[PLAIN];
            }
        }

        @Override
        public void flush() throws IOException {
            out.flush();
        }

        /** Writes the last segment, which may be empty; the file is whole only after this. */
        @Override
        public void close() throws IOException {
            if (closed) {
                return;
            }
            closed = true;
            try {
                flushSegment(true);
            } finally {
                Arrays.fill(plain, (byte) 0);
                out.close();
            }
        }
    }

    /** A header for a new file: magic, version, file id, and the key in the first slot; the second slot empty. */
    static byte[] newHeader(byte[] fileId, byte[] fileKey, Keys keys, String name) throws GeneralSecurityException {
        byte[] header = new byte[OFFSET];
        System.arraycopy(MAGIC, 0, header, 0, MAGIC.length);
        header[MAGIC.length] = VERSION;
        System.arraycopy(fileId, 0, header, BOUND - FILE_ID, FILE_ID);
        writeSlot(header, 0, 1, keys.wrap(fileKey, keyContext(fileId, name)));
        return header;
    }

    /** What Tink calls the associated data: the header's bytes the segments' key is made from. */
    static byte[] associatedData(byte[] header) {
        return Arrays.copyOf(header, BOUND);
    }

    private static void writeSlot(byte[] header, int slot, int generation, byte[] wrapped) throws GeneralSecurityException {
        if (wrapped == null || wrapped.length < 2 || wrapped.length - 1 > SLOT_SPACE) {
            throw new GeneralSecurityException("the key was not wrapped");
        }
        int at = slotAt(slot);
        ByteBuffer.wrap(header, at, SLOT_HEADER).putInt(generation).put(wrapped[0]).putShort((short) (wrapped.length - 1));
        Arrays.fill(header, at + SLOT_HEADER, at + SLOT, (byte) 0);
        System.arraycopy(wrapped, 1, header, at + SLOT_HEADER, wrapped.length - 1);
    }

    private static int slotAt(int slot) {
        return BOUND + slot * SLOT;
    }

    /** Slots holding a key, newest first. */
    private static int[] slotOrder(byte[] header) {
        long first = generation(header, 0);
        long second = generation(header, 1);
        if (first <= 0 && second <= 0) {
            return new int[0];
        }
        if (first <= 0) {
            return new int[]{1};
        }
        if (second <= 0) {
            return new int[]{0};
        }
        return second > first ? new int[]{1, 0} : new int[]{0, 1};
    }

    private static long generation(byte[] header, int slot) {
        return ByteBuffer.wrap(header, slotAt(slot), 4).getInt() & 0xffffffffL;
    }

    private static byte[] keyContext(byte[] fileId, String name) {
        byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
        byte[] context = new byte[KEY_CONTEXT.length + FILE_ID + nameBytes.length];
        System.arraycopy(KEY_CONTEXT, 0, context, 0, KEY_CONTEXT.length);
        System.arraycopy(fileId, 0, context, KEY_CONTEXT.length, FILE_ID);
        System.arraycopy(nameBytes, 0, context, KEY_CONTEXT.length + FILE_ID, nameBytes.length);
        return context;
    }

    /** The file's key from its newest slot that opens, the older one where the newest does not (a write cut short). */
    private static byte[] unwrapKey(byte[] header, Keys keys, String name) throws GeneralSecurityException {
        byte[] context = keyContext(Arrays.copyOfRange(header, BOUND - FILE_ID, BOUND), name);
        GeneralSecurityException failure = new GeneralSecurityException("no key");
        for (int slot : slotOrder(header)) {
            int at = slotAt(slot);
            byte mode = header[at + 4];
            int length = ByteBuffer.wrap(header, at + 5, 2).getShort() & 0xffff;
            if (length == 0 || length > SLOT_SPACE) {
                continue;
            }
            try {
                byte[] key = keys.unwrap(mode, Arrays.copyOfRange(header, at + SLOT_HEADER, at + SLOT_HEADER + length), context);
                if (key != null && key.length == KEY) {
                    return key;
                }
            } catch (GeneralSecurityException e) {
                failure = e;
            }
        }
        throw failure;
    }

    /**
     * Wraps the file's key anew with {@code keys} (sealed to symmetric once the content key opens), leaving the segments
     * as they are. False where the key does not open or cannot be wrapped; the file stays as it was then.
     */
    static boolean rewrap(File file, Keys keys, String name) throws IOException {
        try (RandomAccessFile io = new RandomAccessFile(file, "rw")) {
            byte[] header = new byte[OFFSET];
            io.readFully(header);
            if (!startsRight(header)) {
                return false;
            }
            int[] order = slotOrder(header);
            if (order.length == 0) {
                return false;
            }
            byte[] fileKey;
            try {
                fileKey = unwrapKey(header, keys, name);
            } catch (GeneralSecurityException e) {
                return false;
            }
            try {
                int target = 1 - order[0];
                long next = Math.max(generation(header, 0), generation(header, 1)) + 1;
                if (next > 0xffffffffL) {
                    return false;
                }
                byte[] fileId = Arrays.copyOfRange(header, BOUND - FILE_ID, BOUND);
                writeSlot(header, target, (int) next, keys.wrap(fileKey, keyContext(fileId, name)));
                io.seek(slotAt(target));
                io.write(header, slotAt(target), SLOT);
                // On the disk before anything counts on it.
                io.getFD().sync();
                return true;
            } catch (GeneralSecurityException e) {
                return false;
            } finally {
                wipe(fileKey);
            }
        }
    }

    // ---- reading ----

    /**
     * Reads a file of ours from any position; each segment is checked before any of it is handed back. Safe to share
     * between threads. Throws on opening where the key does not open, and on reading where the file was changed.
     */
    static final class Reader implements Closeable {
        private final RandomAccessFile input;
        private final long fileLength;
        private final long length;
        private final long segments;
        private final Cipher cipher;
        private final SecretKeySpec segmentKey;
        private final byte[] prefix;
        private final byte[] sealed = new byte[SEGMENT];
        private final byte[] plain = new byte[PLAIN];
        private long current = -1;
        private int currentLength;
        private boolean closed;

        Reader(File file, Keys keys, String name) throws IOException {
            input = new RandomAccessFile(file, "r");
            try {
                fileLength = input.length();
                length = plainLength(fileLength);
                if (length < 0) {
                    throw new IOException("not a whole file");
                }
                segments = (fileLength + SEGMENT - 1) / SEGMENT;
                byte[] header = new byte[OFFSET + STREAM_HEADER];
                input.readFully(header);
                if (!startsRight(header) || header[OFFSET] != STREAM_HEADER) {
                    throw new IOException("not in this format");
                }
                byte[] salt = Arrays.copyOfRange(header, OFFSET + 1, OFFSET + 1 + KEY);
                prefix = Arrays.copyOfRange(header, OFFSET + 1 + KEY, OFFSET + STREAM_HEADER);
                byte[] fileKey = unwrapKey(header, keys, name);
                try {
                    byte[] derived = hkdf(fileKey, salt, Arrays.copyOf(header, BOUND));
                    segmentKey = new SecretKeySpec(derived, "AES");
                    wipe(derived);
                } finally {
                    wipe(fileKey);
                }
                cipher = Cipher.getInstance("AES/GCM/NoPadding");
            } catch (GeneralSecurityException e) {
                input.close();
                throw new IOException("does not open: " + e.getClass().getSimpleName(), e);
            } catch (IOException | RuntimeException e) {
                input.close();
                throw e;
            }
        }

        /** The plaintext's length. */
        long length() {
            return length;
        }

        /** Up to {@code len} bytes from {@code position}; -1 at the end. */
        synchronized int read(long position, byte[] b, int off, int len) throws IOException {
            if (closed) {
                throw new IOException("closed");
            }
            if (position < 0 || len < 0 || off < 0 || off + len > b.length) {
                throw new IndexOutOfBoundsException();
            }
            if (position >= length) {
                return -1;
            }
            if (len == 0) {
                return 0;
            }
            long index;
            int within;
            if (position < FIRST_PLAIN) {
                index = 0;
                within = (int) position;
            } else {
                index = 1 + (position - FIRST_PLAIN) / PLAIN;
                within = (int) ((position - FIRST_PLAIN) % PLAIN);
            }
            open(index);
            int taken = Math.min(len, currentLength - within);
            System.arraycopy(plain, within, b, off, taken);
            return taken;
        }

        private void open(long index) throws IOException {
            if (index == current) {
                return;
            }
            current = -1;
            long start = index == 0 ? OFFSET + STREAM_HEADER : index * SEGMENT;
            long end = Math.min((index + 1) * SEGMENT, fileLength);
            int size = (int) (end - start);
            input.seek(start);
            input.readFully(sealed, 0, size);
            try {
                cipher.init(Cipher.DECRYPT_MODE, segmentKey,
                        new GCMParameterSpec(TAG * 8, nonce(prefix, index, index == segments - 1)));
                currentLength = cipher.doFinal(sealed, 0, size, plain, 0);
            } catch (AEADBadTagException e) {
                throw new IOException("a part of the file was changed");
            } catch (GeneralSecurityException e) {
                throw new IOException("not read: " + e.getClass().getSimpleName(), e);
            }
            current = index;
        }

        @Override
        public synchronized void close() throws IOException {
            if (closed) {
                return;
            }
            closed = true;
            Arrays.fill(plain, (byte) 0);
            current = -1;
            input.close();
        }

        /** An input stream from the start, for readers that take one; closing it closes this reader. */
        InputStream stream() {
            return new InputStream() {
                private long position;

                @Override
                public int read() throws IOException {
                    byte[] one = new byte[1];
                    int read = read(one, 0, 1);
                    return read <= 0 ? -1 : one[0] & 0xff;
                }

                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    int read = Reader.this.read(position, b, off, len);
                    if (read > 0) {
                        position += read;
                    }
                    return read;
                }

                @Override
                public long skip(long n) {
                    long skipped = Math.max(0, Math.min(n, length - position));
                    position += skipped;
                    return skipped;
                }

                @Override
                public int available() {
                    return (int) Math.min(Integer.MAX_VALUE, length - position);
                }

                @Override
                public void close() throws IOException {
                    Reader.this.close();
                }
            };
        }
    }

    // ---- primitives ----

    private static byte[] nonce(byte[] prefix, long segment, boolean last) {
        ByteBuffer nonce = ByteBuffer.allocate(NONCE);
        nonce.put(prefix);
        nonce.putInt((int) segment);
        nonce.put((byte) (last ? 1 : 0));
        return nonce.array();
    }

    /** RFC 5869 with HMAC-SHA256, for 32 bytes: as Tink makes a stream's key. */
    static byte[] hkdf(byte[] ikm, byte[] salt, byte[] info) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(salt, "HmacSHA256"));
        byte[] prk = mac.doFinal(ikm);
        try {
            mac.init(new SecretKeySpec(prk, "HmacSHA256"));
            mac.update(info);
            mac.update((byte) 1);
            return Arrays.copyOf(mac.doFinal(), KEY);
        } finally {
            wipe(prk);
        }
    }

    static byte[] randomBytes(int length) {
        byte[] bytes = new byte[length];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    static void wipe(byte[] bytes) {
        if (bytes != null) {
            Arrays.fill(bytes, (byte) 0);
        }
    }
}
