package eu.siacs.conversations.persistance;

import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Lets the app keep the engine's files encrypted: they are written and read through the codec, and code that needs a
 * path to the plain file gets a view of it for as long as it needs it. Without a codec files are read and written as
 * they are.
 */
public final class FileCodec {

    public interface Codec {
        /** A stream that stores what is written to it into the file, encoded. */
        OutputStream openForWrite(File file) throws IOException;

        /** The file's plain content; a file that is not encoded is read as it is. */
        InputStream openForRead(File file) throws IOException;

        /** The plain content's length. */
        long length(File file);

        /** A path to the plain content, valid until the view is closed. */
        View view(File file) throws IOException;

        /** Encodes a file that was written plain, in place; one already encoded is left as it is. */
        void seal(File file) throws IOException;
    }

    /** The plain content, to read by a file descriptor or by a path, until closed. */
    public interface View extends Closeable {
        /** A path to the plain content; it may be made on first asking, so readers that take a descriptor use that. */
        File file() throws IOException;

        /** A new read-only descriptor of the plain content, closed by the caller. */
        default android.os.ParcelFileDescriptor openDescriptor() throws IOException {
            return android.os.ParcelFileDescriptor.open(file(), android.os.ParcelFileDescriptor.MODE_READ_ONLY);
        }

        @Override
        void close();
    }

    private static volatile Codec codec;

    private FileCodec() {}

    public static void set(final Codec value) {
        codec = value;
    }

    public static OutputStream openForWrite(final File file) throws IOException {
        final Codec current = codec;
        return current == null ? new FileOutputStream(file) : current.openForWrite(file);
    }

    public static InputStream openForRead(final File file) throws IOException {
        final Codec current = codec;
        return current == null ? new FileInputStream(file) : current.openForRead(file);
    }

    public static long length(final File file) {
        final Codec current = codec;
        return current == null ? file.length() : current.length(file);
    }

    public static View view(final File file) throws IOException {
        final Codec current = codec;
        return current == null ? plainView(file) : current.view(file);
    }

    /** The file itself, read as it is. */
    public static View plainView(final File file) {
        return new View() {
            @Override
            public File file() {
                return file;
            }

            @Override
            public void close() {}
        };
    }

    public static void seal(final File file) throws IOException {
        final Codec current = codec;
        if (current != null) {
            current.seal(file);
        }
    }
}
