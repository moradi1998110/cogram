package app.phogram.dbbench;

import android.database.Cursor;

import net.zetetic.database.sqlcipher.SQLiteConnection;
import net.zetetic.database.sqlcipher.SQLiteDatabase;
import net.zetetic.database.sqlcipher.SQLiteDatabaseHook;

import java.io.File;
import java.nio.charset.StandardCharsets;

/** SQLCipher's SQLite: encrypted with a key, or plain without one, which tells the encryption's cost from the library's. */
final class CipherDb implements Db {

    /** Keeps more decrypted pages in memory than SQLite's 2 MB, set on every connection of the database. */
    private static final SQLiteDatabaseHook LARGE_CACHE = new SQLiteDatabaseHook() {
        @Override
        public void preKey(SQLiteConnection connection) {
        }

        @Override
        public void postKey(SQLiteConnection connection) {
            connection.execute("PRAGMA cache_size=-8192", null, null);
        }
    };

    private final SQLiteDatabase db;

    private CipherDb(SQLiteDatabase db) {
        this.db = db;
    }

    /** @param key the raw key from {@link #rawKey}, or null for a plain database */
    static Db open(File file, boolean wal, String key) {
        return open(file, wal, key, null);
    }

    /** As the app opens its own: a larger cache, write-ahead logging, and every change on the disk. */
    static Db openTuned(File file, boolean wal, String key) {
        Db db = open(file, true, key, LARGE_CACHE);
        db.exec("PRAGMA synchronous=FULL");
        return db;
    }

    private static Db open(File file, boolean wal, String key, SQLiteDatabaseHook hook) {
        int flags = SQLiteDatabase.CREATE_IF_NECESSARY | (wal ? SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING : 0);
        byte[] password = key == null ? new byte[0] : key.getBytes(StandardCharsets.US_ASCII);
        return new CipherDb(SQLiteDatabase.openDatabase(file.getPath(), password, null, flags, null, hook));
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
