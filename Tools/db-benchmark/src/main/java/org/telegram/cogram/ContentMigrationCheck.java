package org.telegram.cogram;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.os.SystemClock;

import net.zetetic.database.sqlcipher.SQLiteDatabase;

import java.io.File;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Checks the app's own {@link ContentMigration} on a phone, against a table and search index made as the engine makes
 * them: old plain text is encrypted and reads back the same, the index forgets its words, nothing is done while the key
 * is shut or no passcode wraps it, and a second run finds nothing left.
 */
public final class ContentMigrationCheck {

    private static final int ROWS = 1000;
    private static final String WORD = "zebracrossing";

    private final Map<String, String> checks = new LinkedHashMap<>();

    public static Map<String, String> run(Context context) {
        File directory = new File(context.getCacheDir(), "content-migration");
        directory.mkdirs();
        File file = new File(directory, "history.db");
        ContentKey key = new ContentKey(directory, "migration-check");
        ContentMigrationCheck check = new ContentMigrationCheck();
        SQLiteDatabase db = null;
        try {
            key.reset();
            db = SQLiteDatabase.openDatabase(file.getPath(), "migration-check".getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                    null, SQLiteDatabase.CREATE_IF_NECESSARY, null, null);
            check.run(directory, db, key);
        } catch (Exception e) {
            check.checks.put("migration_run", e.toString());
        } finally {
            if (db != null) {
                db.close();
            }
            key.reset();
            SQLiteDatabase.deleteDatabase(file);
            directory.delete();
        }
        return check.checks;
    }

    private void expect(String name, boolean passed, String failure) {
        checks.put(name, passed ? null : failure);
    }

    private static String text(int row) {
        return "message " + row + " " + WORD + " مرحبا";
    }

