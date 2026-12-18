package org.telegram.cogram;

import android.content.Context;
import android.content.ContextWrapper;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

import eu.siacs.conversations.persistance.EncryptedOpenHelper;

/** Checks the app's own {@link DataMove} and database opening, with databases as Android's SQLite leaves them. */
public final class DataMoveCheck {

    private static final String[] NAMES = {"first", "second.db", "missing"};
    private static final int ROWS = 500;

    /** Each check's failure, or null where it passed. */
    private final Map<String, String> checks = new LinkedHashMap<>();
    private final File directory;
    private final Context context;
    private final DataKey key;

    private DataMoveCheck(Context context, File directory) {
        this.directory = directory;
        this.key = new DataKey(directory, "move");
        this.context = new ContextWrapper(context) {
            @Override
            public File getDatabasePath(String name) {
                return new File(directory, name);
            }
        };
    }

    /** The app's copy of one database, for the benchmark to compare and time. */
    public static void copy(File plain, File encrypted, String password) throws IOException {
        DataMove.copy(plain, encrypted, password.getBytes(StandardCharsets.US_ASCII));
    }

    public static Map<String, String> run(Context context) throws Exception {
        File directory = new File(context.getCacheDir(), "moves");
        directory.mkdirs();
        DataMoveCheck check = new DataMoveCheck(context, directory);
        EncryptedOpenHelper.setKeys(name -> null);
        try {
            check.key.load();
            check.moves();
            check.failure();
            return check.checks;
        } finally {
            EncryptedOpenHelper.setKeys(name -> null);
            File[] files = directory.listFiles();
            if (files != null) {
                for (File file : files) {
                    file.delete();
                }
            }
            directory.delete();
        }
    }

    private void moves() throws Exception {
        // One keeps its last changes in the write-ahead log, as if the app was stopped.
        SQLiteDatabase first = create("first", true);
        create("second.db", false).close();
        File stopped = encrypted("first");
        write(stopped, "what a stopped move left");
        File log = new File(directory, "first-wal");
        check("log_has_changes", log.length() > 0);
        File kept = new File(directory, "kept");
        File keptLog = new File(directory, "kept-log");
        copyFile(new File(directory, "first"), kept);
        copyFile(log, keptLog);
        first.close();
        // Closing took the log into the database; put both back as they were.
        copyFile(kept, new File(directory, "first"));
        copyFile(keptLog, log);

        DataMove.copyAll(directory, NAMES, key);
        check("missing_not_made", !encrypted("missing").exists());
        check("plain_stays", new File(directory, "first").exists() && new File(directory, "second.db").exists());
        for (String name : new String[]{"first", "second.db"}) {
            byte[] password = EncryptedOpenHelper.password(key.derive(name));
            check(name + "_opens", DataMove.opens(encrypted(name), password));
            check(name + "_not_with_another", !DataMove.opens(encrypted(name), EncryptedOpenHelper.password(key.derive("other"))));
            check(name + "_still_there", encrypted(name).exists());
        }

        // Opened as the app opens them: the same rows, no upgrade, and the next number goes on from the last.
        EncryptedOpenHelper.setKeys(key::derive);
        try (Store store = new Store(context, "first")) {
            check("helper_rows", store.count() == ROWS);
            check("helper_not_made_anew", !store.made);
            check("helper_number_goes_on", store.add() == ROWS + 2);
            check("helper_journal", "wal".equals(store.text("PRAGMA journal_mode")));
            check("helper_synchronous", "2".equals(store.text("PRAGMA synchronous")));
        }
        try (Store store = new Store(context, "first")) {
            check("helper_kept_change", store.count() == ROWS + 1);
        }
        try (Store store = new Store(context, "fresh")) {
            store.add();
            check("fresh_is_encrypted", encrypted("fresh").exists() && !new File(directory, "fresh").exists());
        }
        EncryptedOpenHelper.setKeys(name -> null);
        try (Store store = new Store(context, "second.db")) {
            check("plain_without_key", store.count() == ROWS && !store.made);
        }
    }

    private void failure() throws Exception {
        File damaged = new File(directory, "second.db");
        write(damaged, "this is not a database, and has enough bytes to look like something that once was one, again and again and again and again");
        long size = damaged.length();
        String outcome = "nothing thrown";
        try {
            DataMove.copyAll(directory, NAMES, key);
        } catch (IOException | RuntimeException e) {
            outcome = null;
        }
        checks.put("damaged_refused", outcome);
        check("damaged_untouched", damaged.length() == size);
        check("damaged_leaves_no_copy", !encrypted("first").exists() && !encrypted("second.db").exists());
        check("others_untouched", new File(directory, "first").exists());
    }

    /** With a gap in its row numbers, text in Arabic, bytes, and empty values. */
    private SQLiteDatabase create(String name, boolean log) {
        SQLiteDatabase db = SQLiteDatabase.openDatabase(new File(directory, name).getPath(), null,
                SQLiteDatabase.CREATE_IF_NECESSARY | (log ? SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING : 0));
        db.execSQL(Store.TABLE);
        db.execSQL("CREATE UNIQUE INDEX names ON things(name)");
        for (int i = 0; i <= ROWS; i++) {
            db.execSQL("INSERT INTO things(name, data, size) VALUES(?,?,?)",
                    new Object[]{i % 7 == 0 ? null : "اسم \" ' " + i, new byte[]{0, (byte) i, -1}, i % 5 == 0 ? null : i / 3.0});
        }
        db.execSQL("DELETE FROM things WHERE id = 100");
        db.setVersion(Store.VERSION);
        return db;
    }

    private File encrypted(String name) {
        return new File(directory, EncryptedOpenHelper.encryptedName(name));
    }

    private void check(String name, boolean passed) {
        checks.put("move_" + name, passed ? null : "not so");
    }

    private static void copyFile(File from, File to) throws IOException {
        byte[] buffer = new byte[1 << 16];
        try (FileInputStream in = new FileInputStream(from); FileOutputStream out = new FileOutputStream(to)) {
            for (int read = in.read(buffer); read > 0; read = in.read(buffer)) {
                out.write(buffer, 0, read);
            }
        }
    }

    private static void write(File file, String text) throws IOException {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    /** A database opened the way the app's are. */
    private static final class Store extends EncryptedOpenHelper {

        static final String TABLE = "CREATE TABLE things(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT, data BLOB, size REAL)";
        static final int VERSION = 3;

        boolean made;

        Store(Context context, String name) {
            super(context, name, VERSION);
        }

        @Override
        public void onCreate(net.zetetic.database.sqlcipher.SQLiteDatabase db) {
            made = true;
            db.execSQL(TABLE);
        }

        @Override
        public void onUpgrade(net.zetetic.database.sqlcipher.SQLiteDatabase db, int oldVersion, int newVersion) {
            made = true;
        }

        long count() {
            return Long.parseLong(text("SELECT count(*) FROM things"));
        }

        long add() {
            getWritableDatabase().execSQL("INSERT INTO things(name) VALUES('new')");
            return Long.parseLong(text("SELECT max(id) FROM things"));
        }

        String text(String sql) {
            // In a transaction, so that the connection that writes answers.
            net.zetetic.database.sqlcipher.SQLiteDatabase db = getWritableDatabase();
            db.beginTransaction();
            try (Cursor cursor = db.rawQuery(sql, new String[0])) {
                return cursor.moveToFirst() ? cursor.getString(0) : null;
            } finally {
                db.endTransaction();
            }
        }
    }
}
