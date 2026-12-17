package org.telegram.cogram;

import android.database.Cursor;

import net.zetetic.database.sqlcipher.SQLiteDatabase;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import eu.siacs.conversations.persistance.EncryptedOpenHelper;

/**
 * Copies plain databases into encrypted ones beside them and checks every row. The plain ones stay as they are: whoever
 * calls decides from when the copies count, so a stop at any moment loses nothing.
 */
final class DataMove {

    private DataMove() {
    }

    /** Copies those of the databases that exist. Throws, leaving no copy behind, unless every copy is whole. */
    static void copyAll(File directory, String[] names, DataKey key) throws IOException {
        try {
            for (String name : names) {
                File encrypted = new File(directory, EncryptedOpenHelper.encryptedName(name));
                // What a move that was stopped left.
                delete(encrypted);
                File plain = new File(directory, name);
                if (plain.exists()) {
                    copy(plain, encrypted, EncryptedOpenHelper.password(key.derive(name)));
                }
            }
        } catch (IOException | RuntimeException e) {
            for (String name : names) {
                delete(new File(directory, EncryptedOpenHelper.encryptedName(name)));
            }
            throw e;
        }
    }

    static void copy(File plain, File encrypted, byte[] password) throws IOException {
        List<String> searchIndexes = new ArrayList<>();
        // The file attached below is made under the same flags.
        try (SQLiteDatabase db = open(plain, new byte[0], SQLiteDatabase.CREATE_IF_NECESSARY)) {
            db.execSQL("ATTACH DATABASE ? AS moved KEY ?", new Object[]{encrypted.getPath(), new String(password, StandardCharsets.US_ASCII)});
            text(db, "SELECT sqlcipher_export('moved')");
            // sqlcipher_export leaves this one out.
            db.execSQL("PRAGMA moved.user_version = " + number(db, "PRAGMA main.user_version"));
            compare(db, searchIndexes);
            db.execSQL("DETACH DATABASE moved");
        }
        try (SQLiteDatabase db = open(encrypted, password, 0)) {
            // Built anew from the copied rows, because the old one can hold words of deleted messages.
            for (String index : searchIndexes) {
                db.execSQL("INSERT INTO " + quote(index) + "(" + quote(index) + ") VALUES('rebuild')");
            }
            require("ok".equals(text(db, "PRAGMA integrity_check")), "the copy is damaged");
            // Names the damaged pages, so no answer is a good one.
            require(text(db, "PRAGMA cipher_integrity_check") == null, "the copy does not decrypt");
        }
    }

    /** Whether the file opens with the key and holds a database. */
    static boolean opens(File encrypted, byte[] password) {
        // In the mode the app keeps its databases in.
        try (SQLiteDatabase db = open(encrypted, password, SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING)) {
            return number(db, "SELECT count(*) FROM sqlite_master") > 0;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** With the files SQLite keeps beside a database. */
    static void delete(File database) {
        SQLiteDatabase.deleteDatabase(database);
    }

    private static SQLiteDatabase open(File file, byte[] password, int flags) {
        // The library's own handler deletes a database it takes for a damaged one.
        return SQLiteDatabase.openDatabase(file.getPath(), password, null, SQLiteDatabase.OPEN_READWRITE | flags,
                (database, exception) -> { }, null);
    }

    /** Requires every row to be the same, and lists the full-text indexes, whose own tables are not compared. */
    private static void compare(SQLiteDatabase db, List<String> searchIndexes) throws IOException {
        String objects = "SELECT type, name, tbl_name, sql FROM ";
        require(number(db, "SELECT count(*) FROM (" + objects + "main.sqlite_master EXCEPT " + objects + "moved.sqlite_master)") == 0,
                "the tables are not the same");
        List<String> tables = new ArrayList<>();
        try (Cursor cursor = db.rawQuery("SELECT name, sql LIKE 'CREATE VIRTUAL TABLE%' FROM main.sqlite_master WHERE type='table'", new String[0])) {
            while (cursor.moveToNext()) {
                (cursor.getInt(1) != 0 ? searchIndexes : tables).add(cursor.getString(0));
            }
        }
        for (String index : searchIndexes) {
            tables.removeIf(table -> table.startsWith(index + "_"));
        }
        for (String table : tables) {
            // The rows of this one are matched by the table they count for, as its own numbers may change.
            StringBuilder same = new StringBuilder(table.equals("sqlite_sequence") ? "a.name = b.name" : "a.rowid = b.rowid");
            try (Cursor cursor = db.rawQuery("SELECT name FROM pragma_table_info(?)", new String[]{table})) {
                while (cursor.moveToNext()) {
                    String column = quote(cursor.getString(0));
                    same.append(" AND a.").append(column).append(" IS b.").append(column);
                }
            }
            long before = number(db, "SELECT count(*) FROM main." + quote(table));
            long after = number(db, "SELECT count(*) FROM moved." + quote(table));
            long equal = number(db, "SELECT count(*) FROM main." + quote(table) + " a JOIN moved." + quote(table) + " b ON " + same);
            require(before == after && before == equal, table + ": " + before + " rows, " + after + " copied, " + equal + " the same");
        }
    }

    private static void require(boolean condition, String failure) throws IOException {
        if (!condition) {
            throw new IOException(failure);
        }
    }

    private static String quote(String name) {
        return '"' + name.replace("\"", "\"\"") + '"';
    }

    private static long number(SQLiteDatabase db, String sql) {
        try (Cursor cursor = db.rawQuery(sql, new String[0])) {
            cursor.moveToFirst();
            return cursor.getLong(0);
        }
    }

    /** Null when there is no row. */
    private static String text(SQLiteDatabase db, String sql) {
        try (Cursor cursor = db.rawQuery(sql, new String[0])) {
            return cursor.moveToFirst() ? cursor.getString(0) : null;
        }
    }
}
