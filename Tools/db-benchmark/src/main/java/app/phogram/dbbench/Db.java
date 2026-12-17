package app.phogram.dbbench;

import android.database.Cursor;

import java.io.File;

/** The few calls the measurement needs, over Android's own SQLite and over SQLCipher alike. */
interface Db extends AutoCloseable {

    void exec(String sql, Object... args);

    /** The caller closes the cursor. */
    Cursor query(String sql, String... args);

    /** Runs the work in one transaction, rolled back if it throws. */
    void transaction(Runnable work);

    @Override
    void close();

    /** Opens, or creates, the database in a file. */
    interface Opener {
        Db open(File file, boolean wal);
    }

    /** The first column of the first row, or null when there is no row. */
    default String scalar(String sql, String... args) {
        try (Cursor cursor = query(sql, args)) {
            return cursor.moveToFirst() ? cursor.getString(0) : null;
        }
    }
}
