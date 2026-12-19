package org.telegram.cogram;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;

import org.bouncycastle.crypto.engines.AESEngine;
import org.bouncycastle.crypto.io.CipherOutputStream;
import org.bouncycastle.crypto.modes.AEADBlockCipher;
import org.bouncycastle.crypto.modes.GCMBlockCipher;
import org.bouncycastle.crypto.params.AEADParameters;
import org.bouncycastle.crypto.params.KeyParameter;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;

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
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Locale;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.http.AesGcmURL;
import eu.siacs.conversations.http.HttpConnectionManager;
import eu.siacs.conversations.xmpp.manager.HttpUploadManager;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.RequestBody;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * The pictures and videos of posts: fetched once from their link with the engine's HTTP client, decrypted when the
 * link carries a key (aesgcm, as chats' files are), and kept in the app's cache, where Telegram reads them. A file is
 * kept only once its whole content checked out. A video plays from what is decrypted so far, so a server that altered
 * it could have some frames shown before the check stops it; a picture is shown only once whole and checked.
 */
final class PostMedia {

    private static final String DIRECTORY = "posts";
    private static final String AESGCM = "aesgcm://";
    private static final int TAG_BYTES = 16;
    private static final int KEY_BYTES = 32;
    private static final int IV_BYTES = 12;
    private static final long UPLOAD_MINUTES = 10;
    private static final int UPLOAD_TIMEOUT_SECONDS = 60;
    // A server may answer a while after the whole file reached it, while it stores it.
    private static final int ANSWER_TIMEOUT_SECONDS = 180;
    private static final int UPLOAD_TRIES = 3;
    private static final long RETRY_MS = 5_000;
    private static final String OCTET_STREAM = "application/octet-stream";
    static final int THUMB_SIDE = 64;
    private static final long STALL_MS = 30_000;
    private static final long POLL_MS = 200;
    // One download for each file, however many parts of it Telegram asks for at once.
    private static final ConcurrentHashMap<String, Download> DOWNLOADS = new ConcurrentHashMap<>();
    private static final long MAX_BYTES = 300L * 1024 * 1024;
    private static final long TRIM_TO_BYTES = 200L * 1024 * 1024;
    private static final long MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000;
    private static final long TRIM_EVERY_MS = 60L * 60 * 1000;
    private static final java.util.concurrent.atomic.AtomicLong TRIMMED = new java.util.concurrent.atomic.AtomicLong();
    // A download nobody asked for a part of in this long stops; it starts over when asked again.
    private static final long IDLE_MS = 60_000;
    // Videos and pictures download apart, so a long video never holds up a picture.
    private static final ExecutorService VIDEOS = Executors.newFixedThreadPool(2);
    private static final ExecutorService PICTURES = Executors.newFixedThreadPool(3);

    private PostMedia() {
    }

    /**
     * The file of a post's picture or video once its first {@code end} bytes are here, so a video plays while it
     * loads: the whole file once it checked out, or the part decrypted so far. Starts the download once; null when
     * the file cannot be had, or it failed its check (a part already read then goes no further).
     */
    static File file(Context context, Posts.Media media, long end) {
        if (!Posts.isMediaUrl(media.url)) {
            return null;
        }
        File directory = new File(context.getCacheDir(), DIRECTORY);
        trim(directory);
        String name = sha256(media.url);
        File file = new File(directory, name);
        if (file.isFile()) {
            used(file);
            return file;
        }
        if (!directory.isDirectory() && !directory.mkdirs()) {
            return null;
        }
        Download download = DOWNLOADS.computeIfAbsent(name, key -> {
            Download started = new Download(context, media.url, new File(directory, name + ".part"), file, name);
            (media.isVideo() ? VIDEOS : PICTURES).execute(started);
            return started;
        });
        long seen = -1;
        long deadline = 0;
        synchronized (download) {
            while (true) {
                if (download.done) {
                    return download.ok && file.isFile() ? file : null;
                }
                long have = download.part.length();
                if (have >= end) {
                    return download.part;
                }
                long now = System.currentTimeMillis();
                // Someone still waits for it, so it keeps downloading.
                download.asked = now;
                // Waits while the file keeps coming, and gives up once it stalls.
                if (have != seen) {
                    seen = have;
                    deadline = now + STALL_MS;
                } else if (now > deadline) {
                    return null;
                }
                try {
                    download.wait(POLL_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
        }
    }

    /** Marks a file as just used, so the cache keeps it over files not used for longer (once an hour at most). */
    private static void used(File file) {
        long now = System.currentTimeMillis();
        if (now - file.lastModified() > TRIM_EVERY_MS) {
            file.setLastModified(now);
        }
    }

    /**
     * Keeps the cache of posts' files small, once an hour at most: files not used for a week go, and while they take
     * more than {@link #MAX_BYTES} the least recently used go too, down to {@link #TRIM_TO_BYTES}. What is left over
     * from a download or upload cut short goes as well; a download under way is never touched. A file gone is
     * fetched again when asked for.
     */
    private static void trim(File directory) {
        long now = System.currentTimeMillis();
        long last = TRIMMED.get();
        if (now - last < TRIM_EVERY_MS || !TRIMMED.compareAndSet(last, now)) {
            return;
        }
        File[] files = directory.listFiles();
        if (files == null) {
            return;
        }
        ArrayList<File> kept = new ArrayList<>();
        long total = 0;
        for (File file : files) {
            String name = file.getName();
            boolean part = name.endsWith(".part");
            if (part && DOWNLOADS.containsKey(name.substring(0, name.length() - ".part".length()))) {
                continue;
            }
            long age = now - file.lastModified();
            if (part || name.endsWith(".enc") && age > TRIM_EVERY_MS || age > MAX_AGE_MS) {
                file.delete();
            } else if (!name.endsWith(".enc")) {
                kept.add(file);
                total += file.length();
            }
        }
        if (total <= MAX_BYTES) {
            return;
        }
        java.util.Collections.sort(kept, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
        for (int i = 0; i < kept.size() && total > TRIM_TO_BYTES; i++) {
            total -= kept.get(i).length();
            kept.get(i).delete();
        }
    }

    /** One download of a file, decrypted into its part file as it comes, which becomes the file once it checked out. */
    private static final class Download implements Runnable {
        final Context context;
        final String url;
        final File part;
        final File file;
        final String name;
        volatile boolean done;
        volatile boolean ok;
        volatile long asked = System.currentTimeMillis();

        Download(Context context, String url, File part, File file, String name) {
            this.context = context;
            this.url = url;
            this.part = part;
            this.file = file;
            this.name = name;
        }

        @Override
        public void run() {
            try {
                fetch(context, url, part, () -> System.currentTimeMillis() - asked > IDLE_MS);
                // Kept encrypted once whole (MediaVault); the gateway hands its parts decrypted.
                ok = MediaVault.putInPlace(part, file);
            } catch (Exception e) {
                FileLog.e("cogram: post media not fetched", e);
            } finally {
                if (!ok) {
                    part.delete();
                }
                DOWNLOADS.remove(name, this);
                synchronized (this) {
                    done = true;
                    notifyAll();
                }
            }
        }
    }

    /**
     * A small JPEG of a picture, or of a video's first frame, for a post to carry so it shows at once (blurred) while
     * its file comes; null when one cannot be made small enough.
     */
    static byte[] thumb(File file, boolean video) {
        Bitmap bitmap = null;
        try {
            if (video) {
                MediaMetadataRetriever retriever = new MediaMetadataRetriever();
                try {
                    retriever.setDataSource(file.getAbsolutePath());
                    bitmap = retriever.getFrameAtTime(0);
                } finally {
                    retriever.release();
                }
            } else {
                BitmapFactory.Options options = new BitmapFactory.Options();
                options.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(file.getAbsolutePath(), options);
                options.inSampleSize = Math.max(1, Math.max(options.outWidth, options.outHeight) / (THUMB_SIDE * 4));
                options.inJustDecodeBounds = false;
                bitmap = BitmapFactory.decodeFile(file.getAbsolutePath(), options);
            }
            if (bitmap == null) {
                return null;
            }
            float scale = THUMB_SIDE / (float) Math.max(bitmap.getWidth(), bitmap.getHeight());
            Bitmap small = Bitmap.createScaledBitmap(bitmap, Math.max(1, Math.round(bitmap.getWidth() * scale)),
                    Math.max(1, Math.round(bitmap.getHeight() * scale)), true);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            small.compress(Bitmap.CompressFormat.JPEG, 60, out);
            if (small != bitmap) {
                small.recycle();
            }
            return out.size() <= Posts.MAX_THUMB_BYTES ? out.toByteArray() : null;
        } catch (Exception | OutOfMemoryError e) {
            FileLog.e("cogram: post preview not made", e);
            return null;
        } finally {
            if (bitmap != null) {
                bitmap.recycle();
            }
        }
    }

    /**
     * Uploads a picture or video of a post of ours through the server's HTTP upload (XEP-0363), encrypted with a new
     * key, and sets its link (with the key) on the media. The file then becomes the cached copy of that link, so our
     * post shows at once. Returns whether it is uploaded.
     */
    static boolean upload(Context context, Account account, File file, Posts.Media media, Batch batch) {
        File directory = new File(context.getCacheDir(), DIRECTORY);
        byte[] secret = new byte[IV_BYTES + KEY_BYTES];
        new SecureRandom().nextBytes(secret);
        File encrypted = new File(directory, sha256(file.getAbsolutePath() + System.nanoTime()) + ".enc");
        try {
            if (account == null || !directory.isDirectory() && !directory.mkdirs()) {
                return false;
            }
            if (media.isVideo()) {
                faststart(file);
            }
            AEADBlockCipher cipher = GCMBlockCipher.newInstance(AESEngine.newInstance());
            cipher.init(true, new AEADParameters(new KeyParameter(Arrays.copyOfRange(secret, IV_BYTES, secret.length)),
                    TAG_BYTES * 8, Arrays.copyOfRange(secret, 0, IV_BYTES)));
            try (InputStream in = new FileInputStream(file);
                 OutputStream out = new CipherOutputStream(new FileOutputStream(encrypted), cipher)) {
                copy(in, out, Posts.MAX_FILE_BYTES);
            }
            HttpUrl uploaded = send(context, account, encrypted, batch);
            media.url = AesGcmURL.toAesGcmUrl(uploaded.newBuilder().fragment(hex(secret)).build());
            if (!Posts.isMediaUrl(media.url)) {
                return false;
            }
            File cached = new File(directory, sha256(media.url));
            if (!MediaVault.putInPlace(file, cached)) {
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

    /**
     * Sends an encrypted file to an upload slot of the server, counting what is sent (see Batch). When the network
     * fails on the way, it is sent again to a new slot, a few times, waiting longer each time; a server's refusal is
     * not tried again.
     */
    private static HttpUrl send(Context context, Account account, File encrypted, Batch batch) throws Exception {
        // A phone's network stalls for a while at times, which the default of 10 seconds takes for a failure.
        OkHttpClient client = HttpConnectionManager.okHttpClient(context).newBuilder()
                .connectTimeout(UPLOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .writeTimeout(UPLOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(ANSWER_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .build();
        for (int attempt = 1; ; attempt++) {
            AtomicLong written = new AtomicLong();
            HttpUploadManager.Slot slot = null;
            try {
                // From the connection of now, which may have been made again since the last try.
                HttpUploadManager uploads = account.getXmppConnection().getManager(HttpUploadManager.class);
                slot = uploads.request(encrypted, OCTET_STREAM, encrypted.length()).get(UPLOAD_MINUTES, TimeUnit.MINUTES);
                Request request = new Request.Builder().url(slot.put).put(counted(encrypted, batch, written)).headers(slot.headers).build();
                try (Response response = client.newCall(request).execute()) {
                    if (response.code() >= 500) {
                        throw new IOException("HTTP " + response.code());
                    } else if (!response.isSuccessful()) {
                        throw new IllegalStateException("upload refused: HTTP " + response.code());
                    }
                }
                return slot.get;
            } catch (IOException | java.util.concurrent.TimeoutException | java.util.concurrent.ExecutionException e) {
                boolean whole = slot != null && written.get() == encrypted.length();
                if (attempt < UPLOAD_TRIES) {
                    FileLog.e("cogram: post media upload interrupted (" + (whole ? "unanswered" : "unsent") + "): " + e);
                    Thread.sleep(RETRY_MS * attempt);
                }
                // Sent whole but not answered: the server may have kept it all the same, which is asked before sending it again.
                if (whole && isStored(client, slot.get, encrypted.length())) {
                    return slot.get;
                }
                batch.undo(written.get());
                if (attempt >= UPLOAD_TRIES) {
                    throw e;
                }
            }
        }
    }

    /** Whether the server keeps a file of this size at this link. */
    private static boolean isStored(OkHttpClient client, HttpUrl url, long size) {
        try (Response response = client.newCall(new Request.Builder().url(url).head().build()).execute()) {
            return response.isSuccessful() && String.valueOf(size).equals(response.header("Content-Length"));
        } catch (IOException e) {
            return false;
        }
    }

    /** A file to send as a request's body, adding what is sent to the batch it is part of. */
    private static RequestBody counted(File file, Batch batch, AtomicLong written) {
        return new RequestBody() {
            @Override
            public MediaType contentType() {
                return MediaType.parse(OCTET_STREAM);
            }

            @Override
            public long contentLength() {
                return file.length();
            }

            @Override
            public void writeTo(okio.BufferedSink sink) throws IOException {
                // Written again when the connection is retried: what was counted before is taken back first.
                batch.undo(written.getAndSet(0));
                byte[] buffer = new byte[64 * 1024];
                try (InputStream in = new FileInputStream(file)) {
                    for (int read = in.read(buffer); read != -1; read = in.read(buffer)) {
                        sink.write(buffer, 0, read);
                        written.addAndGet(read);
                        batch.sent(read);
                    }
                }
            }
        };
    }

    /**
     * One post of ours being uploaded: its files' size and how much of it is sent. The Posts tab shows all of them as
     * one bar (see progress).
     */
    static final class Batch {
        private final long total;
        private final AtomicLong sent = new AtomicLong();
        private volatile long told;

        private Batch(long total) {
            this.total = Math.max(1, total);
        }

        private void sent(long bytes) {
            long now = sent.addAndGet(bytes);
            // The bar moves in steps of a hundredth, so the screen is not redrawn for every piece sent.
            if (now - told >= total / 100) {
                told = now;
                tell();
            }
        }

        /** Takes back what was counted of a file whose sending failed, to be sent again. */
        private void undo(long bytes) {
            if (bytes > 0) {
                told = sent.addAndGet(-bytes);
                tell();
            }
        }
    }

    private static final List<Batch> BATCHES = new CopyOnWriteArrayList<>();
    // What the Posts tab runs, on the UI thread, when the upload moves on; null while the tab is not open.
    static volatile Runnable onProgress;

    static Batch begin(long total) {
        Batch batch = new Batch(total);
        BATCHES.add(batch);
        tell();
        return batch;
    }

    static void end(Batch batch) {
        BATCHES.remove(batch);
        tell();
    }

    /** How much of our posts being uploaded is sent, from 0 to 1; -1 when none is. */
    static float progress() {
        long total = 0;
        long sent = 0;
        for (Batch batch : BATCHES) {
            total += batch.total;
            sent += Math.min(batch.sent.get(), batch.total);
        }
        return total == 0 ? -1f : sent / (float) total;
    }

    private static void tell() {
        Runnable listener = onProgress;
        if (listener != null) {
            AndroidUtilities.runOnUIThread(listener);
        }
    }

    /** Writes the content of a link to a file, decrypting it with the key the link carries. */
    private static void fetch(Context context, String url, File out, java.util.function.BooleanSupplier idle) throws IOException {
        boolean encrypted = url.regionMatches(true, 0, AESGCM, 0, AESGCM.length());
        int hash = url.indexOf('#');
        String address = encrypted ? "https://" + url.substring(AESGCM.length(), hash) : hash < 0 ? url : url.substring(0, hash);
        if (!MediaHosts.allows(address)) {
            throw new IOException("post media on a server that is not ours");
        }
        Request request = new Request.Builder().url(address).build();
        try (Response response = HttpConnectionManager.okHttpClient(context).newCall(request).execute()) {
            ResponseBody body = response.body();
            if (!response.isSuccessful() || body == null) {
                throw new IOException("HTTP " + response.code());
            }
            // Whether the server could serve a part of a file, which would let a video play from its end too.
            if (RANGES_TOLD.compareAndSet(false, true)) {
                FileLog.d("cogram: post media server ranges: " + response.header("Accept-Ranges"));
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
            try (InputStream in = new java.io.FilterInputStream(body.byteStream()) {
                @Override
                public int read(byte[] buffer, int offset, int length) throws IOException {
                    if (idle.getAsBoolean()) {
                        throw new IOException("post media no longer asked for");
                    }
                    return super.read(buffer, offset, length);
                }
            }; OutputStream o = sink) {
                copy(in, o, Posts.MAX_FILE_BYTES + TAG_BYTES);
            }
        }
    }

    // A video's index (the MP4 "moov" box) tells where its frames are; players read it first. Cameras and Telegram's
    // compression write it last, which a download from the start reaches only at the end, so the video would wait
    // for its whole file. It goes first instead, as qt-faststart does, with the frames' offsets moved by its size.
    private static final int MOOV = 0x6d6f6f76;
    private static final int MDAT = 0x6d646174;
    private static final int STCO = 0x7374636f;
    private static final int CO64 = 0x636f3634;
    private static final int[] CONTAINERS = {0x7472616b /* trak */, 0x6d646961 /* mdia */, 0x6d696e66 /* minf */, 0x7374626c /* stbl */};
    private static final long MAX_MOOV_BYTES = 16L * 1024 * 1024;
    private static final java.util.concurrent.atomic.AtomicBoolean RANGES_TOLD = new java.util.concurrent.atomic.AtomicBoolean();

    /** Puts a video's index before its frames, in place; a file already so, or not understood, stays as it is. */
    private static void faststart(File file) {
        File moved = new File(file.getPath() + ".fast");
        boolean done = false;
        try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
            long length = in.length();
            long moovAt = -1;
            long moovSize = 0;
            long mdatAt = -1;
            for (long at = 0; at + 8 <= length; ) {
                in.seek(at);
                long size = in.readInt() & 0xffffffffL;
                int type = in.readInt();
                long header = 8;
                if (size == 1) {
                    size = in.readLong();
                    header = 16;
                } else if (size == 0) {
                    size = length - at;
                }
                if (size < header || size > length - at) {
                    return;
                }
                if (type == MOOV) {
                    moovAt = at;
                    moovSize = size;
                } else if (type == MDAT && mdatAt < 0) {
                    mdatAt = at;
                }
                at += size;
            }
            if (moovAt < mdatAt || mdatAt < 0 || moovSize > MAX_MOOV_BYTES) {
                return;
            }
            byte[] moov = new byte[(int) moovSize];
            in.seek(moovAt);
            in.readFully(moov);
            // An index this big has a 64-bit size, which no phone's video needs.
            if (ByteBuffer.wrap(moov).getInt(0) == 1 || !shift(ByteBuffer.wrap(moov), 8, moov.length, moovSize, mdatAt, moovAt)) {
                return;
            }
            try (FileOutputStream out = new FileOutputStream(moved)) {
                FileChannel source = in.getChannel();
                FileChannel target = out.getChannel();
                transfer(source, 0, mdatAt, target);
                target.write(ByteBuffer.wrap(moov));
                transfer(source, mdatAt, moovAt - mdatAt, target);
                transfer(source, moovAt + moovSize, length - moovAt - moovSize, target);
            }
            done = moved.length() == length;
        } catch (IOException e) {
            FileLog.e("cogram: post video index not moved", e);
        } finally {
            if (done && moved.renameTo(file)) {
                FileLog.d("cogram: post video index moved to the front");
            } else {
                moved.delete();
            }
        }
    }

    /**
     * Moves by {@code by} the frames' offsets in the boxes between {@code from} and {@code to} of an index, going
     * into the boxes that hold them. Returns false for one it does not understand, or an offset outside the frames.
     */
    private static boolean shift(ByteBuffer index, int from, int to, long by, long low, long high) {
        for (int at = from; at + 8 <= to; ) {
            long size = index.getInt(at) & 0xffffffffL;
            int type = index.getInt(at + 4);
            if (size < 8 || size > to - at) {
                return false;
            }
            int end = at + (int) size;
            if (isContainer(type)) {
                if (!shift(index, at + 8, end, by, low, high)) {
                    return false;
                }
            } else if (type == STCO || type == CO64) {
                int width = type == STCO ? 4 : 8;
                long count = index.getInt(at + 12) & 0xffffffffL;
                if (at + 16 + count * width > end) {
                    return false;
                }
                for (int i = 0; i < count; i++) {
                    int position = at + 16 + i * width;
                    long offset = width == 4 ? index.getInt(position) & 0xffffffffL : index.getLong(position);
                    if (offset < low || offset >= high) {
                        return false;
                    }
                    offset += by;
                    if (width == 4) {
                        if (offset > 0xffffffffL) {
                            return false;
                        }
                        index.putInt(position, (int) offset);
                    } else {
                        index.putLong(position, offset);
                    }
                }
            }
            at = end;
        }
        return true;
    }

    private static boolean isContainer(int type) {
        for (int container : CONTAINERS) {
            if (container == type) {
                return true;
            }
        }
        return false;
    }

    private static void transfer(FileChannel source, long from, long count, FileChannel target) throws IOException {
        for (long sent = 0; sent < count; ) {
            long moved = source.transferTo(from + sent, count - sent, target);
            if (moved <= 0) {
                throw new IOException("video not copied");
            }
            sent += moved;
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
