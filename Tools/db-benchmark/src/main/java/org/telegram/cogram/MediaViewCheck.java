package org.telegram.cogram;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.media.MediaMetadataRetriever;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;

/**
 * Checks reading an encrypted media file through a view ({@link MediaViews}): code that takes only a path opens it by
 * {@code /proc/self/fd/N} and gets the plain bytes, from any position, as Android's own decoders do; a changed segment
 * reads as an error; a closed view no longer opens. Then how fast reading through it is.
 */
public final class MediaViewCheck {

    private static final String PASSCODE = "246801";
    private static final String NAME = "attachments/view.bin";

    private final Map<String, String> checks = new LinkedHashMap<>();
    private final Random random = new Random(20261220);

    public static Map<String, String> run(Context context) {
        MediaViewCheck check = new MediaViewCheck();
        if (Build.VERSION.SDK_INT < 26) {
            // No such views before Android 8: the app reads a private copy there.
            check.checks.put("media_view_skipped_api" + Build.VERSION.SDK_INT, null);
            return check.checks;
        }
        File directory = new File(context.getCacheDir(), "media-view");
        directory.mkdirs();
        ContentKey key = new ContentKey(directory, "media-view-check");
        try {
            key.reset();
            check.run(context, directory, key);
        } catch (Exception | Error e) {
            check.checks.put("media_view_run", e.toString());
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

    private void run(Context context, File directory, ContentKey key) throws Exception {
        expect("media_view_key_bound", key.bind(PASSCODE), "not bound");
        MediaKeys keys = new MediaKeys(key);
        File file = new File(directory, "f");

        // A picture, decoded by its path as Telegram's image loader and Android's decoders do.
        Bitmap bitmap = Bitmap.createBitmap(123, 77, Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(Color.rgb(200, 120, 40));
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, png);
        write(file, keys, png.toByteArray());
        try (ParcelFileDescriptor view = MediaViews.open(context, new MediaCrypt.Reader(file, keys, NAME))) {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(MediaViews.path(view).getPath(), bounds);
            expect("media_view_picture_decodes", bounds.outWidth == 123 && bounds.outHeight == 77,
                    "decoded as " + bounds.outWidth + "x" + bounds.outHeight);
            Bitmap decoded = BitmapFactory.decodeFile(MediaViews.path(view).getPath());
            expect("media_view_picture_pixels", decoded != null && decoded.getPixel(60, 40) == Color.rgb(200, 120, 40),
                    "other pixels");
        }

        // Sound, read by its path by Android's media framework, as the voice player and the file's sizes are.
        write(file, keys, wav(8000, 2000));
        try (ParcelFileDescriptor view = MediaViews.open(context, new MediaCrypt.Reader(file, keys, NAME))) {
            MediaMetadataRetriever retriever = new MediaMetadataRetriever();
            try {
                retriever.setDataSource(MediaViews.path(view).getPath());
                String duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                long millis = duration == null ? -1 : Long.parseLong(duration);
                expect("media_view_sound_duration", Math.abs(millis - 2000) <= 50, "duration " + duration);
            } finally {
                retriever.release();
            }
        }

        // Bytes from the start and from any position, opened again by the path as native readers open it.
        byte[] plain = new byte[3_000_017];
        random.nextBytes(plain);
        write(file, keys, plain);
        try (ParcelFileDescriptor view = MediaViews.open(context, new MediaCrypt.Reader(file, keys, NAME))) {
            File path = MediaViews.path(view);
            expect("media_view_length", path.length() == plain.length || lengthBySeek(path) == plain.length,
                    "length " + path.length());
            expect("media_view_reads_whole", Arrays.equals(plain, readAll(path)), "not the same bytes");
            boolean everyPosition = true;
            try (RandomAccessFile input = new RandomAccessFile(path, "r")) {
                for (int i = 0; i < 40; i++) {
                    int at = random.nextInt(plain.length - 1);
                    int length = Math.min(1 + random.nextInt(200_000), plain.length - at);
                    byte[] got = new byte[length];
                    input.seek(at);
                    input.readFully(got);
                    everyPosition &= Arrays.equals(got, Arrays.copyOfRange(plain, at, at + length));
                }
            }
            expect("media_view_reads_any_position", everyPosition, "other bytes at a position");
            // Two readers of the same view at once, each with a position of its own.
            try (FileInputStream one = new FileInputStream(path); FileInputStream two = new FileInputStream(path)) {
                byte[] a = new byte[1000];
                byte[] b = new byte[1000];
                two.skip(500_000);
                readFully(one, a);
                readFully(two, b);
                expect("media_view_two_readers", Arrays.equals(a, Arrays.copyOf(plain, 1000))
                        && Arrays.equals(b, Arrays.copyOfRange(plain, 500_000, 501_000)), "positions mixed");
            }
        }

        // A changed segment reads as an error, never as other bytes.
        byte[] stored = readAll(file);
        int at = MediaCrypt.OFFSET + MediaCrypt.STREAM_HEADER + 5 * MediaCrypt.SEGMENT + 100;
        stored[at] ^= 1;
        try (OutputStream out = new FileOutputStream(file)) {
            out.write(stored);
        }
        boolean refused = false;
        try (ParcelFileDescriptor view = MediaViews.open(context, new MediaCrypt.Reader(file, keys, NAME))) {
            readAll(MediaViews.path(view));
        } catch (IOException e) {
            refused = true;
        }
        expect("media_view_changed_refused", refused, "a changed segment was read");

        // Once closed, the path no longer opens this file.
        write(file, keys, plain);
        ParcelFileDescriptor closed = MediaViews.open(context, new MediaCrypt.Reader(file, keys, NAME));
        File gone = MediaViews.path(closed);
        closed.close();
        boolean stillOpens;
        try (InputStream in = new FileInputStream(gone)) {
            byte[] head = new byte[16];
            stillOpens = in.read(head) == 16 && Arrays.equals(head, Arrays.copyOf(plain, 16));
        } catch (IOException e) {
            stillOpens = false;
        }
        expect("media_view_closed_gone", !stillOpens, "read after closing");

        // How fast: 16 MB read through the path, in Telegram's 128 KB parts and the decoders' 4 KB ones.
        byte[] big = new byte[16 << 20];
        random.nextBytes(big);
        write(file, keys, big);
        for (int part : new int[] {128 << 10, 4 << 10}) {
            try (ParcelFileDescriptor view = MediaViews.open(context, new MediaCrypt.Reader(file, keys, NAME));
                 InputStream in = new FileInputStream(MediaViews.path(view))) {
                byte[] buffer = new byte[part];
                long start = SystemClock.elapsedRealtimeNanos();
                long total = 0;
                int read;
                while ((read = in.read(buffer)) > 0) {
                    total += read;
                }
                long nanos = Math.max(1, SystemClock.elapsedRealtimeNanos() - start);
                long mbs = total * 1_000_000_000L / nanos / (1 << 20);
                expect("media_view_read_" + (part >> 10) + "kb_" + mbs + "mbs", total == big.length && mbs >= 20,
                        total + " bytes at " + mbs + " MB/s");
            }
        }
    }

    private static void write(File file, MediaKeys keys, byte[] plain) throws IOException {
        try (OutputStream out = new MediaCrypt.Writer(new FileOutputStream(file), keys, NAME)) {
            out.write(plain);
        }
    }

    private static byte[] readAll(File file) throws IOException {
        try (InputStream in = new FileInputStream(file)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[64 << 10];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

    private static void readFully(InputStream in, byte[] into) throws IOException {
        int done = 0;
        while (done < into.length) {
            int read = in.read(into, done, into.length - done);
            if (read <= 0) {
                throw new IOException("ended early");
            }
            done += read;
        }
    }

    private static long lengthBySeek(File file) {
        try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
            return input.length();
        } catch (IOException e) {
            return -1;
        }
    }

    /** A mono 16-bit PCM WAV of the given length. */
    private static byte[] wav(int rate, int millis) {
        int samples = rate * millis / 1000;
        ByteBuffer buffer = ByteBuffer.allocate(44 + samples * 2).order(ByteOrder.LITTLE_ENDIAN);
        buffer.put("RIFF".getBytes()).putInt(36 + samples * 2).put("WAVE".getBytes());
        buffer.put("fmt ".getBytes()).putInt(16).putShort((short) 1).putShort((short) 1).putInt(rate)
                .putInt(rate * 2).putShort((short) 2).putShort((short) 16);
        buffer.put("data".getBytes()).putInt(samples * 2);
        for (int i = 0; i < samples; i++) {
            buffer.putShort((short) (Math.sin(i * 2 * Math.PI * 440 / rate) * 8000));
        }
        return buffer.array();
    }
}
