package org.telegram.cogram;

import android.content.Context;
import android.os.SystemClock;

import com.google.crypto.tink.subtle.AesGcmHkdfStreaming;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.SeekableByteChannel;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;

/**
 * Checks the app's encrypted media files ({@link MediaCrypt}, {@link MediaKeys}) on a phone: every size comes back the
 * same from any position, nothing changed or moved opens, a key sealed while shut opens once the key does, a slot
 * rewritten halfway leaves the file readable, and the format is Tink's own: Tink reads ours and we read Tink's. Then
 * how fast it is.
 */
public final class MediaStoreCheck {

    private static final String PASSCODE = "135790";
    private static final String NAME = "attachments/0b5c1f.jpg";

    private final Map<String, String> checks = new LinkedHashMap<>();
    private final Random random = new Random(20261219);

    public static Map<String, String> run(Context context) {
        File directory = new File(context.getCacheDir(), "media-store");
        directory.mkdirs();
        ContentKey key = new ContentKey(directory, "media-check");
        MediaStoreCheck check = new MediaStoreCheck();
        try {
            key.reset();
            check.run(directory, key);
        } catch (Exception e) {
            check.checks.put("media_run", e.toString());
        } finally {
            key.reset();
            File[] left = directory.listFiles();
            if (left != null) {
                for (File file : left) {
                    file.delete();
                }
            }
            directory.delete();
        }
        return check.checks;
    }

    private void expect(String name, boolean passed, String failure) {
        checks.put(name, passed ? null : failure);
    }