    private void run(File directory, SQLiteDatabase db, ContentKey key) {
        // As in the engine's DatabaseBackend.
        db.execSQL("CREATE TABLE messages (uuid TEXT, body TEXT)");
        db.execSQL("CREATE VIRTUAL TABLE messages_index USING fts4 (uuid,body,notindexed=\"uuid\",content=\"messages\",tokenize='unicode61')");
        db.execSQL("CREATE TRIGGER after_message_insert AFTER INSERT ON messages BEGIN INSERT INTO messages_index(rowid,uuid,body) VALUES(NEW.rowid,NEW.uuid,NEW.body); END;");
        db.execSQL("CREATE TRIGGER before_message_update BEFORE UPDATE OF uuid,body ON messages BEGIN DELETE FROM messages_index WHERE rowid=OLD.rowid; END;");
        db.execSQL("CREATE TRIGGER after_message_update AFTER UPDATE OF uuid,body ON messages BEGIN INSERT INTO messages_index(rowid,uuid,body) VALUES(NEW.rowid,NEW.uuid,NEW.body); END;");
        db.beginTransaction();
        try {
            for (int row = 0; row < ROWS; row++) {
                ContentValues values = new ContentValues();
                values.put("uuid", "row-" + row);
                values.put("body", text(row));
                db.insert("messages", null, values);
            }
            ContentValues empty = new ContentValues();
            empty.put("uuid", "row-empty");
            empty.put("body", "");
            db.insert("messages", null, empty);
            ContentValues none = new ContentValues();
            none.put("uuid", "row-null");
            none.putNull("body");
            db.insert("messages", null, none);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        expect("migration_index_finds_plain", found(db) == ROWS, "the index did not find the plain word");

        ContentColumns columns = new ContentColumns(key);
        expect("migration_no_passcode_skips", ContentMigration.run(db, key, columns, ContentMigration.ENGINE_MESSAGES) == 0 && plain(db) == ROWS, "moved without a passcode");

        expect("migration_key_bound", key.bind("246800"), "not bound");
        ContentKey shut = new ContentKey(directory, "migration-check");
        expect("migration_shut_skips", ContentMigration.run(db, shut, new ContentColumns(shut), ContentMigration.ENGINE_MESSAGES) == 0 && plain(db) == ROWS,
                "moved while the key was shut");

        // One message came while the key was shut, sealed to its public half.
        String sealedText = columns.encode("body", "row-0", text(0), true);
        ContentValues sealedRow = new ContentValues();
        sealedRow.put("body", sealedText);
        db.update("messages", sealedRow, "uuid = ?", new String[]{"row-0"});

        long start = SystemClock.elapsedRealtime();
        int moved = ContentMigration.run(db, key, columns, ContentMigration.ENGINE_MESSAGES);
        long took = SystemClock.elapsedRealtime() - start;
        expect("migration_moved_all", moved == ROWS, "moved " + moved);
        expect("migration_none_plain", plain(db) == 0, plain(db) + " plain");
        expect("migration_index_forgets", found(db) == 0, "the index still finds the plain word");

        boolean same = true;
        try (Cursor cursor = db.rawQuery("SELECT uuid, body FROM messages WHERE uuid LIKE 'row-%' AND body != ''", new String[0])) {
            while (cursor.moveToNext()) {
                String uuid = cursor.getString(0);
                String stored = cursor.getString(1);
                int row = Integer.parseInt(uuid.substring(4));
                if (!ContentColumns.isEncoded(stored) || !text(row).equals(columns.decode("body", uuid, stored))) {
                    same = false;
                }
            }
        }
        expect("migration_reads_same", same, "a message reads differently");
        String resealed = body(db, "row-0");
        expect("migration_sealed_reencrypted", resealed.startsWith(ContentColumns.PREFIX + ContentColumns.SYMMETRIC)
                && text(0).equals(columns.decode("body", "row-0", resealed)), "the sealed message stayed sealed");
        expect("migration_empty_kept", "".equals(body(db, "row-empty")) && body(db, "row-null") == null, "empty text changed");
        expect("migration_second_run_none", ContentMigration.run(db, key, columns, ContentMigration.ENGINE_MESSAGES) == 0, "moved again");

        shut = new ContentKey(directory, "migration-check");
        String stored = body(db, "row-7");
        expect("migration_unreadable_while_shut", stored.equals(new ContentColumns(shut).decode("body", "row-7", stored)),
                "read while the key was shut");
        expect("migration_time_" + took + "ms", took < 5000, ROWS + " messages took " + took + " ms");
        runApp(db, key, columns);
    }

    /** The app's own tables, as XmppIdMap makes and names them: a caption and stories, one of them emptied. */
    private void runApp(SQLiteDatabase db, ContentKey key, ContentColumns columns) {
        db.execSQL("CREATE TABLE captions (uuid TEXT PRIMARY KEY, target TEXT NOT NULL, sender TEXT NOT NULL, text TEXT NOT NULL)");
        db.execSQL("CREATE TABLE stories (owner INTEGER NOT NULL, story TEXT NOT NULL, body TEXT NOT NULL, PRIMARY KEY (owner, story))");
        db.execSQL("INSERT INTO captions VALUES ('cap-1', 'file-1', 'a@example.org', 'caption " + WORD + "')");
        db.execSQL("INSERT INTO stories VALUES (42, 'story-1', 'story " + WORD + "'), (42, 'story-2', '')");
        ContentMigration.Column captions = null;
        ContentMigration.Column stories = null;
        for (ContentMigration.Column column : ContentMigration.APP) {
            if (column.table.equals("captions")) {
                captions = column;
            } else if (column.table.equals("stories")) {
                stories = column;
            }
        }
        int moved = ContentMigration.run(db, key, columns, captions, stories);
        expect("migration_app_moved", moved == 2, "moved " + moved);
        String caption = text(db, "SELECT text FROM captions WHERE uuid = 'cap-1'");
        String story = text(db, "SELECT body FROM stories WHERE story = 'story-1'");
        expect("migration_app_caption_reads", ContentColumns.isEncoded(caption)
                && ("caption " + WORD).equals(columns.decode("captions.text", "cap-1", caption)), "the caption reads differently");
        expect("migration_app_story_reads", ContentColumns.isEncoded(story)
                && ("story " + WORD).equals(columns.decode("stories.body", "42/story-1", story)), "the story reads differently");
        expect("migration_app_bound_to_table", story.equals(columns.decode("captions.text", "42/story-1", story)),
                "read as another table's");
        expect("migration_app_empty_kept", "".equals(text(db, "SELECT body FROM stories WHERE story = 'story-2'")), "empty story changed");
    }

    private static String text(SQLiteDatabase db, String sql) {
        try (Cursor cursor = db.rawQuery(sql, new String[0])) {
            return cursor.moveToFirst() ? cursor.getString(0) : "missing";
        }
    }

    private static int found(SQLiteDatabase db) {
        try (Cursor cursor = db.rawQuery("SELECT count(*) FROM messages_index WHERE messages_index MATCH ?", new String[]{WORD})) {
            return cursor.moveToFirst() ? cursor.getInt(0) : -1;
        }
    }

    private static int plain(SQLiteDatabase db) {
        try (Cursor cursor = db.rawQuery("SELECT count(*) FROM messages WHERE body LIKE ?", new String[]{"%" + WORD + "%"})) {
            return cursor.moveToFirst() ? cursor.getInt(0) : -1;
        }
    }

    private static String body(SQLiteDatabase db, String uuid) {
        try (Cursor cursor = db.rawQuery("SELECT body FROM messages WHERE uuid = ?", new String[]{uuid})) {
            return cursor.moveToFirst() ? cursor.getString(0) : "missing";
        }
    }
}
