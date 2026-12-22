package org.telegram.cogram;

import android.content.Context;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.tgnet.NativeByteBuffer;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Collects the parts of a file Telegram uploads, which may arrive out of order, until a request uses
 * it. Parts go to disk, since a video or a long voice message would not fit in memory, encrypted with a key that lives
 * only as long as the app runs.
 */
final class UploadParts {

    // An upload no request used within this time was abandoned, and its parts would never be freed.
    private static final long ABANDONED_AFTER_MS = 24 * 60 * 60 * 1000L;

    private static final String FOLDER = "cogram_uploads";
    private static final int KEY_BYTES = 32;
    private static final int IV_BYTES = 16;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final SecretKeySpec KEY = new SecretKeySpec(random(KEY_BYTES), "AES");

    private final File root = new File(ApplicationLoader.applicationContext.getCacheDir(), FOLDER);

    /**
     * Deletes what an earlier run left, which no key opens any more, and Telegram's notes of how far its uploads came,
     * so that it sends them from the start. Call before Telegram starts.
     */
    static void forgetEarlier(Context context) {
        File folder = new File(context.getCacheDir(), FOLDER);
        File[] left = folder.listFiles();
        if (left != null) {
            for (File upload : left) {
                delete(upload);
            }
        }
        // FileUploadOperation's.
        context.getSharedPreferences("uploadinfo", Context.MODE_PRIVATE).edit().clear().apply();
    }

    private static byte[] random(int length) {
        byte[] bytes = new byte[length];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    private static byte[] crypt(int mode, byte[] iv, byte[] bytes) throws IOException {
        try {
            Cipher cipher = Cipher.getInstance("AES/CTR/NoPadding");
            cipher.init(mode, KEY, new IvParameterSpec(iv));
            return cipher.doFinal(bytes);
        } catch (GeneralSecurityException e) {
            throw new IOException(e);
        }
    }

    /** What {@link #savePart} wrote to the file, decrypted; a part is at most half a megabyte. */
    private static byte[] readPart(File part) throws IOException {
        long length = part.length() - IV_BYTES;
        if (length < 0) {
            throw new IOException("a part is too short");
        }
        try (DataInputStream in = new DataInputStream(new FileInputStream(part))) {
            byte[] iv = new byte[IV_BYTES];
            in.readFully(iv);
            byte[] bytes = new byte[(int) length];
            in.readFully(bytes);
            return crypt(Cipher.DECRYPT_MODE, iv, bytes);
        }
    }

    synchronized void savePart(long fileId, int part, NativeByteBuffer bytes) {
        removeAbandoned();
        File directory = new File(root, Long.toString(fileId));
        if (!directory.isDirectory() && !directory.mkdirs()) {
            FileLog.e("cogram: could not create " + directory);
            return;
        }
        byte[] copy = new byte[bytes.limit()];
        bytes.buffer.position(0);
        bytes.buffer.get(copy);
        File file = new File(directory, Integer.toString(part));
        try (OutputStream out = new FileOutputStream(file)) {
            byte[] iv = random(IV_BYTES);
            out.write(iv);
            out.write(crypt(Cipher.ENCRYPT_MODE, iv, copy));
        } catch (IOException e) {
            FileLog.e(e);
            // Half a part would pass for a whole one.
            file.delete();
        }
    }

    /** The parts in their order, or null when none arrived or one before the last is missing. */
    private static File[] parts(File directory) {
        File[] parts = directory.listFiles();
        if (parts == null || parts.length == 0) {
            return null;
        }
        Arrays.sort(parts, (a, b) -> Integer.compare(Integer.parseInt(a.getName()), Integer.parseInt(b.getName())));
        if (Integer.parseInt(parts[parts.length - 1].getName()) != parts.length - 1) {
            FileLog.e("cogram: an upload misses parts, " + parts.length + " arrived");
            return null;
        }
        return parts;
    }

    /** Returns the whole file and forgets it, or null when it did not arrive whole. */
    synchronized byte[] take(long fileId) {
        File directory = new File(root, Long.toString(fileId));
        File[] parts = parts(directory);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            if (parts == null) {
                return null;
            }
            for (File part : parts) {
                out.write(readPart(part));
            }
            return out.toByteArray();
        } catch (IOException e) {
            FileLog.e(e);
            return null;
        } finally {
            delete(directory);
        }
    }

    /** Joins the parts into one file the caller owns and deletes, or returns null when it did not arrive whole. */
    synchronized File takeFile(long fileId) {
        File directory = new File(root, Long.toString(fileId));
        File[] parts = parts(directory);
        if (parts == null) {
            delete(directory);
            return null;
        }
        File joined = new File(root, fileId + ".joined");
        try (OutputStream out = new FileOutputStream(joined)) {
            for (File part : parts) {
                out.write(readPart(part));
            }
        } catch (IOException e) {
            FileLog.e(e);
            joined.delete();
            joined = null;
        }
        delete(directory);
        return joined;
    }

    private void removeAbandoned() {
        File[] uploads = root.listFiles();
        if (uploads == null) {
            return;
        }
        long now = System.currentTimeMillis();
        for (File upload : uploads) {
            if (now - upload.lastModified() > ABANDONED_AFTER_MS) {
                delete(upload);
            }
        }
    }

    private static void delete(File file) {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                child.delete();
            }
        }
        file.delete();
    }
}