    private void run(File directory, ContentKey key) throws Exception {
        expect("media_key_bound", key.bind(PASSCODE), "not bound");
        MediaKeys keys = new MediaKeys(key);
        File file = new File(directory, "f");

        // Sizes around every edge of the segments, then random ones.
        int[] sizes = {0, 1, MediaCrypt.FIRST_PLAIN - 1, MediaCrypt.FIRST_PLAIN, MediaCrypt.FIRST_PLAIN + 1,
                MediaCrypt.FIRST_PLAIN + MediaCrypt.PLAIN, MediaCrypt.FIRST_PLAIN + MediaCrypt.PLAIN + 1,
                MediaCrypt.FIRST_PLAIN + 3 * MediaCrypt.PLAIN - 1, 1_000_003};
        boolean sizesRight = true;
        boolean lengthsRight = true;
        for (int size : sizes) {
            byte[] plain = bytes(size);
            write(file, keys, NAME, plain);
            lengthsRight &= MediaCrypt.plainLength(file.length()) == size;
            sizesRight &= Arrays.equals(plain, readAll(file, keys, NAME));
        }
        for (int i = 0; i < 12; i++) {
            byte[] plain = bytes(random.nextInt(600_000));
            write(file, keys, NAME, plain);
            sizesRight &= Arrays.equals(plain, readAll(file, keys, NAME));
        }
        expect("media_every_size_reads_back", sizesRight, "not the same bytes");
        expect("media_length_from_file_length", lengthsRight, "wrong length");
        expect("media_recognized", MediaCrypt.isEncrypted(file), "not recognized");

        // From any position, in pieces of any size.
        byte[] plain = bytes(700_001);
        write(file, keys, NAME, plain);
        boolean anywhere = true;
        try (MediaCrypt.Reader reader = new MediaCrypt.Reader(file, keys, NAME)) {
            for (int i = 0; i < 300; i++) {
                long position = random.nextInt(plain.length + 10);
                byte[] piece = new byte[1 + random.nextInt(200_000)];
                int read = reader.read(position, piece, 0, piece.length);
                if (position >= plain.length) {
                    anywhere &= read == -1;
                } else {
                    int expected = (int) Math.min(piece.length, plain.length - position);
                    anywhere &= read > 0 && read <= expected
                            && Arrays.equals(Arrays.copyOfRange(plain, (int) position, (int) position + read), Arrays.copyOf(piece, read));
                }
            }
        }
        expect("media_reads_from_any_position", anywhere, "wrong bytes at a position");

        // Plain files, and look-alikes, are not taken for ours.
        File plainFile = new File(directory, "plain");
        overwrite(plainFile, plain);
        byte[] lookalike = Arrays.copyOf("PGM1".getBytes(), 100);
        File lookalikeFile = new File(directory, "lookalike");
        overwrite(lookalikeFile, lookalike);
        expect("media_plain_not_recognized", !MediaCrypt.isEncrypted(plainFile) && !MediaCrypt.isEncrypted(lookalikeFile),
                "a plain file was taken for an encrypted one");

        // Changed, moved, cut or added to: nothing of the changed part is handed back.
        byte[] stored = readFile(file);
        expect("media_changed_segment_refused", refusedAt(directory, keys, flip(stored, MediaCrypt.OFFSET + MediaCrypt.STREAM_HEADER + 70_000), 70_000),
                "a changed segment was read");
        expect("media_other_segments_still_read", readsAt(directory, keys, flip(stored, MediaCrypt.OFFSET + MediaCrypt.STREAM_HEADER + 70_000), 0),
                "an unchanged segment was refused");
        expect("media_changed_salt_refused", !opensOrReads(directory, keys, flip(stored, MediaCrypt.OFFSET + 5)), "a changed salt opened");
        expect("media_changed_file_id_refused", !opensOrReads(directory, keys, flip(stored, 20)), "a changed file id opened");
        expect("media_changed_slot_refused", !opensOrReads(directory, keys, flip(stored, 24 + 7 + 3)), "a changed key slot opened");
        int cut = MediaCrypt.SEGMENT * 3;
        expect("media_cut_at_segment_refused", !readsAll(directory, keys, Arrays.copyOf(stored, cut)), "a file cut short was read whole");
        expect("media_cut_in_segment_refused", !readsAll(directory, keys, Arrays.copyOf(stored, stored.length - 5)), "a file cut short was read whole");
        byte[] longer = Arrays.copyOf(stored, stored.length + MediaCrypt.SEGMENT);
        System.arraycopy(stored, MediaCrypt.SEGMENT, longer, stored.length, MediaCrypt.SEGMENT);
        expect("media_added_segment_refused", !readsAll(directory, keys, longer), "a file with a segment added was read");
        byte[] swapped = stored.clone();
        System.arraycopy(stored, MediaCrypt.SEGMENT, swapped, 2 * MediaCrypt.SEGMENT, MediaCrypt.SEGMENT);
        System.arraycopy(stored, 2 * MediaCrypt.SEGMENT, swapped, MediaCrypt.SEGMENT, MediaCrypt.SEGMENT);
        expect("media_reordered_segments_refused", !readsAll(directory, keys, swapped), "reordered segments were read");
        // A segment from another file with the same key slot is still another file.
        write(file, keys, NAME, plain);
        byte[] other = readFile(file);
        byte[] mixed = stored.clone();
        System.arraycopy(other, MediaCrypt.SEGMENT, mixed, MediaCrypt.SEGMENT, MediaCrypt.SEGMENT);
        expect("media_segment_from_other_file_refused", !readsAll(directory, keys, mixed), "a segment of another file was read");
        overwrite(file, stored);
        expect("media_other_name_refused", !opens(file, keys, "attachments/other.jpg"), "opened under another name");

        // Sealed while the key is shut; read and wrapped anew once it opens.
        ContentKey shut = new ContentKey(directory, "media-check");
        MediaKeys shutKeys = new MediaKeys(shut);
        write(file, shutKeys, NAME, plain);
        expect("media_sealed_while_shut", MediaCrypt.activeMode(file) == MediaCrypt.MODE_SEALED, "not sealed");
        expect("media_sealed_unreadable_while_shut", !opens(file, shutKeys, NAME), "read while shut");
        expect("media_unlock", shut.unlock(PASSCODE), "not unlocked");
        expect("media_sealed_reads_after_unlock", Arrays.equals(plain, readAll(file, shutKeys, NAME)), "not the same bytes");
        long before = file.length();
        boolean rewrapped = MediaCrypt.rewrap(file, shutKeys, NAME);
        expect("media_rewrapped", rewrapped && MediaCrypt.activeMode(file) == MediaCrypt.MODE_SYMMETRIC
                && file.length() == before && Arrays.equals(plain, readAll(file, shutKeys, NAME)), "not wrapped anew");
        // A rewrite cut short: the newest slot is garbage, the older one still opens the file.
        byte[] rewritten = readFile(file);
        byte[] broken = rewritten.clone();
        int newest = MediaCrypt.activeMode(file) == MediaCrypt.MODE_SYMMETRIC ? newestSlot(rewritten) : -1;
        for (int i = 24 + newest * 112 + 7; i < 24 + newest * 112 + 112; i++) {
            broken[i] ^= 0x5a;
        }
        overwrite(file, broken);
        expect("media_cut_rewrap_falls_back", newest >= 0 && Arrays.equals(plain, readAll(file, shutKeys, NAME)),
                "a rewrite cut short lost the file");

        tinkReadsOurs(directory, file, keys);
        oursReadsTinks(directory, file, keys);
        measure(directory, file, keys);
    }

