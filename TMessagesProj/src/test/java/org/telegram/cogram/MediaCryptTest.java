package org.telegram.cogram;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Random;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** The format's own rules. Tools/db-benchmark checks it against Tink itself, on emulators. */
public class MediaCryptTest {

    private static final String NAME = "photo.jpg";
    private static final int FIRST = MediaCrypt.FIRST_PLAIN;
    private static final int PLAIN = MediaCrypt.PLAIN;
    private static final int SEGMENT = MediaCrypt.SEGMENT;

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();
    private final TestKeys keys = new TestKeys(1, MediaCrypt.MODE_SYMMETRIC);

    @Test
    public void readsWhatItWritesAtEverySegmentBoundary() throws IOException {
        int[] lengths = {0, 1, FIRST - 1, FIRST, FIRST + 1, FIRST + PLAIN - 1, FIRST + PLAIN, FIRST + PLAIN + 1,
                FIRST + 3 * PLAIN + 5};
        for (int length : lengths) {
            byte[] plain = bytes(length);
            File file = write(plain);
            assertTrue(MediaCrypt.isEncrypted(file));
            assertEquals("length " + length, length, MediaCrypt.plainLength(file.length()));
            assertArrayEquals("length " + length, plain, read(file, keys, NAME));
        }
    }

    @Test
    public void readsTheSameWhateverThePiecesWritten() throws IOException {
        byte[] plain = bytes(FIRST + PLAIN + 100);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (MediaCrypt.Writer writer = new MediaCrypt.Writer(out, keys, NAME)) {
            writer.write(plain[0]);
            for (int at = 1; at < plain.length; at += 7777) {
                writer.write(plain, at, Math.min(7777, plain.length - at));
            }
        }
        assertArrayEquals(plain, read(file(out.toByteArray()), keys, NAME));
    }

    @Test
    public void readsFromAnyPosition() throws IOException {
        byte[] plain = bytes(FIRST + 2 * PLAIN + 10);
        try (MediaCrypt.Reader reader = new MediaCrypt.Reader(write(plain), keys, NAME)) {
            assertEquals(plain.length, reader.length());
            byte[] piece = new byte[100];
            // Backwards too, as a video player seeks.
            for (int position : new int[]{plain.length - 1, FIRST + PLAIN, FIRST + PLAIN - 1, FIRST, FIRST - 1, 0}) {
                int read = reader.read(position, piece, 0, piece.length);
                assertTrue(read > 0);
                assertArrayEquals("position " + position, Arrays.copyOfRange(plain, position, position + read),
                        Arrays.copyOf(piece, read));
            }
            assertEquals(-1, reader.read(plain.length, piece, 0, 1));
            assertEquals(0, reader.read(0, piece, 0, 0));
            assertThrows(IndexOutOfBoundsException.class, () -> reader.read(-1, piece, 0, 1));
            assertThrows(IndexOutOfBoundsException.class, () -> reader.read(0, piece, 1, piece.length));
        }
    }

    @Test
    public void streamsAndSkips() throws IOException {
        byte[] plain = bytes(FIRST + 50);
        try (InputStream stream = new MediaCrypt.Reader(write(plain), keys, NAME).stream()) {
            assertEquals(plain.length, stream.available());
            assertEquals(plain[0] & 0xff, stream.read());
            assertEquals(FIRST, stream.skip(FIRST));
            assertEquals(plain[FIRST + 1] & 0xff, stream.read());
            assertEquals(48, stream.skip(1000));
            assertEquals(-1, stream.read());
        }
    }

    @Test
    public void aChangedByteAnywhereItCountsIsRefused() throws IOException {
        byte[] whole = Files.readAllBytes(write(bytes(100)).toPath());
        int[] places = {
                // The magic and the version.
                0, 4,
                // What the segments' key is bound to: the reserved bytes and the file id.
                5, 8, 23,
                // The slot's mode and wrapped key.
                28, 31, 50,
                // Tink's header: its length, the salt and the nonce prefix.
                MediaCrypt.OFFSET, MediaCrypt.OFFSET + 1, MediaCrypt.OFFSET + 33,
                // The content and its tag.
                MediaCrypt.OFFSET + MediaCrypt.STREAM_HEADER, whole.length - MediaCrypt.TAG, whole.length - 1,
        };
        for (int place : places) {
            byte[] changed = whole.clone();
            changed[place] ^= 1;
            assertRefused("byte " + place, file(changed), keys, NAME);
        }
    }

