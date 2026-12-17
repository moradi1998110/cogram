package app.phogram.dbbench;

import android.database.Cursor;

import net.zetetic.database.sqlcipher.SQLiteDatabase;

import java.io.File;
import java.nio.charset.StandardCharsets;

/** SQLCipher's SQLite: encrypted with a key, or plain without one, which tells the encryption's cost from the library's. */
final class CipherDb implements Db {

    private final SQLiteDatabase db;

    private CipherDb(SQLiteDatabase db) {
        this.db = db;
    }

    /** @param key the raw key from {@link #rawKey}, or null for a plain database */
    static Db open(File file, boolean wal, String key) {
        int flags = SQLiteDatabase.CREATE_IF_NECESSARY | (wal ? SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING : 0);
        byte[] password = key == null ? new byte[0] : key.getBytes(StandardCharsets.US_ASCII);
        return new CipherDb(SQLiteDatabase.openDatabase(file.getPath(), password, null, flags, null, null));
    }

    /** SQLCipher's notation for 32 bytes used as the key itself, without deriving one from a password. */
    static String rawKey(byte[] key) {
        StringBuilder text = new StringBuilder("x'");
        for (byte b : key) {
            text.append(Character.forDigit((b >> 4) & 0xf, 16)).append(Character.forDigit(b & 0xf, 16));
        }
        return text.append('\'').toString();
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
