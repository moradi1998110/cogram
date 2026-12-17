package app.phogram.dbbench;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Copies a plain database written by Android's SQLite into an encrypted one, the way the app would, and checks that
 * nothing changed.
 */
final class Migration {

    private static final String[] TERMS = {Schema.ARABIC_TERM, Schema.ENGLISH_TERM, Schema.MARKER};

    /** Each check's failure, or null where it passed. */
    final Map<String, String> checks = new LinkedHashMap<>();
    double exportMillis;
    double rebuildMillis;
    /** Whether the copy kept the row numbers, which tie the full-text index to the messages. */
    boolean rowNumbersKept;
    /** Whether searching the copy worked before its index was rebuilt. */
    boolean searchKept;

    private Migration() {
    }

    static Migration run(File plain, File encrypted, String key, String wrongKey) throws Exception {
        Migration result = new Migration();
        try (Db db = SystemDb.open(plain, false)) {
            // Deleted messages leave gaps in the row numbers, as in any real history.
            db.exec("DELETE FROM messages WHERE rowid % 7 = 3");
        }
        long start = System.nanoTime();
        export(plain, encrypted, key);
        result.exportMillis = Timing.millis(System.nanoTime() - start);
        try (Db before = SystemDb.open(plain, false); Db after = CipherDb.open(encrypted, false, key)) {
            result.compare(before, after);
        }
        result.checks.put("plain_is_readable", contains(plain, Schema.MARKER) ? null : "no readable text in the plain file");
        result.checks.put("encrypted_is_not", contains(encrypted, Schema.MARKER) || contains(encrypted, "SQLite format 3")
                ? "readable text in the encrypted file" : null);
        result.checks.put("wrong_key", openWithWrongKey(encrypted, key, wrongKey));
        result.checks.put("android_cannot_read", openWithAndroid(encrypted));
        return result;
    }

    boolean passed() {
        for (String failure : checks.values()) {
            if (failure != null) return false;
        }
        return true;
    }

    private static void export(File plain, File encrypted, String key) {
        try (Db db = CipherDb.open(plain, false, null)) {
            db.exec("ATTACH DATABASE ? AS encrypted KEY ?", encrypted.getPath(), key);
            db.scalar("SELECT sqlcipher_export('encrypted')");
            // sqlcipher_export leaves this one out.
            db.exec("PRAGMA encrypted.user_version = " + db.scalar("PRAGMA main.user_version"));
            db.exec("DETACH DATABASE encrypted");
        }
    }

    private void compare(Db before, Db after) {
        rowNumbersKept = difference(before, after, "SELECT rowid, uuid FROM messages ORDER BY uuid") == null;
        searchKept = searchDifference(before, after) == null;
        long start = System.nanoTime();
        after.exec("INSERT INTO messages_index(messages_index) VALUES('rebuild')");
        rebuildMillis = Timing.millis(System.nanoTime() - start);

        checks.put("schema", difference(before, after, "SELECT type, name, tbl_name, sql FROM sqlite_master ORDER BY type, name"));
        checks.put("user_version", difference(before, after, "PRAGMA user_version"));
        checks.put("messages", messagesDifference(before, after));
        checks.put("conversations", difference(before, after, "SELECT * FROM conversations ORDER BY uuid"));
        checks.put("search", searchDifference(before, after));
        checks.put("integrity", unlessEqual("ok", after.scalar("PRAGMA integrity_check")));
        checks.put("cipher_integrity", unlessEqual(null, after.scalar("PRAGMA cipher_integrity_check")));
        checks.put("foreign_keys", unlessEqual(null, after.scalar("PRAGMA foreign_key_check")));
        checks.put("cipher_status", unlessEqual("1", after.scalar("PRAGMA cipher_status")));

        // The index must follow the messages, and hold nothing of a deleted one.
        Schema.repairTriggers(after);
        after.exec("UPDATE messages SET body='movedword' WHERE uuid=(SELECT min(uuid) FROM messages)");
        checks.put("update_trigger", Measurement.search(after, "movedword") == 1 ? null : "an edited message is not found");
        after.exec("DELETE FROM messages WHERE body='movedword'");
        checks.put("delete_trigger", Measurement.search(after, "movedword") == 0 ? null : "a deleted message is found");
        checks.put("index_after_changes", unlessEqual("ok", after.scalar("PRAGMA integrity_check")));
    }