    @Test
    public void aFileCutOrAddedToIsRefused() throws IOException {
        byte[] whole = Files.readAllBytes(write(bytes(FIRST + 2 * PLAIN)).toPath());
        assertRefused("one segment left", file(Arrays.copyOf(whole, SEGMENT)), keys, NAME);
        assertRefused("two segments left", file(Arrays.copyOf(whole, 2 * SEGMENT)), keys, NAME);
        assertRefused("cut within a segment", file(Arrays.copyOf(whole, 2 * SEGMENT + 500)), keys, NAME);
        assertRefused("added to", file(Arrays.copyOf(whole, whole.length + 500)), keys, NAME);
    }

    @Test
    public void swappedSegmentsAreRefused() throws IOException {
        byte[] whole = Files.readAllBytes(write(bytes(FIRST + 3 * PLAIN)).toPath());
        byte[] swapped = whole.clone();
        System.arraycopy(whole, SEGMENT, swapped, 2 * SEGMENT, SEGMENT);
        System.arraycopy(whole, 2 * SEGMENT, swapped, SEGMENT, SEGMENT);
        assertRefused("swapped", file(swapped), keys, NAME);
    }

    @Test
    public void anotherNameOrKeyOpensNothing() throws IOException {
        File file = write(bytes(10));
        assertRefused("another name", file, keys, "other.jpg");
        assertRefused("another key", file, new TestKeys(2, MediaCrypt.MODE_SYMMETRIC), NAME);
    }

