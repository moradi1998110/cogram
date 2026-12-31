package org.telegram.cogram;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import eu.siacs.conversations.persistance.FileCodec;

/**
 * The engine's files, kept encrypted ({@link MediaCrypt}) once there is a content key: written through an encrypting
 * stream and renamed into place whole, read through a decrypting one, and given to code that needs a path as a view.
 *
 * A view, for code that takes only a path, is a plain copy in the app's private no-backup storage, deleted as the view
 * closes and at every start; every view closes as the app locks. Readers that take a stream or a file descriptor read
 * without it ({@link #readRange}, {@link MediaViews}).
 *
 * Files are named for their key by their own name, so a file moved to another name does not open.
 */
public final class MediaVault implements FileCodec.Codec {

    private static final String TAG = "MediaVault";
    /** Where writing encrypted is turned off at once, should it ever need to be: reading takes both kinds always. */
    private static final boolean WRITING = true;
    private static final String WRITING_SUFFIX = ".pgm-new";
    private static final String COPIES = "media-view";

    private static volatile MediaVault instance;

    private final Context context;
    private final ContentKey key;
    private final MediaKeys keys;
    private volatile boolean writing;
    private final Set<Closeable> views = Collections.synchronizedSet(new HashSet<>());

    private interface Closeable {
        void close();
    }

    private MediaVault(Context context) {
        this.context = context.getApplicationContext();
        this.key = ContentKey.of(this.context);
        this.keys = new MediaKeys(key);
    }

    /** Sets the engine's file codec; call before the engine starts. */
    public static synchronized MediaVault install(Context context) {
        if (instance == null) {
            instance = new MediaVault(context);
            instance.deleteCopies();
            UploadParts.forgetEarlier(instance.context);
            instance.wipeAtStart();
            // New files are written encrypted once there is a content key; Telegram reads them through the gateway.
            instance.setWriting(true);
            FileCodec.set(instance);
        }
        return instance;
    }

    public static MediaVault get() {
        return instance;
    }

    /** Whether new files are written encrypted: once the passcode made a content key, unless turned off. */
    public void setWriting(boolean value) {
        writing = WRITING && value;
    }

    public boolean isWriting() {
        return writing && key.exists();
    }

    // ---- FileCodec ----

