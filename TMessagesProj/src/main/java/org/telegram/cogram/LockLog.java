package org.telegram.cogram;

import android.content.Context;
import android.util.Base64;
import android.util.Log;

import org.telegram.messenger.ApplicationLoader;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * What the strict lock did, for the app's report (CrashReporter): each lock and unlock with its cause, and what the
 * checks after them found, problems marked as such. It says when the app was locked and opened, and never what was
 * written, nor names or addresses; even so each line is encrypted with a key made from the data key, so a copy of the
 * files tells nothing. Only the main process writes it; the last lines are kept.
 */
public final class LockLog {

    private static final String TAG = "LockLog";
    private static final String FILE = "phogram_lock_2.log";
    /** The log of earlier versions, which told more of the settings than it should; it is deleted. */
    private static final String OLD_FILE = "phogram_lock.log";
    private static final String PURPOSE = "phogram-lock-log";
    private static final byte[] AAD = PURPOSE.getBytes(StandardCharsets.US_ASCII);
    static final String PROBLEM = "PROBLEM: ";
    private static final int KEEP = 300;
    private static final int MAX_LINES = 600;
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final Executor WRITER = Executors.newSingleThreadExecutor(work -> new Thread(work, TAG));
    private static final SecureRandom RANDOM = new SecureRandom();
    private static int lines = -1;

    private LockLog() {
    }

    /** Something the strict lock did. */
    public static void event(String text) {
        Log.i(TAG, text);
        write(text);
    }

    /** Something that went wrong, or a check that failed. */
    public static void problem(String text) {
        Log.w(TAG, PROBLEM + text);
        write(PROBLEM + text);
    }

    private static void write(String text) {
        Context context = ApplicationLoader.applicationContext;
        if (context == null || CrashReporter.isReportProcess()) {
            return;
        }
        long now = System.currentTimeMillis();
        WRITER.execute(() -> {
            try {
                append(context, now + "|" + text);
            } catch (IOException | GeneralSecurityException | RuntimeException e) {
                Log.w(TAG, "not written: " + e.getClass().getSimpleName());
            }
        });
    }

    private static void append(Context context, String line) throws IOException, GeneralSecurityException {
        byte[] key = key(context);
        if (key == null) {
            return;
        }
        try {
            append(context, key, line);
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    private static void append(Context context, byte[] key, String line) throws IOException, GeneralSecurityException {
        File file = new File(context.getFilesDir(), FILE);
        if (lines < 0) {
            File old = new File(context.getFilesDir(), OLD_FILE);
            if (old.exists() && !old.delete()) {
                Log.w(TAG, "the old log was not deleted");
            }
            lines = readLines(file).size();
        }
        try (OutputStream out = new FileOutputStream(file, true)) {
            out.write(encrypt(key, line).getBytes(StandardCharsets.US_ASCII));
            out.write('\n');
        }
        lines++;
        if (lines > MAX_LINES) {
            List<String> all = readLines(file);
            List<String> kept = all.subList(Math.max(0, all.size() - KEEP), all.size());
            File temporary = new File(context.getFilesDir(), FILE + ".new");
            try (OutputStream out = new FileOutputStream(temporary)) {
                for (String stored : kept) {
                    out.write(stored.getBytes(StandardCharsets.US_ASCII));
                    out.write('\n');
                }
            }
            if (!temporary.renameTo(file)) {
                throw new IOException("not replaced");
            }
            lines = kept.size();
        }
    }

    /** The lines kept, oldest first, each with its time; null when there is no data key to read them with. */
    static List<String> read(Context context) {
        byte[] key = key(context);
        if (key == null) {
            return null;
        }
        List<String> result = new ArrayList<>();
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
        try {
            for (String stored : readLines(new File(context.getFilesDir(), FILE))) {
                try {
                    String line = decrypt(key, stored);
                    int bar = line.indexOf('|');
                    result.add(format.format(new Date(Long.parseLong(line.substring(0, bar)))) + " " + line.substring(bar + 1));
                } catch (GeneralSecurityException | RuntimeException e) {
                    result.add("(a line that does not read)");
                }
            }
        } catch (IOException e) {
            result.add("(not read: " + e.getClass().getSimpleName() + ")");
        } finally {
            Arrays.fill(key, (byte) 0);
        }
        return result;
    }

    private static byte[] key(Context context) {
        DataKey dataKey = DataKey.of(context);
        if (!dataKey.isInUse()) {
            return null;
        }
        if (dataKey.get() == null) {
            // In use, so it is only opened here, never made anew.
            dataKey.load();
        }
        return dataKey.get() == null ? null : dataKey.derive(PURPOSE);
    }

    private static List<String> readLines(File file) throws IOException {
        List<String> result = new ArrayList<>();
        if (!file.exists()) {
            return result;
        }
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.US_ASCII))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.isEmpty()) {
                    result.add(line);
                }
            }
        }
        return result;
    }

    private static String encrypt(byte[] key, String text) throws GeneralSecurityException {
        byte[] iv = new byte[IV_BYTES];
        RANDOM.nextBytes(iv);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, iv));
        cipher.updateAAD(AAD);
        byte[] sealed = cipher.doFinal(text.getBytes(StandardCharsets.UTF_8));
        byte[] stored = new byte[IV_BYTES + sealed.length];
        System.arraycopy(iv, 0, stored, 0, IV_BYTES);
        System.arraycopy(sealed, 0, stored, IV_BYTES, sealed.length);
        return Base64.encodeToString(stored, Base64.NO_WRAP);
    }

    private static String decrypt(byte[] key, String line) throws GeneralSecurityException {
        byte[] stored = Base64.decode(line, Base64.NO_WRAP);
        if (stored.length <= IV_BYTES) {
            throw new GeneralSecurityException("too short");
        }
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, stored, 0, IV_BYTES));
        cipher.updateAAD(AAD);
        return new String(cipher.doFinal(stored, IV_BYTES, stored.length - IV_BYTES), StandardCharsets.UTF_8);
    }
}
