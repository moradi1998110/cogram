package org.telegram.cogram;

import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;
import android.os.ProxyFileDescriptorCallback;
import android.os.storage.StorageManager;
import android.system.ErrnoException;
import android.system.OsConstants;

import androidx.annotation.RequiresApi;

import java.io.File;
import java.io.IOException;

/**
 * An encrypted media file as a read-only file descriptor that Android serves from this process (Android 8 and later):
 * each read decrypts, in memory, the segments it falls in, and a changed segment reads as an I/O error. Code that takes
 * only a path opens {@link #path} while the descriptor is open; the path is never kept, as its number is reused once
 * the descriptor closes.
 */
@RequiresApi(26)
final class MediaViews {

    private static HandlerThread thread;
    private static Handler handler;

    private MediaViews() {
    }

    /** The descriptor; closing it closes the reader too. On failure the reader is left open. */
    static ParcelFileDescriptor open(Context context, MediaCrypt.Reader reader) throws IOException {
        StorageManager storage = context.getSystemService(StorageManager.class);
        if (storage == null) {
            throw new IOException("no storage service");
        }
        return storage.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, new ProxyFileDescriptorCallback() {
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
                try {
                    reader.close();
                } catch (IOException ignored) {
                    // nothing more to release
                }
            }
        }, handler());
    }

    /** The path through which code that takes a path opens the descriptor, while it is open. */
    static File path(ParcelFileDescriptor descriptor) {
        return new File("/proc/self/fd/" + descriptor.getFd());
    }

    private static synchronized Handler handler() {
        if (handler == null) {
            thread = new HandlerThread("media-views");
            thread.start();
            handler = new Handler(thread.getLooper());
        }
        return handler;
    }
}
