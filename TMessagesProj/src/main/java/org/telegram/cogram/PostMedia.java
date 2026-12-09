package org.telegram.cogram;

import android.content.Context;

import org.bouncycastle.crypto.engines.AESEngine;
import org.bouncycastle.crypto.io.CipherOutputStream;
import org.bouncycastle.crypto.modes.AEADBlockCipher;
import org.bouncycastle.crypto.modes.GCMBlockCipher;
import org.bouncycastle.crypto.params.AEADParameters;
import org.bouncycastle.crypto.params.KeyParameter;
import org.telegram.messenger.FileLog;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.http.AesGcmURL;
import eu.siacs.conversations.http.HttpConnectionManager;
import eu.siacs.conversations.xmpp.manager.HttpUploadManager;
import okhttp3.HttpUrl;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * The pictures and videos of posts: fetched once from their link with the engine's HTTP client, decrypted when the
 * link carries a key (aesgcm, as chats' files are), and kept in the app's cache, where Telegram reads them. A file is
 * kept only once its whole content checked out, so nothing a server altered is ever shown.
 */
final class PostMedia {

    private static final String DIRECTORY = "posts";
    private static final String AESGCM = "aesgcm://";
    private static final int TAG_BYTES = 16;
    private static final int KEY_BYTES = 32;
    private static final int IV_BYTES = 12;
    private static final long UPLOAD_MINUTES = 10;
    // One fetch at a time for each file, however many parts of it Telegram asks for at once.
    private static final ConcurrentHashMap<String, Object> FETCHING = new ConcurrentHashMap<>();

    private PostMedia() {
    }

    /** The file of a post's picture or video, fetched first if it is not here; null when it cannot be had. */
    static File file(Context context, Posts.Media media) {
        if (!Posts.isMediaUrl(media.url)) {
            return null;
        }
        File directory = new File(context.getCacheDir(), DIRECTORY);
        String name = sha256(media.url);
        File file = new File(directory, name);
        if (file.isFile()) {
            return file;
        }
        Object lock = FETCHING.computeIfAbsent(name, key -> new Object());
        synchronized (lock) {
            File part = new File(directory, name + ".part");
            try {
                if (file.isFile()) {
                    return file;
                }
                if (!directory.isDirectory() && !directory.mkdirs()) {
                    return null;
                }
                fetch(context, media.url, part);
                return part.renameTo(file) ? file : null;
            } catch (Exception e) {
                FileLog.e("cogram: post media not fetched", e);
                return null;
            } finally {
                part.delete();
                FETCHING.remove(name, lock);
            }
        }
    }

    /**
     * Uploads a picture or video of a post of ours through the server's HTTP upload (XEP-0363), encrypted with a new
     * key, and sets its link (with the key) on the media. The file then becomes the cached copy of that link, so our
     * post shows at once. Returns whether it is uploaded.
     */
    static boolean upload(Context context, Account account, File file, Posts.Media media) {
        File directory = new File(context.getCacheDir(), DIRECTORY);
        byte[] secret = new byte[IV_BYTES + KEY_BYTES];
        new SecureRandom().nextBytes(secret);
        File encrypted = new File(directory, sha256(file.getAbsolutePath() + System.nanoTime()) + ".enc");
        try {
            if (account == null || !directory.isDirectory() && !directory.mkdirs()) {
                return false;
            }
            AEADBlockCipher cipher = GCMBlockCipher.newInstance(AESEngine.newInstance());
            cipher.init(true, new AEADParameters(new KeyParameter(Arrays.copyOfRange(secret, IV_BYTES, secret.length)),
                    TAG_BYTES * 8, Arrays.copyOfRange(secret, 0, IV_BYTES)));
            try (InputStream in = new FileInputStream(file);
                 OutputStream out = new CipherOutputStream(new FileOutputStream(encrypted), cipher)) {
                copy(in, out, Posts.MAX_FILE_BYTES);
            }
            HttpUploadManager uploads = account.getXmppConnection().getManager(HttpUploadManager.class);
            HttpUrl uploaded = uploads.upload(encrypted, "application/octet-stream", null).get(UPLOAD_MINUTES, TimeUnit.MINUTES);
            media.url = AesGcmURL.toAesGcmUrl(uploaded.newBuilder().fragment(hex(secret)).build());
            if (!Posts.isMediaUrl(media.url)) {
                return false;
            }
            File cached = new File(directory, sha256(media.url));
            if (!file.renameTo(cached)) {
                file.delete();
            }
            return true;
        } catch (Exception e) {
            FileLog.e("cogram: post media not uploaded", e);
            return false;
        } finally {
            encrypted.delete();
        }
    }

    /** Writes the content of a link to a file, decrypting it with the key the link carries. */
    private static void fetch(Context context, String url, File out) throws IOException {
        boolean encrypted = url.regionMatches(true, 0, AESGCM, 0, AESGCM.length());
        int hash = url.indexOf('#');
        String address = encrypted ? "https://" + url.substring(AESGCM.length(), hash) : hash < 0 ? url : url.substring(0, hash);
        Request request = new Request.Builder().url(address).build();
        try (Response response = HttpConnectionManager.okHttpClient(context).newCall(request).execute()) {
            ResponseBody body = response.body();
            if (!response.isSuccessful() || body == null) {
                throw new IOException("HTTP " + response.code());
            }
            OutputStream sink = new FileOutputStream(out);
            if (encrypted) {
                byte[] secret = hex(url.substring(hash + 1));
                byte[] iv = Arrays.copyOfRange(secret, 0, secret.length - KEY_BYTES);
                byte[] key = Arrays.copyOfRange(secret, secret.length - KEY_BYTES, secret.length);
                AEADBlockCipher cipher = GCMBlockCipher.newInstance(AESEngine.newInstance());
                cipher.init(false, new AEADParameters(new KeyParameter(key), TAG_BYTES * 8, iv));
                // Closing checks the tag, and throws when the content was altered.
                sink = new CipherOutputStream(sink, cipher);
            }
            try (InputStream in = body.byteStream(); OutputStream o = sink) {
                copy(in, o, Posts.MAX_FILE_BYTES + TAG_BYTES);
            }
        }
    }

    /** Copies a stream, refusing one longer than a post's file may be. */
    private static void copy(InputStream in, OutputStream out, long max) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        long total = 0;
        for (int read = in.read(buffer); read != -1; read = in.read(buffer)) {
            total += read;
            if (total > max) {
                throw new IOException("post media too large");
            }
            out.write(buffer, 0, read);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder text = new StringBuilder();
        for (byte b : bytes) {
            text.append(String.format(Locale.ROOT, "%02x", b));
        }
        return text.toString();
    }

    private static byte[] hex(String text) {
        byte[] bytes = new byte[text.length() / 2];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) Integer.parseInt(text.substring(i * 2, i * 2 + 2), 16);
        }
        return bytes;
    }

    /** A file's name from its link, so a link (and its key) is never written to the disk as a name. */
    private static String sha256(String text) {
        try {
            return hex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