    /** Tink, given the file's key and our header as its offset, reads what we wrote. */
    private void tinkReadsOurs(File directory, File file, MediaKeys keys) throws Exception {
        byte[] fileKey = MediaCrypt.randomBytes(MediaCrypt.KEY);
        byte[] fileId = MediaCrypt.randomBytes(16);
        byte[] header = MediaCrypt.newHeader(fileId, fileKey, keys, NAME);
        boolean same = true;
        for (int size : new int[]{0, 5, MediaCrypt.FIRST_PLAIN, MediaCrypt.FIRST_PLAIN + MediaCrypt.PLAIN, 333_333}) {
            byte[] plain = bytes(size);
            // Ours, with a known key.
            byte[] whole = encryptWithKnownKey(fileKey, header, plain);
            overwrite(file, whole);
            AesGcmHkdfStreaming tink = new AesGcmHkdfStreaming(fileKey, "HmacSha256", MediaCrypt.KEY, MediaCrypt.SEGMENT, MediaCrypt.OFFSET);
            try (FileChannel channel = new RandomAccessFile(file, "r").getChannel();
                 SeekableByteChannel decrypting = tink.newSeekableDecryptingChannel(channel, MediaCrypt.associatedData(header))) {
                ByteBuffer out = ByteBuffer.allocate(size + 1);
                while (decrypting.read(out) > 0) {
                    // reads to the end
                }
                same &= out.position() == size && Arrays.equals(plain, Arrays.copyOf(out.array(), size));
            }
        }
        expect("media_tink_reads_ours", same, "Tink did not read our file");
    }

    /** We read what Tink wrote behind our header. */
    private void oursReadsTinks(File directory, File file, MediaKeys keys) throws Exception {
        boolean same = true;
        for (int size : new int[]{0, 7, MediaCrypt.FIRST_PLAIN - 1, MediaCrypt.FIRST_PLAIN + 1, 2 * MediaCrypt.PLAIN, 444_444}) {
            byte[] plain = bytes(size);
            byte[] fileKey = MediaCrypt.randomBytes(MediaCrypt.KEY);
            byte[] header = MediaCrypt.newHeader(MediaCrypt.randomBytes(16), fileKey.clone(), keys, NAME);
            AesGcmHkdfStreaming tink = new AesGcmHkdfStreaming(fileKey, "HmacSha256", MediaCrypt.KEY, MediaCrypt.SEGMENT, MediaCrypt.OFFSET);
            try (OutputStream out = new FileOutputStream(file)) {
                out.write(header);
                try (OutputStream encrypting = tink.newEncryptingStream(new NonClosing(out), MediaCrypt.associatedData(header))) {
                    encrypting.write(plain);
                }
            }
            same &= MediaCrypt.plainLength(file.length()) == size && Arrays.equals(plain, readAll(file, keys, NAME));
        }
        expect("media_ours_reads_tinks", same, "we did not read Tink's file");
    }

    /** The stream of a writer whose key is known, for Tink to read; MediaCrypt keeps its keys to itself otherwise. */
    private static byte[] encryptWithKnownKey(byte[] fileKey, byte[] header, byte[] plain) throws Exception {
        ByteArrayOutputStream ours = new ByteArrayOutputStream();
        try (OutputStream writer = MediaCrypt.Writer.withHeader(ours, header, fileKey)) {
            writer.write(plain);
        }
        return ours.toByteArray();
    }

