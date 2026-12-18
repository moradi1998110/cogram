package org.telegram.cogram;

import android.content.Context;
import android.os.SystemClock;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.AtomicFile;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.UnrecoverableKeyException;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * The key that the app's data on the phone is to be encrypted with: 32 random bytes, kept in two files, each encrypted
 * with a key of its own that Android's keystore never gives out. It opens without the screen's lock, because messages
 * and calls arrive while the phone is locked.
 *
 * <p>Losing it loses the data. So it is never replaced once data depends on it ({@link #setInUse}), one copy is enough
 * to open it and to repair the other, and a key is fit for use only after a later start of the app opened it again
 * ({@link State#READY}).
 */
final class DataKey {

    enum State {
        /** Opened from the files, so this phone's keystore does keep it. */
        READY,
        /** Made by this process; whether it opens again is not known yet. */
        NEW,
        /** This phone's keystore does not work, and no data depends on it. Tried again at the next start. */
        UNAVAILABLE,
        /** Data depends on the key and it does not open now. Loading again tries again. */
        LOCKED
    }

    static final int COPIES = 2;

    private static final String TAG = "DataKey";
    private static final String KEYSTORE = "AndroidKeyStore";
    private static final String CIPHER = "AES/GCM/NoPadding";
    private static final byte FORMAT = 1;
    private static final int KEY_BYTES = 32;
    private static final int IV_BYTES = 12;
    private static final int TAG_BYTES = 16;
    private static final int FILE_BYTES = 1 + IV_BYTES + KEY_BYTES + TAG_BYTES;
    private static final int ATTEMPTS = 3;
    private static final int PAUSE_MILLIS = 50;

    private static DataKey instance;

    private final File directory;
    private final String name;
    private byte[] key;
    private boolean made;

    /** @param name begins the names of the files and of the keystore's keys */
    DataKey(File directory, String name) {
        this.directory = directory;
        this.name = name;
    }

    static synchronized DataKey of(Context context) {
        if (instance == null) {
            instance = new DataKey(context.getNoBackupFilesDir(), "data-key");
        }
        return instance;
    }

    /** Opens the key, or makes it when there is none to lose. Takes some milliseconds in the keystore the first time. */
    synchronized State load() {
        if (key != null) {
            return made ? State.NEW : State.READY;
        }
        byte[][] copies = new byte[COPIES][];
        byte[] found = null;
        for (int copy = 0; copy < COPIES; copy++) {
            copies[copy] = open(copy);
            if (found == null) {
                found = copies[copy];
            }
        }
        if (found != null) {
            key = found;
            for (int copy = 0; copy < COPIES; copy++) {
                if (!Arrays.equals(found, copies[copy])) {
                    seal(copy, found);
                }
            }
            return State.READY;
        }
        if (isInUse()) {
            return State.LOCKED;
        }
        byte[] fresh = new byte[KEY_BYTES];
        new SecureRandom().nextBytes(fresh);
        for (int copy = 0; copy < COPIES; copy++) {
            if (!seal(copy, fresh)) {
                return State.UNAVAILABLE;
            }
        }
        key = fresh;
        made = true;
        return State.NEW;
    }

    /** The key, or null as long as {@link #load} has not opened it. */
    synchronized byte[] get() {
        return key == null ? null : key.clone();
    }

    /** A key of its own for each purpose, which tells nothing about the others. {@link #load} must have opened this one. */
    byte[] derive(String purpose) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(get(), "HmacSHA256"));
            return mac.doFinal(purpose.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Data depends on the key from now on: it is never made anew, and {@link #load} may answer LOCKED. */
    void setInUse() throws IOException {
        // The file alone says it; its content is never read.
        write(new File(directory, name + "-used"), new byte[]{FORMAT});
    }

    boolean isInUse() {
        return new File(directory, name + "-used").exists();
    }

    /** Whether an earlier {@link #load} left a key, which may or may not open. */
    boolean isMade() {
        for (int copy = 0; copy < COPIES; copy++) {
            if (file(copy).exists()) {
                return true;
            }
        }
        return false;
    }

    /** For the report people send when something is wrong: which copies open. Changes nothing and tells no secret. */
    String describe() {
        StringBuilder text = new StringBuilder(isInUse() ? "in use" : "not in use");
        for (int copy = 0; copy < COPIES; copy++) {
            File file = file(copy);
            text.append(", copy ").append(copy + 1).append(' ')
                    .append(!file.exists() ? "missing" : open(copy) != null ? "opens" : "does not open");
        }
        return text.toString();
    }

    File file(int copy) {
        return new File(directory, name + "-" + copy);
    }

    /** Deletes the key for good, with the keystore's keys: everything it encrypted cannot be read after. */
    synchronized void destroy() {
        if (key != null) {
            Arrays.fill(key, (byte) 0);
            key = null;
        }
        for (int copy = 0; copy < COPIES; copy++) {
            if (file(copy).exists() && !file(copy).delete()) {
                Log.w(TAG, "copy " + copy + " was not deleted");
            }
            try {
                KeyStore store = KeyStore.getInstance(KEYSTORE);
                store.load(null);
                store.deleteEntry(alias(copy));
            } catch (GeneralSecurityException | IOException | RuntimeException e) {
                Log.w(TAG, "keystore key " + copy + " was not deleted: " + e.getClass().getSimpleName());
            }
        }
    }

    String alias(int copy) {
        return name + "-" + copy;
    }

    /** Null when the copy is missing, damaged, or not opened by the keystore in a few attempts. */
    private byte[] open(int copy) {
        if (!file(copy).exists()) {
            return null;
        }
        for (int attempt = 1; attempt <= ATTEMPTS; attempt++) {
            try {
                return decrypt(copy);
            } catch (GeneralSecurityException | IOException | RuntimeException e) {
                Log.w(TAG, "copy " + copy + " did not open: " + e.getClass().getSimpleName());
            }
            // A busy keystore answers with errors for a moment, mostly while the phone starts.
            if (attempt < ATTEMPTS) {
                SystemClock.sleep(PAUSE_MILLIS);
            }
        }
        return null;
    }

    private byte[] decrypt(int copy) throws GeneralSecurityException, IOException {
        byte[] stored = new AtomicFile(file(copy)).readFully();
        if (stored.length != FILE_BYTES || stored[0] != FORMAT) {
            throw new IOException("damaged");
        }
        KeyStore store = KeyStore.getInstance(KEYSTORE);
        store.load(null);
        Key wrapper = store.getKey(alias(copy), null);
        if (wrapper == null) {
            throw new UnrecoverableKeyException("no key in the keystore");
        }
        Cipher cipher = Cipher.getInstance(CIPHER);
        cipher.init(Cipher.DECRYPT_MODE, wrapper, new GCMParameterSpec(TAG_BYTES * 8, stored, 1, IV_BYTES));
        return cipher.doFinal(stored, 1 + IV_BYTES, KEY_BYTES + TAG_BYTES);
    }

    /**
     * Writes a copy under a new key of the keystore, and says whether it opens again. Only for a copy that holds nothing
     * or whose content is known, since what was there cannot be opened any more.
     */
    private boolean seal(int copy, byte[] secret) {
        try {
            KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE);
            generator.init(new KeyGenParameterSpec.Builder(alias(copy), KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(KEY_BYTES * 8)
                    .build());
            Cipher cipher = Cipher.getInstance(CIPHER);
            cipher.init(Cipher.ENCRYPT_MODE, generator.generateKey());
            byte[] encrypted = cipher.doFinal(secret);
            byte[] iv = cipher.getIV();
            if (iv.length != IV_BYTES || encrypted.length != KEY_BYTES + TAG_BYTES) {
                throw new GeneralSecurityException("unexpected sizes");
            }
            byte[] stored = new byte[FILE_BYTES];
            stored[0] = FORMAT;
            System.arraycopy(iv, 0, stored, 1, IV_BYTES);
            System.arraycopy(encrypted, 0, stored, 1 + IV_BYTES, encrypted.length);
            write(file(copy), stored);
        } catch (GeneralSecurityException | IOException | RuntimeException e) {
            Log.w(TAG, "copy " + copy + " was not written: " + e.getClass().getSimpleName());
            return false;
        }
        byte[] opened = open(copy);
        return opened != null && MessageDigest.isEqual(secret, opened);
    }

    /** Whole or not at all, and on the disk when it returns. */
    private static void write(File target, byte[] content) throws IOException {
        AtomicFile file = new AtomicFile(target);
        FileOutputStream out = file.startWrite();
        try {
            out.write(content);
            file.finishWrite(out);
        } catch (IOException e) {
            file.failWrite(out);
            throw e;
        }
    }
}