    /** A wrong key must be refused, and must leave the file usable with the right one. */
    private static String openWithWrongKey(File file, String key, String wrongKey) {
        try (Db db = CipherDb.open(file, false, wrongKey)) {
            return "opened with a wrong key, " + db.scalar("SELECT count(*) FROM messages") + " messages";
        } catch (RuntimeException expected) {
            if (!file.exists()) return "the file was deleted";
            try (Db db = CipherDb.open(file, false, key)) {
                return unlessEqual("ok", db.scalar("PRAGMA quick_check"));
            }
        }
    }

    /**
     * What an older version of the app would meet. Android may delete a file it takes for a corrupt database, so this
     * opens a copy; it is why the app must give its encrypted databases new names.
     */
    private static String openWithAndroid(File file) throws IOException {
        File copy = new File(file.getPath() + ".copy");
        copy(file, copy);
        try (Db db = SystemDb.open(copy, false)) {
            return unlessEqual("0", db.scalar("SELECT count(*) FROM sqlite_master WHERE name='messages'"));
        } catch (RuntimeException expected) {
            return null;
        } finally {
            SQLiteDatabase.deleteDatabase(copy);
        }
    }

    private static String searchDifference(Db before, Db after) {
        for (String term : TERMS) {
            if (Measurement.search(before, term) == 0) return "nothing to find for " + term;
            String difference = difference(before, after, "SELECT messages.uuid FROM messages"
                    + " JOIN messages_index ON messages_index.rowid=messages.rowid"
                    + " WHERE messages_index.body MATCH ? ORDER BY messages.uuid", term);
            if (difference != null) return term + ": " + difference;
        }
        return null;
    }

    /** A chat at a time, because SQLCipher's cursor grows to hold a whole result instead of reading it in parts. */
    private static String messagesDifference(Db before, Db after) {
        for (int i = 0; i < Schema.CONVERSATIONS; i++) {
            String difference = difference(before, after, "SELECT * FROM messages WHERE conversationUuid=? ORDER BY uuid",
                    Schema.conversation(i));
            if (difference != null) return Schema.conversation(i) + ": " + difference;
        }
        return difference(before, after, "SELECT count(*) FROM messages");
    }

    /** Null when both give the same rows in the same order, otherwise the first difference. */
    private static String difference(Db before, Db after, String sql, String... args) {
        try (Cursor expected = before.query(sql, args); Cursor actual = after.query(sql, args)) {
            if (expected.getCount() != actual.getCount()) {
                return expected.getCount() + " rows became " + actual.getCount();
            }
            while (expected.moveToNext() && actual.moveToNext()) {
                for (int i = 0; i < expected.getColumnCount(); i++) {
                    String failure = expected.getType(i) == actual.getType(i)
                            ? unlessEqual(expected.getString(i), actual.getString(i)) : "another type";
                    if (failure != null) {
                        return "row " + expected.getPosition() + ", " + expected.getColumnName(i) + ": " + failure;
                    }
                }
            }
            return null;
        }
    }

    private static String unlessEqual(String expected, String actual) {
        return Objects.equals(expected, actual) ? null : "expected " + expected + ", got " + actual;
    }

    /** For words whose first letter does not come again inside them, which is true of the ones used here. */
    private static boolean contains(File file, String word) throws IOException {
        byte[] wanted = word.getBytes(StandardCharsets.US_ASCII);
        byte[] buffer = new byte[1 << 16];
        try (InputStream in = new FileInputStream(file)) {
            int matched = 0;
            int read;
            while ((read = in.read(buffer)) > 0) {
                for (int i = 0; i < read; i++) {
                    matched = buffer[i] == wanted[matched] ? matched + 1 : buffer[i] == wanted[0] ? 1 : 0;
                    if (matched == wanted.length) return true;
                }
            }
            return false;
        }
    }

    private static void copy(File from, File to) throws IOException {
        byte[] buffer = new byte[1 << 16];
        try (InputStream in = new FileInputStream(from); OutputStream out = new FileOutputStream(to)) {
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
        }
    }
}