    private void measure(File directory, File file, MediaKeys keys) throws Exception {
        byte[] plain = bytes(16 * 1024 * 1024);
        long start = SystemClock.elapsedRealtime();
        write(file, keys, NAME, plain);
        long writeMillis = Math.max(1, SystemClock.elapsedRealtime() - start);
        start = SystemClock.elapsedRealtime();
        byte[] read = readAll(file, keys, NAME);
        long readMillis = Math.max(1, SystemClock.elapsedRealtime() - start);
        File plainFile = new File(directory, "plain-16");
        start = SystemClock.elapsedRealtime();
        overwrite(plainFile, plain);
        long plainWriteMillis = Math.max(1, SystemClock.elapsedRealtime() - start);
        start = SystemClock.elapsedRealtime();
        readFile(plainFile);
        long plainReadMillis = Math.max(1, SystemClock.elapsedRealtime() - start);
        long writeRate = 16_000L / writeMillis;
        long readRate = 16_000L / readMillis;
        expect("media_16mb_same", Arrays.equals(plain, read), "not the same bytes");
        expect("media_write_" + writeRate + "mbs_plain_" + (16_000L / plainWriteMillis) + "mbs", writeRate >= 20, "too slow");
        expect("media_read_" + readRate + "mbs_plain_" + (16_000L / plainReadMillis) + "mbs", readRate >= 20, "too slow");

        // A picture opened: header, key and its first segment.
        byte[] picture = bytes(2 * 1024 * 1024);
        write(file, keys, NAME, picture);
        start = SystemClock.elapsedRealtime();
        for (int i = 0; i < 20; i++) {
            readAll(file, keys, NAME);
        }
        long pictureMillis = (SystemClock.elapsedRealtime() - start) / 20;
        expect("media_2mb_picture_" + pictureMillis + "ms", pictureMillis < 60, "too slow");

        // Seeking in a video: 200 reads of 64 KiB at random positions.
        write(file, keys, NAME, plain);
        byte[] piece = new byte[64 * 1024];
        try (MediaCrypt.Reader reader = new MediaCrypt.Reader(file, keys, NAME)) {
            start = SystemClock.elapsedRealtime();
            for (int i = 0; i < 200; i++) {
                reader.read(random.nextInt(plain.length - piece.length), piece, 0, piece.length);
            }
        }
        long seekMicros = (SystemClock.elapsedRealtime() - start) * 1000 / 200;
        expect("media_seek_" + seekMicros + "us", seekMicros < 5_000, "too slow");
        plainFile.delete();
    }

    // ---- helpers ----

    private static int newestSlot(byte[] header) {
        long first = ByteBuffer.wrap(header, 24, 4).getInt() & 0xffffffffL;
        long second = ByteBuffer.wrap(header, 24 + 112, 4).getInt() & 0xffffffffL;
        return second > first ? 1 : 0;
    }

    private byte[] bytes(int size) {
        byte[] bytes = new byte[size];
        random.nextBytes(bytes);
        return bytes;
    }

    private static void write(File file, MediaKeys keys, String name, byte[] plain) throws IOException {
        try (OutputStream out = new MediaCrypt.Writer(new FileOutputStream(file), keys, name)) {
            // In uneven pieces, as streams come.
            int at = 0;
            int step = 1;
            while (at < plain.length) {
                int n = Math.min(step, plain.length - at);
                out.write(plain, at, n);
                at += n;
                step = step * 3 + 1;
            }
        }
    }

    private static byte[] readAll(File file, MediaKeys keys, String name) throws IOException {
        try (MediaCrypt.Reader reader = new MediaCrypt.Reader(file, keys, name); InputStream in = reader.stream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[37_000];
            int n;
            while ((n = in.read(buffer, 0, buffer.length)) > 0) {
                out.write(buffer, 0, n);
            }
            return out.toByteArray();
        }
    }

    private static boolean opens(File file, MediaKeys keys, String name) {
        try (MediaCrypt.Reader ignored = new MediaCrypt.Reader(file, keys, name)) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean opensOrReads(File directory, MediaKeys keys, byte[] content) throws IOException {
        File file = new File(directory, "changed");
        overwrite(file, content);
        try {
            readAll(file, keys, NAME);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean readsAll(File directory, MediaKeys keys, byte[] content) throws IOException {
        return opensOrReads(directory, keys, content);
    }

    private static boolean refusedAt(File directory, MediaKeys keys, byte[] content, long position) throws IOException {
        return !readsAt(directory, keys, content, position);
    }

    private static boolean readsAt(File directory, MediaKeys keys, byte[] content, long position) throws IOException {
        File file = new File(directory, "changed");
        overwrite(file, content);
        try (MediaCrypt.Reader reader = new MediaCrypt.Reader(file, keys, NAME)) {
            return reader.read(position, new byte[16], 0, 16) > 0;
        } catch (IOException e) {
            return false;
        }
    }

    private static byte[] flip(byte[] content, int at) {
        byte[] changed = content.clone();
        changed[at] ^= 0x01;
        return changed;
    }

    private static byte[] readFile(File file) throws IOException {
        try (InputStream in = new FileInputStream(file)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[256 * 1024];
            int n;
            while ((n = in.read(buffer)) > 0) {
                out.write(buffer, 0, n);
            }
            return out.toByteArray();
        }
    }

    private static void overwrite(File target, byte[] content) throws IOException {
        try (OutputStream out = new FileOutputStream(target)) {
            out.write(content);
        }
    }

    /** Lets Tink close its stream without closing the file under it. */
    private static final class NonClosing extends java.io.FilterOutputStream {
        NonClosing(OutputStream out) {
            super(out);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            out.write(b, off, len);
        }

        @Override
        public void close() throws IOException {
            out.flush();
        }
    }
}