    @Override
    public OutputStream openForWrite(File file) throws IOException {
        if (!isWriting()) {
            return new FileOutputStream(file);
        }
        File written = new File(file.getPath() + WRITING_SUFFIX);
        MediaCrypt.Writer writer = newWriter(written, file.getName());
        return new FilterOutputStream(writer) {
            private boolean closed;

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                out.write(b, off, len);
            }

            @Override
            public void close() throws IOException {
                if (closed) {
                    return;
                }
                closed = true;
                try {
                    out.close();
                } catch (IOException e) {
                    written.delete();
                    throw e;
                }
                // Whole, then in place: no reader ever sees half of it.
                if (!written.renameTo(file)) {
                    written.delete();
                    throw new IOException("not put in place");
                }
            }
        };
    }

    @Override
    public InputStream openForRead(File file) throws IOException {
        if (!MediaCrypt.isEncrypted(file)) {
            return new java.io.FileInputStream(file);
        }
        return new MediaCrypt.Reader(file, keys, file.getName()).stream();
    }

    @Override
    public long length(File file) {
        if (!MediaCrypt.isEncrypted(file)) {
            return file.length();
        }
        long plain = MediaCrypt.plainLength(file.length());
        return Math.max(0, plain);
    }

    @Override
    public FileCodec.View view(File file) throws IOException {
        if (!MediaCrypt.isEncrypted(file)) {
            return plainView(file, null);
        }
        // Read by descriptors decrypting in memory (Android 8 and later). A path to such a descriptor does not open
        // (Android 13 refuses /proc/self/fd/N of a proxy descriptor, as the db-benchmark tool shows), so a path is a
        // private copy, made only when asked for, deleted as the view closes.
        new MediaCrypt.Reader(file, keys, file.getName()).close(); // fails now, rather than later, where it does not open
        return new FileCodec.View() {
            private FileCodec.View copy;

            @Override
            public synchronized File file() throws IOException {
                if (copy == null) {
                    copy = copyView(new MediaCrypt.Reader(file, keys, file.getName()));
                }
                return copy.file();
            }

            @Override
            public android.os.ParcelFileDescriptor openDescriptor() throws IOException {
                if (android.os.Build.VERSION.SDK_INT >= 26) {
                    MediaCrypt.Reader reader = new MediaCrypt.Reader(file, keys, file.getName());
                    try {
                        return MediaViews.open(context, reader);
                    } catch (IOException | RuntimeException e) {
                        reader.close();
                        LockLog.event("media: no in-memory descriptor (" + e.getClass().getSimpleName() + "), a private copy instead");
                    }
                }
                return FileCodec.View.super.openDescriptor();
            }

            @Override
            public synchronized void close() {
                if (copy != null) {
                    copy.close();
                    copy = null;
                }
            }
        };
    }

    @Override
    public void seal(File file) throws IOException {
        sealFile(file, true);
    }

    /**
     * Encrypts a file written plain, in place. Where that fails while the key is shut, a file just received is deleted
     * rather than kept plain (dropUnsealed); one kept from before never is.
     */
    private void sealFile(File file, boolean dropUnsealed) throws IOException {
        if (!isWriting() || !file.isFile() || MediaCrypt.isEncrypted(file)) {
            return;
        }
        File written = new File(file.getPath() + WRITING_SUFFIX);
        try (InputStream in = new java.io.FileInputStream(file);
             OutputStream out = newWriter(written, file.getName())) {
            copy(in, out);
        } catch (IOException e) {
            written.delete();
            if (dropUnsealed && key.isShut()) {
                // Kept plain it would be readable while the app is locked: it goes, and is fetched again after.
                file.delete();
                LockLog.problem("media: a file received while locked could not be sealed and was deleted");
            }
            throw e;
        }
        if (!written.renameTo(file)) {
            written.delete();
            throw new IOException("not put in place");
        }
    }

    /**
     * Puts a file written plain in place under the target's name: encrypted while writing is on, then the plain one
     * deleted; as it is otherwise. False where it could not be, the plain one kept for the caller to delete.
     */
    public static boolean putInPlace(File plain, File target) {
        MediaVault vault = instance;
        if (vault == null || !vault.isWriting()) {
            return plain.renameTo(target);
        }
        File written = new File(target.getPath() + WRITING_SUFFIX);
        try (InputStream in = new java.io.FileInputStream(plain);
             OutputStream out = vault.newWriter(written, target.getName())) {
            copy(in, out);
        } catch (IOException e) {
            written.delete();
            return false;
        }
        if (!written.renameTo(target)) {
            written.delete();
            return false;
        }
        plain.delete();
        return true;
    }

    /** An encrypting writer into the file; nothing is left open or on the disk where the key cannot be wrapped. */
    private MediaCrypt.Writer newWriter(File written, String name) throws IOException {
        FileOutputStream out = new FileOutputStream(written);
        try {
            return new MediaCrypt.Writer(out, keys, name);
        } catch (IOException | RuntimeException e) {
            closeQuietly(out);
            written.delete();
            // No key to wrap with (shut, and no public key to trust): nothing is written, rather than plain.
            LockLog.problem("media: a file was not written, as its key could not be wrapped");
            throw e;
        }
    }

    /**
     * Up to limit bytes of the file's plain content from offset, whether it is kept plain or encrypted; fewer near
     * its end, none past it. Every byte given was checked against its segment's tag.
     */
    public static byte[] readRange(File file, long offset, int limit) throws IOException {
        if (offset < 0 || limit < 0) {
            throw new IOException("not a range");
        }
        MediaVault vault = instance;
        if (vault == null || !MediaCrypt.isEncrypted(file)) {
            try (java.io.RandomAccessFile input = new java.io.RandomAccessFile(file, "r")) {
                byte[] bytes = new byte[(int) Math.max(0, Math.min(limit, input.length() - offset))];
                input.seek(offset);
                input.readFully(bytes);
                return bytes;
            }
        }
        try (MediaCrypt.Reader reader = new MediaCrypt.Reader(file, vault.keys, file.getName())) {
            byte[] bytes = new byte[(int) Math.max(0, Math.min(limit, reader.length() - offset))];
            int done = 0;
            while (done < bytes.length) {
                int read = reader.read(offset + done, bytes, done, bytes.length - done);
                if (read <= 0) {
                    throw new IOException("ended early");
                }
                done += read;
            }
            return bytes;
        }
    }

    // ---- views ----

    private FileCodec.View plainView(File file, Closeable onClose) {
        return new FileCodec.View() {
            @Override
            public File file() {
                return file;
            }

            @Override
            public void close() {
                if (onClose != null) {
                    onClose.close();
                }
            }
        };
    }

    private FileCodec.View copyView(MediaCrypt.Reader reader) throws IOException {
        try (InputStream in = reader.stream()) { // closing it closes the reader, whatever happens
            File directory = new File(context.getNoBackupFilesDir(), COPIES);
            if (!directory.isDirectory() && !directory.mkdirs()) {
                throw new IOException("no place for a copy");
            }
            File copy = File.createTempFile("v", null, directory);
            Closeable closing = new Closeable() {
                @Override
                public void close() {
                    views.remove(this);
                    copy.delete();
                }
            };
            // Known before it is written, so that the app locking meanwhile closes it too.
            views.add(closing);
            try (OutputStream out = new FileOutputStream(copy)) {
                copy(in, out);
            } catch (IOException | RuntimeException e) {
                closing.close();
                throw e;
            }
            if (!views.contains(closing)) {
                closing.close();
                throw new IOException("closed while it was copied");
            }
            return plainView(copy, closing);
        }
    }

    /** Closes every view, as the app locks: what is playing stops, and nothing stays readable. */
    public int closeViews() {
        Closeable[] open;
        synchronized (views) {
            open = views.toArray(new Closeable[0]);
        }
        for (Closeable view : open) {
            view.close();
        }
        return open.length;
    }

    /** How many views are open, for the report. */
    public int openViews() {
        return views.size();
    }

    // ---- moving the engine's files kept plain from before ----

    /** What the migration asks of the app's side of the engine. */
    public interface Engine {
        /** The names (before the extension) of the files still being fetched or written: left for a later run. */
        Set<String> busy();

        /** The file is now encrypted: nothing may take its path as a plain file's any more. */
        void sealed(File file);

        /**
         * The file's key, sealed while locked, is wrapped anew: what could not be read of it then is read now.
         * Returns whether its sizes or length were read again.
         */
        boolean rewrapped(File file);
    }

    /** The posts' cached media (PostMedia), whose parts being fetched end in .part and uploads in .enc. */
    private static final String POSTS = "posts";

    /** The engine's own files (CogramGateway.isEngineFile). */
    private static final String ATTACHMENTS = "attachments";
    /** A file changed this recently may still be written, and is left for a later run. */
    private static final long SETTLED_MILLIS = 10 * 60 * 1000L;
    private volatile Engine engine;
    private final java.util.concurrent.atomic.AtomicBoolean migrating = new java.util.concurrent.atomic.AtomicBoolean();

    public void setEngine(Engine value) {
        engine = value;
    }

    /**
     * In the background and at low priority: encrypts the engine's files kept plain from before, wraps anew with the
     * open key the files' keys sealed while the app was locked, and deletes what a write cut short left. Stops as the
     * key shuts; runs again at the next opening.
     */
    public void migrate() {
        if (!isWriting() || key.isShut() || engine == null || !migrating.compareAndSet(false, true)) {
            return;
        }
        Thread thread = new Thread(() -> {
            try {
                migrateNow();
            } catch (RuntimeException e) {
                LockLog.problem("media: moving files stopped: " + e.getClass().getSimpleName());
            } finally {
                migrating.set(false);
            }
        }, "media-migrate");
        thread.setPriority(Thread.MIN_PRIORITY);
        thread.start();
    }

    private void migrateNow() {
        long started = android.os.SystemClock.elapsedRealtime();
        int[] counts = new int[5]; // sealed, rewrapped, left, failed, sizes read again
        Engine current = engine;
        if (current == null) {
            return;
        }
        // Asked once a run, not once a file: the engine's messages are looked through on its side's lock.
        Set<String> busy = current.busy();
        migrateTree(new File(context.getFilesDir(), ATTACHMENTS), counts, 0, busy);
        // The posts' pictures and videos, decrypted from the server into a cache (PostMedia): no message's.
        migrateTree(new File(context.getCacheDir(), POSTS), counts, 0, Collections.emptySet());
        if (counts[0] + counts[1] + counts[3] > 0) {
            LockLog.event("media: files encrypted " + counts[0] + ", keys wrapped anew " + counts[1] + ", left for later "
                    + counts[2] + ", failed " + counts[3] + ", sizes read again " + counts[4] + " in "
                    + (android.os.SystemClock.elapsedRealtime() - started) + " ms");
        }
    }

    private void migrateTree(File folder, int[] counts, int depth, Set<String> busy) {
        File[] children = folder.listFiles();
        if (children == null || depth > 8) {
            return;
        }
        for (File file : children) {
            Engine current = engine;
            if (key.isShut() || current == null) {
                return;
            }
            if (file.isDirectory()) {
                migrateTree(file, counts, depth + 1, busy);
                continue;
            }
            if (!file.isFile()) {
                continue;
            }
            boolean settled = System.currentTimeMillis() - file.lastModified() > SETTLED_MILLIS;
            if (file.getName().endsWith(".part") || file.getName().endsWith(".enc")) {
                continue;
            }
            if (file.getName().endsWith(WRITING_SUFFIX)) {
                // A write cut short: never put in place, and never plain.
                if (settled) {
                    file.delete();
                }
                continue;
            }
            try {
                if (!MediaCrypt.isEncrypted(file)) {
                    String name = file.getName();
                    int dot = name.indexOf('.');
                    if (!settled || busy.contains(dot > 0 ? name.substring(0, dot) : name)) {
                        counts[2]++;
                        continue;
                    }
                    sealFile(file, false);
                    if (MediaCrypt.isEncrypted(file)) {
                        counts[0]++;
                        current.sealed(file);
                    }
                } else if (MediaCrypt.activeMode(file) == MediaCrypt.MODE_SEALED) {
                    if (MediaCrypt.rewrap(file, keys, file.getName())) {
                        counts[1]++;
                        if (current.rewrapped(file)) {
                            counts[4]++;
                        }
                    }
                } else {
                    continue;
                }
            } catch (IOException e) {
                counts[3]++;
            }
            try {
                // Gently, so that what the user does goes first.
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    // ---- the working set: Telegram's plain copies of what was shown ----

    /** Telegram's own media folders, under the app's files (ImageLoader.createPrivateMediaPaths). */
    private static final String TELEGRAM_FILES = "Telegram";
    /** Telegram's frames of animations and stickers, in its cache. */
    private static final String FRAMES = "acache";
    private static final String WIPING = ".wipe-";
    /** A file Telegram has not finished loading (FileLoadOperation). */
    private static final String UNFINISHED = ".temp";
    private static final int CANCEL_WAIT_SECONDS = 2;
    private static final long WIPE_AGAIN_MILLIS = 5000;
    /** What Telegram keeps of shown media at the top of its cache: pictures, previews, pieces of video and sound. */
    private static final String[] CACHED_MEDIA = {".jpg", ".jpeg", ".png", ".webp", ".gif", ".mp4", ".webm", ".mov",
            ".ogg", ".oga", ".opus", ".mp3", ".m4a", ".wav", ".pdf", ".preload", ".pcache2"};

    /**
     * The lock's part for media: as the gate closes, views close; once the key left memory, Telegram's plain copies of
     * what was shown go, in the background, and its pictures in memory with them. Only where media is encrypted.
     */
    public static LockMachine.Part lockPart() {
        return new LockMachine.Part() {
            @Override
            public void close() {
                UnlockTimings.locking();
                MediaVault vault = instance;
                if (vault != null) {
                    vault.closeViews();
                }
            }

            @Override
            public void open() {
                MediaVault vault = instance;
                if (vault != null) {
                    // Files kept plain from before, and keys sealed while locked, are taken care of in the background.
                    vault.migrate();
                }
            }

            @Override
            public void afterLock() {
                MediaVault vault = instance;
                if (vault == null || !vault.key.exists()) {
                    return;
                }
                long started = android.os.SystemClock.elapsedRealtime();
                // First what still loads, or it would go on writing to files that are deleted below.
                cancelLoads();
                PostMedia.stopAll();
                int files = vault.wipeInPlace(System.currentTimeMillis());
                LockLog.event("media: working set wiped as the app locked, files " + files + " in "
                        + (android.os.SystemClock.elapsedRealtime() - started) + " ms");
                // Once more for a load that was writing its last part just now, unless the app is open again.
                org.telegram.messenger.Utilities.globalQueue.postRunnable(() -> {
                    if (vault.key.isShut()) {
                        vault.wipeInPlace(System.currentTimeMillis());
                    }
                }, WIPE_AGAIN_MILLIS);
                org.telegram.messenger.AndroidUtilities.runOnUIThread(() -> {
                    try {
                        org.telegram.messenger.ImageLoader.getInstance().clearMemory();
                    } catch (RuntimeException e) {
                        LockLog.problem("media: pictures in memory not cleared: " + e.getClass().getSimpleName());
                    }
                });
            }
        };
    }

    /** Cancels Telegram's loads in every account, and waits a moment until they were told. */
    private static void cancelLoads() {
        java.util.List<Integer> accounts = new java.util.ArrayList<>();
        for (int account = 0; account < org.telegram.messenger.UserConfig.MAX_ACCOUNT_COUNT; account++) {
            if (org.telegram.messenger.UserConfig.getInstance(account).isClientActivated()) {
                accounts.add(account);
            }
        }
        java.util.concurrent.CountDownLatch told = new java.util.concurrent.CountDownLatch(accounts.size());
        for (int account : accounts) {
            org.telegram.messenger.FileLoader.getInstance(account).cancelAllLoads(told::countDown);
        }
        try {
            if (!told.await(CANCEL_WAIT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)) {
                LockLog.problem("media: loads were not cancelled within " + CANCEL_WAIT_SECONDS + " s");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Deletes files older than cutoff that Telegram had not finished loading, with their notes of which parts are there.
     * The file goes first: Telegram ignores notes without a file, but would take a file without its notes for whole.
     */
    private int wipeUnfinished(long cutoff) {
        int count = 0;
        File cache = context.getCacheDir();
        File[] unfinished = cache.listFiles((folder, name) -> name.endsWith(UNFINISHED));
        if (unfinished != null) {
            for (File file : unfinished) {
                if (!file.isFile() || file.lastModified() >= cutoff || !file.delete()) {
                    continue;
                }
                count++;
                String name = file.getName().substring(0, file.getName().length() - UNFINISHED.length());
                for (String notes : new String[]{"_64.pt", "_64.iv"}) {
                    File left = new File(cache, name + notes);
                    if (left.exists() && !left.delete()) {
                        android.util.Log.w("MediaVault", "not deleted: the notes of an unfinished load");
                    }
                }
            }
        }
        return count;
    }

    /**
     * What an earlier run left of the working set goes before Telegram starts: its unfinished loads and its media
     * folders, which move aside, at once; those are deleted in the background with the media of its cache from before
     * this start.
     */
    private void wipeAtStart() {
        if (!key.exists()) {
            return;
        }
        long cutoff = System.currentTimeMillis();
        // Not in the background, where Telegram may already go on with one of them.
        wipeUnfinished(Long.MAX_VALUE);
        File files = context.getFilesDir();
        File telegram = new File(files, TELEGRAM_FILES);
        if (telegram.isDirectory() && !telegram.renameTo(new File(files, TELEGRAM_FILES + WIPING + cutoff))) {
            LockLog.problem("media: Telegram's media folder did not move aside; deleted in place");
        }
        Thread wipe = new Thread(() -> {
            long started = android.os.SystemClock.elapsedRealtime();
            int count = 0;
            File[] moved = files.listFiles((dir, name) -> name.startsWith(TELEGRAM_FILES + WIPING));
            if (moved != null) {
                for (File folder : moved) {
                    count += deleteTree(folder, files, Long.MAX_VALUE, true);
                }
            }
            count += wipeInPlace(cutoff);
            LockLog.event("media: working set from before this start wiped, files " + count + " in "
                    + (android.os.SystemClock.elapsedRealtime() - started) + " ms");
        }, "media-wipe");
        wipe.setPriority(Thread.MIN_PRIORITY);
        wipe.start();
    }

    /** Deletes the working set's files older than cutoff, keeping the folders Telegram holds on to. */
    private int wipeInPlace(long cutoff) {
        int count = wipeUnfinished(cutoff);
        File files = context.getFilesDir();
        File telegram = new File(files, TELEGRAM_FILES);
        File[] folders = telegram.listFiles();
        if (folders != null) {
            for (File folder : folders) {
                count += deleteTree(folder, files, cutoff, false);
            }
        }
        File cache = context.getCacheDir();
        count += deleteTree(new File(cache, FRAMES), cache, cutoff, false);
        // Drawings shared as files, the weather along a trip, and posts' media not whole yet: plain too.
        count += deleteTree(new File(cache, "drawings"), cache, cutoff, false);
        count += deleteTree(new File(files, "phogram_weather"), files, cutoff, false);
        File[] parts = new File(cache, POSTS).listFiles((folder, name) -> name.endsWith(".part"));
        if (parts != null) {
            for (File part : parts) {
                count += deleteTree(part, cache, cutoff, false);
            }
        }
        File[] cached = cache.listFiles();
        if (cached != null) {
            for (File file : cached) {
                // Not the app's own work in progress (cogram_*), such as a profile photo being published.
                if (file.isFile() && file.lastModified() < cutoff && isCachedMedia(file.getName())
                        && !file.getName().startsWith("cogram_") && file.delete()) {
                    count++;
                }
            }
        }
        return count;
    }

    private static boolean isCachedMedia(String name) {
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        for (String ending : CACHED_MEDIA) {
            if (lower.endsWith(ending)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Deletes the files under file older than cutoff, and the folder itself when asked; nothing outside root is
     * followed, should a link point out of it. Answers how many files went.
     */
    private static int deleteTree(File file, File root, long cutoff, boolean withFolders) {
        try {
            String inside = root.getCanonicalPath() + File.separator;
            if (!file.getCanonicalPath().startsWith(inside)) {
                return 0;
            }
        } catch (IOException e) {
            return 0;
        }
        if (file.isDirectory()) {
            int count = 0;
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    count += deleteTree(child, root, cutoff, withFolders);
                }
            }
            if (withFolders) {
                file.delete();
            }
            return count;
        }
        if (file.isFile() && file.lastModified() < cutoff && !file.getName().equals(".nomedia") && file.delete()) {
            return 1;
        }
        return 0;
    }

    /** Plain copies an earlier run left, should it have ended before closing them. */
    private void deleteCopies() {
        File[] left = new File(context.getNoBackupFilesDir(), COPIES).listFiles();
        if (left != null) {
            for (File file : left) {
                file.delete();
            }
        }
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[MediaCrypt.PLAIN];
        int read;
        while ((read = in.read(buffer)) > 0) {
            out.write(buffer, 0, read);
        }
    }

    private static void closeQuietly(java.io.Closeable closeable) {
        try {
            closeable.close();
        } catch (IOException e) {
            Log.w(TAG, "not closed: " + e.getClass().getSimpleName());
        }
    }
}
