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
        db.execSQL("CREATE TABLE messages (uuid TEXT, body TEXT, edited TEXT DEFAULT '[]')");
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
                if (!ContentColumns.isEncodedValue(stored) || !text(row).equals(columns.decode("body", uuid, stored))) {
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
        runEdits(db, key, columns);
        runSentMedia(db, key, columns);
        runDrawings(db, key, columns);
    }

    /** A map drawing, as DrawingsStore keeps it: its text is encrypted and its bounding box dropped. */
    private void runDrawings(SQLiteDatabase db, ContentKey key, ContentColumns columns) {
        db.execSQL("CREATE TABLE layers (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, visible INTEGER NOT NULL DEFAULT 1, created INTEGER)");
        db.execSQL("CREATE TABLE features (id TEXT PRIMARY KEY, layer_id INTEGER NOT NULL, kind TEXT NOT NULL, name TEXT, note TEXT,"
                + " color INTEGER, geometry TEXT NOT NULL, min_lat REAL, min_lon REAL, max_lat REAL, max_lon REAL,"
                + " length_m REAL, area_m2 REAL, properties TEXT, source TEXT, created INTEGER, updated INTEGER,"
                + " hidden INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("INSERT INTO layers (id, name) VALUES (3, 'places " + WORD + "')");
        String geometry = "{\"type\":\"Point\",\"coordinates\":[44.36,33.31]}";
        db.execSQL("INSERT INTO features (id, layer_id, kind, name, note, geometry, min_lat, min_lon, max_lat, max_lon, properties)"
                + " VALUES ('f-1', 3, 'point', 'home " + WORD + "', '', '" + geometry + "', 33.31, 44.36, 33.31, 44.36, '{}')");
        int moved = ContentMigration.run(db, key, columns, ContentMigration.DRAWINGS);
        ContentMigration.forgetDrawingBounds(db);
        // name, geometry and properties of the drawing, and the layer's name; the empty note stays empty.
        expect("migration_drawings_moved", moved == 4, "moved " + moved);
        String storedGeometry = text(db, "SELECT geometry FROM features WHERE id = 'f-1'");
        expect("migration_drawings_shape_reads", ContentColumns.isEncodedValue(storedGeometry)
                && geometry.equals(columns.decode("features.geometry", "f-1", storedGeometry)), "the shape reads differently");
        String layer = text(db, "SELECT name FROM layers WHERE id = 3");
        expect("migration_drawings_layer_reads", ("places " + WORD).equals(columns.decode("layers.name", "3", layer)), "the layer reads differently");
        expect("migration_drawings_bounds_dropped", text(db, "SELECT min_lat FROM features WHERE id = 'f-1'") == null,
                "the bounding box is still there");
    }

    /** A sent file's description, kept as bytes before the passcode, becomes Base64 text through the codec. */
    private void runSentMedia(SQLiteDatabase db, ContentKey key, ContentColumns columns) {
        db.execSQL("CREATE TABLE sent_media (id INTEGER PRIMARY KEY, media BLOB NOT NULL)");
        byte[] media = ("file " + WORD + ".pdf").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        ContentValues row = new ContentValues();
        row.put("id", 77);
        row.put("media", media);
        db.insert("sent_media", null, row);
        ContentMigration.Column sent = null;
        for (ContentMigration.Column column : ContentMigration.APP) {
            if (column.table.equals("sent_media")) {
                sent = column;
            }
        }
        int moved = ContentMigration.run(db, key, columns, sent);
        expect("migration_media_moved", moved == 1, "moved " + moved);
        String stored = text(db, "SELECT media FROM sent_media WHERE id = 77");
        String decoded = columns.decode("sent_media.media", "77", stored);
        expect("migration_media_reads", ContentColumns.isEncodedValue(stored) && java.util.Arrays.equals(media,
                android.util.Base64.decode(decoded, android.util.Base64.NO_WRAP)), "the description reads differently");
        expect("migration_media_second_run_none", ContentMigration.run(db, key, columns, sent) == 0, "moved again");
    }

    /**
     * The earlier texts of an edited message, as the engine keeps them: each body encrypted, bound to the row its edit
     * names (the uuid the message had then) or to the message's; ids and times stay as they are, and so do no edits.
     */
    private void runEdits(SQLiteDatabase db, ContentKey key, ContentColumns columns) {
        String sealedEarlier = columns.encode("body", "old-uuid", "first " + WORD, true);
        String edits = "[{\"id\":\"a\",\"sentAt\":1700000000000,\"body\":\"" + sealedEarlier + "\",\"row\":\"old-uuid\"},"
                + "{\"id\":\"b\",\"sentAt\":1700000001000,\"body\":\"before " + WORD + "\"},"
                + "{\"id\":\"c\",\"sentAt\":1700000002000}]";
        ContentValues edited = new ContentValues();
        edited.put("edited", edits);
        db.update("messages", edited, "uuid = ?", new String[]{"row-5"});
        int moved = ContentMigration.runEdits(db, key, columns);
        expect("migration_edits_moved", moved == 1, "moved " + moved);
        boolean read = false;
        try {
            org.json.JSONArray stored = new org.json.JSONArray(text(db, "SELECT edited FROM messages WHERE uuid = 'row-5'"));
            org.json.JSONObject first = stored.getJSONObject(0);
            org.json.JSONObject second = stored.getJSONObject(1);
            String firstBody = first.getString("body");
            String secondBody = second.getString("body");
            read = stored.length() == 3 && "a".equals(first.getString("id")) && first.getLong("sentAt") == 1700000000000L
                    && firstBody.startsWith(ContentColumns.PREFIX + ContentColumns.SYMMETRIC)
                    && ("first " + WORD).equals(columns.decode("body", "old-uuid", firstBody))
                    && "row-5".equals(second.getString("row")) && ContentColumns.isEncodedValue(secondBody)
                    && ("before " + WORD).equals(columns.decode("body", "row-5", secondBody))
                    && stored.getJSONObject(2).isNull("body");
        } catch (org.json.JSONException e) {
            read = false;
        }
        expect("migration_edits_read", read, "the edits read differently");
        expect("migration_edits_second_run_none", ContentMigration.runEdits(db, key, columns) == 0, "moved again");
        expect("migration_edits_none_kept", "[]".equals(text(db, "SELECT edited FROM messages WHERE uuid = 'row-6'")),
                "no edits changed");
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
        expect("migration_app_caption_reads", ContentColumns.isEncodedValue(caption)
                && ("caption " + WORD).equals(columns.decode("captions.text", "cap-1", caption)), "the caption reads differently");
        expect("migration_app_story_reads", ContentColumns.isEncodedValue(story)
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
