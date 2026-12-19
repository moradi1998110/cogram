package org.telegram.cogram;

import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;
import android.os.ProxyFileDescriptorCallback;
import android.os.storage.StorageManager;
import android.system.ErrnoException;
import android.system.OsConstants;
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
 * A view is a file descriptor Android serves from this process ({@link StorageManager#openProxyFileDescriptor}, Android
 * 8 and later): every read of it decrypts the segment it falls in, in memory, so no plain copy reaches the disk. On older
 * Android, or where that fails, it is a plain copy in the app's private no-backup storage, deleted as the view closes and
 * at every start. Every view closes as the app locks.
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
    private HandlerThread proxyThread;
    private Handler proxyHandler;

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
        MediaCrypt.Reader reader = new MediaCrypt.Reader(file, keys, file.getName());
        if (Build.VERSION.SDK_INT >= 26) {
            try {
                return proxyView(reader);
            } catch (IOException | RuntimeException e) {
                LockLog.event("media: no in-memory view (" + e.getClass().getSimpleName() + "), a private copy instead");
            }
        }
        return copyView(reader);
    }

    @Override
    public void seal(File file) throws IOException {
        if (!isWriting() || !file.isFile() || MediaCrypt.isEncrypted(file)) {
            return;
        }
        File written = new File(file.getPath() + WRITING_SUFFIX);
        try (InputStream in = new java.io.FileInputStream(file);
             OutputStream out = newWriter(written, file.getName())) {
            copy(in, out);
        } catch (IOException e) {
            written.delete();
            if (key.isShut()) {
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

    @androidx.annotation.RequiresApi(26)
    private FileCodec.View proxyView(MediaCrypt.Reader reader) throws IOException {
        StorageManager storage = context.getSystemService(StorageManager.class);
        ParcelFileDescriptor descriptor = storage.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY,
                new ProxyFileDescriptorCallback() {
                    @Override
                    public long onGetSize() {
                        return reader.length();
                    }

                    @Override
                    public int onRead(long offset, int size, byte[] data) throws ErrnoException {
                        try {
                            int total = 0;
                            while (total < size) {
                                int read = reader.read(offset + total, data, total, size - total);
                                if (read <= 0) {
                                    break;
                                }
                                total += read;
                            }
                            return total;
                        } catch (IOException e) {
                            throw new ErrnoException("read", OsConstants.EIO);
                        }
                    }

                    @Override
                    public void onRelease() {
                        closeQuietly(reader);
                    }
                }, proxyHandler());
        Closeable closing = new Closeable() {
            @Override
            public void close() {
                views.remove(this);
                try {
                    descriptor.close();
                } catch (IOException ignored) {
                    // released either way
                }
            }
        };
        views.add(closing);
        return plainView(new File("/proc/self/fd/" + descriptor.getFd()), closing);
    }

    private FileCodec.View copyView(MediaCrypt.Reader reader) throws IOException {
        File copy;
        try (InputStream in = reader.stream()) { // closing it closes the reader, whatever happens
            File directory = new File(context.getNoBackupFilesDir(), COPIES);
            if (!directory.isDirectory() && !directory.mkdirs()) {
                throw new IOException("no place for a copy");
            }
            copy = File.createTempFile("v", null, directory);
            try (OutputStream out = new FileOutputStream(copy)) {
                copy(in, out);
            } catch (IOException | RuntimeException e) {
                copy.delete();
                throw e;
            }
        }
        Closeable closing = new Closeable() {
            @Override
            public void close() {
                views.remove(this);
                copy.delete();
            }
        };
        views.add(closing);
        return plainView(copy, closing);
    }

    private synchronized Handler proxyHandler() {
        if (proxyHandler == null) {
            proxyThread = new HandlerThread("media-views");
            proxyThread.start();
            proxyHandler = new Handler(proxyThread.getLooper());
        }
        return proxyHandler;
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
