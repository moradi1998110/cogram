package org.telegram.cogram;

import android.content.Context;
import android.media.MediaMetadataRetriever;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileDescriptor;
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
 * Checks a file held only in memory (memfd, Android 11 and later) as a way to give a decrypted voice message to code
 * that opens it by its path, such as Telegram's opus player: the plain bytes go into memory, never to a file on the
 * disk, and {@code /proc/self/fd/N} opens them, from any position, as native readers open a path; once closed, the path
 * no longer opens. Then how fast a voice message's size is put there. Below Android 11 it is only told.
 */
public final class MemfdCheck {

    private static final String PASSCODE = "135790";
    private static final String NAME = "attachments/voice.bin";
    /** MFD_CLOEXEC in Linux: the memory file is not passed on to a program the app would start. */
    private static final int MFD_CLOEXEC = 1;

    private final Map<String, String> checks = new LinkedHashMap<>();
    private final Random random = new Random(20261219);

    public static Map<String, String> run(Context context) {
        MemfdCheck check = new MemfdCheck();
        if (Build.VERSION.SDK_INT < 30) {
            // Os.memfd_create comes with Android 11: the app keeps the working set there.
            check.checks.put("media_memfd_unavailable_api" + Build.VERSION.SDK_INT, null);
            return check.checks;
        }
        File directory = new File(context.getCacheDir(), "media-memfd");
        directory.mkdirs();
        ContentKey key = new ContentKey(directory, "media-memfd-check");
        try {
            key.reset();
            check.run(directory, key);
        } catch (Exception | Error e) {
            check.checks.put("media_memfd_run", e.toString());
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

    @androidx.annotation.RequiresApi(30)
    private void run(File directory, ContentKey key) throws Exception {
        expect("media_memfd_key_bound", key.bind(PASSCODE), "not bound");
        MediaKeys keys = new MediaKeys(key);
        File file = new File(directory, "f");

        // A voice message's sound, kept encrypted, decrypted into memory and read by its path.
        byte[] sound = wav(16000, 3000);
        write(file, keys, sound);
        try {
            decryptToMemory(file, keys).close();
        } catch (java.io.FileNotFoundException e) {
            // Only told, not required: Android 13 refuses /proc/self/fd/N of a memory file (EACCES), so code that
            // takes only a path cannot be given one there, and the app reads such files another way.
            checks.put("media_memfd_path_refused_api" + Build.VERSION.SDK_INT, null);
            return;
        }
        try (ParcelFileDescriptor memory = decryptToMemory(file, keys)) {
            String path = "/proc/self/fd/" + memory.getFd();
            String target = Os.readlink(path);
            // Only in memory: the kernel names it memfd:, and no folder holds it.
            expect("media_memfd_not_on_disk", target.startsWith("/memfd:"), "a file at " + target.length() + " chars");
            expect("media_memfd_length", memory.getStatSize() == sound.length, "length " + memory.getStatSize());
            expect("media_memfd_path_reads_whole", Arrays.equals(sound, readAll(new FileInputStream(path))),
                    "not the same bytes by the path");

            // From any position, as a player seeks; each opening of the path has its own position.
            boolean everyPosition = true;
            try (RandomAccessFile first = new RandomAccessFile(path, "r");
                 RandomAccessFile second = new RandomAccessFile(path, "r")) {
                for (int i = 0; i < 40; i++) {
                    int at = random.nextInt(sound.length - 1);
                    int length = Math.min(1 + random.nextInt(20_000), sound.length - at);
                    RandomAccessFile reader = i % 2 == 0 ? first : second;
                    reader.seek(at);
                    byte[] got = new byte[length];
                    reader.readFully(got);
                    everyPosition &= Arrays.equals(got, Arrays.copyOfRange(sound, at, at + length));
                }
            }
            expect("media_memfd_path_reads_any_position", everyPosition, "other bytes at a position");

            // Android's media framework, given the path, as the duration and the waveform are read.
            MediaMetadataRetriever retriever = new MediaMetadataRetriever();
            try {
                retriever.setDataSource(path);
                String duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                long millis = duration == null ? -1 : Long.parseLong(duration);
                expect("media_memfd_sound_duration_by_path", Math.abs(millis - 3000) <= 50, "duration " + duration);
            } finally {
                retriever.release();
            }

            // Read only: what reads it cannot change the sound.
            boolean refused;
            try (OutputStream out = new FileOutputStream(path, true)) {
                out.write(1);
                refused = false;
            } catch (IOException e) {
                refused = true;
            }
            expect("media_memfd_path_read_only", refused, "the path opened for writing");
        }

        // Once closed, the path no longer opens: nothing of it stays behind.
        String closedPath;
        try (ParcelFileDescriptor memory = decryptToMemory(file, keys)) {
            closedPath = "/proc/self/fd/" + memory.getFd();
        }
        boolean gone;
        try (InputStream in = new FileInputStream(closedPath)) {
            byte[] start = new byte[4];
            // The same number may already be another file of the app's: then it is not the sound.
            gone = in.read(start) != 4 || !Arrays.equals(start, Arrays.copyOf(sound, 4));
        } catch (IOException e) {
            gone = true;
        }
        expect("media_memfd_closed_gone", gone, "the sound still opened by its path");

        // How fast: a long voice message (2 MB, some minutes of opus) and a large one (16 MB), decrypted into memory.
        for (int megabytes : new int[] {2, 16}) {
            byte[] big = new byte[megabytes << 20];
            random.nextBytes(big);
            write(file, keys, big);
            long start = SystemClock.elapsedRealtimeNanos();
            try (ParcelFileDescriptor memory = decryptToMemory(file, keys)) {
                long millis = Math.max(1, (SystemClock.elapsedRealtimeNanos() - start) / 1_000_000);
                boolean same = memory.getStatSize() == big.length;
                // Some minutes of voice must be ready before playing feels slow.
                expect("media_memfd_decrypt_" + megabytes + "mb_" + millis + "ms",
                        same && (megabytes > 2 || millis < 500), memory.getStatSize() + " bytes in " + millis + " ms");
            }
        }
    }

    /** The plain content of an encrypted file, in a memory file opened read only; the caller closes it. */
    @androidx.annotation.RequiresApi(30)
    private static ParcelFileDescriptor decryptToMemory(File file, MediaKeys keys) throws IOException {
        FileDescriptor memory;
        try {
            memory = Os.memfd_create("phogram-media", MFD_CLOEXEC);
        } catch (ErrnoException e) {
            throw new IOException("memfd_create", e);
        }
        // Written with Os.write and closed here once: whether a FileOutputStream made from a descriptor closes it
        // differs between Android versions, and closing it twice could close another file that took its number.
        try (MediaCrypt.Reader reader = new MediaCrypt.Reader(file, keys, NAME);
             InputStream in = reader.stream()) {
            byte[] buffer = new byte[64 << 10];
            int read;
            while ((read = in.read(buffer)) > 0) {
                int done = 0;
                while (done < read) {
                    done += Os.write(memory, buffer, done, read - done);
                }
            }
            // Readers get a descriptor that cannot write, opened again by the path of a copy while the copy is open
            // (ParcelFileDescriptor gives a number only to its own descriptors).
            try (ParcelFileDescriptor copy = ParcelFileDescriptor.dup(memory)) {
                return ParcelFileDescriptor.open(new File("/proc/self/fd/" + copy.getFd()),
                        ParcelFileDescriptor.MODE_READ_ONLY);
            }
        } catch (ErrnoException e) {
            throw new IOException("writing the memory file", e);
        } finally {
            try {
                Os.close(memory);
            } catch (ErrnoException ignored) {
                // nothing more to free
            }
        }
    }

    private static void write(File file, MediaKeys keys, byte[] plain) throws IOException {
        try (OutputStream out = new MediaCrypt.Writer(new FileOutputStream(file), keys, NAME)) {
            out.write(plain);
        }
    }

    private static byte[] readAll(InputStream stream) throws IOException {
        try (InputStream in = stream) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[64 << 10];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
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
            buffer.putShort((short) (Math.sin(i * 2 * Math.PI * 330 / rate) * 8000));
        }
        return buffer.array();
    }
}
