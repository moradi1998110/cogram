package app.phogram.dbbench;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import java.io.File;

/** Android's own SQLite, which the engine uses today. */
final class SystemDb implements Db {

    private final SQLiteDatabase db;

    private SystemDb(SQLiteDatabase db) {
        this.db = db;
    }

    static Db open(File file, boolean wal) {
        int flags = SQLiteDatabase.CREATE_IF_NECESSARY | (wal ? SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING : 0);
        return new SystemDb(SQLiteDatabase.openDatabase(file.getPath(), null, flags));
    }

    @Override
    public void exec(String sql, Object... args) {
        db.execSQL(sql, args);
    }

    @Override
    public Cursor query(String sql, String... args) {
        return db.rawQuery(sql, args);
    }

    @Override
    public void transaction(Runnable work) {
        db.beginTransaction();
        try {
            work.run();
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    @Override
    public void close() {
        db.close();
    }
}