    @Test
    public void nothingIsWrittenWhereTheKeyCannotBeWrapped() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        MediaCrypt.Keys shut = new TestKeys(1, MediaCrypt.MODE_SYMMETRIC) {
            @Override
            public byte[] wrap(byte[] fileKey, byte[] context) {
                return null;
            }
        };
        assertThrows(IOException.class, () -> new MediaCrypt.Writer(out, shut, NAME));
        assertEquals(0, out.size());
    }

    @Test
    public void aClosedWriterTakesNoMore() throws IOException {
        MediaCrypt.Writer writer = new MediaCrypt.Writer(new ByteArrayOutputStream(), keys, NAME);
        writer.close();
        writer.close();
        assertThrows(IOException.class, () -> writer.write(1));
    }

    @Test
    public void rewrappingChangesTheKeysWrapOnly() throws IOException {
        byte[] plain = bytes(FIRST + 5);
        File file = write(plain, new TestKeys(1, MediaCrypt.MODE_SEALED));
        byte[] before = Files.readAllBytes(file.toPath());
        assertEquals(MediaCrypt.MODE_SEALED, MediaCrypt.activeMode(file));

        assertTrue(MediaCrypt.rewrap(file, keys, NAME));
        assertEquals(MediaCrypt.MODE_SYMMETRIC, MediaCrypt.activeMode(file));
        byte[] after = Files.readAllBytes(file.toPath());
        assertArrayEquals(segments(before), segments(after));
        assertArrayEquals(plain, read(file, keys, NAME));

        // A write of the second slot cut short leaves the first to open the file: here its wrapped key is damaged.
        after[24 + 112 + 7 + 20] ^= 1;
        assertArrayEquals(plain, read(file(after), keys, NAME));

        assertTrue(MediaCrypt.rewrap(file, keys, NAME));
        assertArrayEquals(plain, read(file, keys, NAME));
    }

    @Test
    public void aRewrapThatCannotOpenTheKeyLeavesTheFile() throws IOException {
        File file = write(bytes(10));
        byte[] before = Files.readAllBytes(file.toPath());
        assertFalse(MediaCrypt.rewrap(file, new TestKeys(2, MediaCrypt.MODE_SYMMETRIC), NAME));
        assertFalse(MediaCrypt.rewrap(file, keys, "other.jpg"));
        assertArrayEquals(before, Files.readAllBytes(file.toPath()));
    }

    @Test
    public void otherFilesAreNotOurs() throws IOException {
        assertFalse(MediaCrypt.isEncrypted(null));
        assertFalse(MediaCrypt.isEncrypted(new File(folder.getRoot(), "missing")));
        assertFalse(MediaCrypt.isEncrypted(file(new byte[0])));
        assertFalse(MediaCrypt.isEncrypted(file(new byte[1000])));
        assertEquals(0, MediaCrypt.activeMode(file(new byte[1000])));
        assertFalse(MediaCrypt.rewrap(file(new byte[1000]), keys, NAME));
    }

    @Test
    public void knowsTheLengthsAFileCanHave() {
        assertEquals(-1, MediaCrypt.plainLength(0));
        assertEquals(-1, MediaCrypt.plainLength(MediaCrypt.MIN_LENGTH - 1));
        assertEquals(0, MediaCrypt.plainLength(MediaCrypt.MIN_LENGTH));
        assertEquals(FIRST, MediaCrypt.plainLength(SEGMENT));
        // A last segment too short for its tag.
        assertEquals(-1, MediaCrypt.plainLength(SEGMENT + MediaCrypt.TAG - 1));
    }

    private File write(byte[] plain) throws IOException {
        return write(plain, keys);
    }

    private File write(byte[] plain, MediaCrypt.Keys with) throws IOException {
        File file = folder.newFile();
        try (MediaCrypt.Writer writer = new MediaCrypt.Writer(new FileOutputStream(file), with, NAME)) {
            writer.write(plain, 0, plain.length);
        }
        return file;
    }

    private File file(byte[] content) throws IOException {
        File file = folder.newFile();
        Files.write(file.toPath(), content);
        return file;
    }

    private static byte[] read(File file, MediaCrypt.Keys keys, String name) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream stream = new MediaCrypt.Reader(file, keys, name).stream()) {
            byte[] buffer = new byte[10_000];
            int read;
            while ((read = stream.read(buffer, 0, buffer.length)) > 0) {
                out.write(buffer, 0, read);
            }
        }
        return out.toByteArray();
    }

    private static void assertRefused(String message, File file, MediaCrypt.Keys keys, String name) {
        assertThrows(message, IOException.class, () -> read(file, keys, name));
    }

    /** Everything after our header. */
    private static byte[] segments(byte[] file) {
        return Arrays.copyOfRange(file, MediaCrypt.OFFSET, file.length);
    }

    private static byte[] bytes(int length) {
        byte[] bytes = new byte[length];
        new Random(length).nextBytes(bytes);
        return bytes;
    }

    /** Wraps with AES-GCM, bound to the mode and the context as the app's keys are, with a key made from a number. */
    private static class TestKeys implements MediaCrypt.Keys {
        private static final int NONCE = 12;
        private final SecretKeySpec key;
        private final byte mode;

        TestKeys(int number, byte mode) {
            byte[] raw = new byte[32];
            raw[0] = (byte) number;
            key = new SecretKeySpec(raw, "AES");
            this.mode = mode;
        }

        @Override
        public byte[] wrap(byte[] fileKey, byte[] context) {
            try {
                byte[] nonce = MediaCrypt.randomBytes(NONCE);
                byte[] sealed = crypt(Cipher.ENCRYPT_MODE, mode, nonce, fileKey, context);
                byte[] wrapped = new byte[1 + NONCE + sealed.length];
                wrapped[0] = mode;
                System.arraycopy(nonce, 0, wrapped, 1, NONCE);
                System.arraycopy(sealed, 0, wrapped, 1 + NONCE, sealed.length);
                return wrapped;
            } catch (GeneralSecurityException e) {
                throw new AssertionError(e);
            }
        }

        @Override
        public byte[] unwrap(byte mode, byte[] wrapped, byte[] context) throws GeneralSecurityException {
            return crypt(Cipher.DECRYPT_MODE, mode, Arrays.copyOf(wrapped, NONCE),
                    Arrays.copyOfRange(wrapped, NONCE, wrapped.length), context);
        }

        private byte[] crypt(int direction, byte mode, byte[] nonce, byte[] data, byte[] context)
                throws GeneralSecurityException {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(direction, key, new GCMParameterSpec(128, nonce));
            cipher.updateAAD(new byte[]{mode});
            cipher.updateAAD(context);
            return cipher.doFinal(data);
        }
    }
}
