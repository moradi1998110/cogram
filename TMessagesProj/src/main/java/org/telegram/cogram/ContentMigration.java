package org.telegram.cogram;

import android.content.ContentValues;
import android.database.Cursor;
import android.util.Log;

import net.zetetic.database.sqlcipher.SQLiteDatabase;

import java.util.ArrayList;

/**
 * Encrypts with the content key the text written plain before a passcode wrapped it: messages' text in the engine's
 * database, and the text of stories, posts, comments and captions in the app's own. Runs in small batches in the
 * background once the key is open, with freed pages overwritten, and stops as soon as the key shuts; what is left is
 * done the next time.
 */
final class ContentMigration {

    private static final String TAG = "ContentMigration";
    private static final int BATCH = 200;

    /** A table's text column, the name its values are bound to, and the columns that name a row, joined by "/". */
    static final class Column {
        final String table;
        final String column;
        final String bound;
        final String[] row;
        /** Bytes, which are encoded as Base64 text; see XmppIdMap.putSentMedia. */
        boolean blob;

        Column(String table, String column, String bound, String... row) {
            this.table = table;
            this.column = column;
            this.bound = bound;
            this.row = row;
        }
    }

    // As the engine writes them (Message.TABLENAME, BODY, UUID), written out so that this compiles without the engine.
    static final Column ENGINE_MESSAGES = new Column("messages", "body", "body", "uuid");
    // As XmppIdMap writes them.
    static final Column[] APP = {
            new Column("comments", "body", "comments.body", "owner", "item", "comment"),
            new Column("posts", "body", "posts.body", "owner", "item"),
            new Column("stories", "body", "stories.body", "owner", "story"),
            new Column("captions", "text", "captions.text", "uuid"),
            blob(new Column("sent_media", "media", "sent_media.media", "id")),
    };

    // As DrawingsStore writes them.
    static final Column[] DRAWINGS = {
            new Column("features", "name", "features.name", "id"),
            new Column("features", "note", "features.note", "id"),
            new Column("features", "geometry", "features.geometry", "id"),
            new Column("features", "properties", "features.properties", "id"),
            new Column("features", "source", "features.source", "id"),
            new Column("layers", "name", "layers.name", "id"),
    };

    /**
     * Drops the bounding box and measures of drawings whose shape is encrypted: they would tell the place, and nothing
     * reads them back (see DrawingsStore.saveAll).
     */
    static void forgetDrawingBounds(SQLiteDatabase db) {
        db.execSQL("UPDATE features SET min_lat = NULL, min_lon = NULL, max_lat = NULL, max_lon = NULL, length_m = NULL,"
                + " area_m2 = NULL WHERE min_lat IS NOT NULL AND substr(geometry, 1, " + ContentColumns.PREFIX.length() + ") = ?",
                new Object[]{ContentColumns.PREFIX});
    }

    private static Column blob(Column column) {
        column.blob = true;
        return column;
    }

    private ContentMigration() {
    }

    /** Answers how many values were encrypted. Not for the main thread. */
    static int run(SQLiteDatabase db, ContentKey key, ContentColumns columns, Column... targets) {
        if (!key.needsPasscode() || !key.isOpen()) {
            return 0;
        }
        // Old text overwritten where it was, not only marked free.
        pragma(db, "PRAGMA secure_delete = ON");
        int moved = 0;
        for (Column target : targets) {
            moved += run(db, key, columns, target);
        }
        if (moved > 0) {
            pragma(db, "PRAGMA wal_checkpoint(TRUNCATE)");
        }
        return moved;
    }

    private static int run(SQLiteDatabase db, ContentKey key, ContentColumns columns, Column target) {
        // Bytes written before the passcode; once encoded they are text, and go on as text below.
        int moved = target.blob ? runBlob(db, key, columns, target) : 0;
        // Text written plain before the passcode.
        moved += target.blob ? 0 : run(db, key, columns, target, "substr(" + target.column + ", 1, " + ContentColumns.PREFIX.length() + ") != ?",
                ContentColumns.PREFIX, false);
        // Text sealed while the key was shut, which reads a hundred times slower than encrypted with the open key.
        moved += run(db, key, columns, target, "substr(" + target.column + ", 1, " + (ContentColumns.PREFIX.length() + 1) + ") = ?",
                ContentColumns.PREFIX + ContentColumns.SEALED, true);
        return moved;
    }

    private static int run(SQLiteDatabase db, ContentKey key, ContentColumns columns, Column target, String condition,
                           String argument, boolean sealed) {
        StringBuilder select = new StringBuilder("SELECT rowid, ").append(target.column);
        for (String part : target.row) {
            select.append(", ").append(part);
        }
        select.append(" FROM ").append(target.table).append(" WHERE ").append(target.column).append(" IS NOT NULL AND ")
                .append(target.column).append(" != '' AND ").append(condition);
        // In order of rows, from after the last one seen: rows left as they are are not read again.
        select.append(" AND rowid > ? ORDER BY rowid LIMIT ").append(BATCH);
        String update = target.column + " = ? AND rowid = ?";
        int moved = 0;
        long last = -1;
        while (key.needsPasscode() && key.isOpen()) {
            ArrayList<String[]> batch = new ArrayList<>();
            try (Cursor cursor = db.rawQuery(select.toString(), new String[]{argument, String.valueOf(last)})) {
                while (cursor.moveToNext()) {
                    StringBuilder row = new StringBuilder();
                    for (int part = 0; part < target.row.length; part++) {
                        if (part > 0) {
                            row.append('/');
                        }
                        row.append(cursor.getString(2 + part));
                    }
                    batch.add(new String[]{cursor.getString(0), cursor.getString(1), row.toString()});
                }
            }
            if (batch.isEmpty()) {
                break;
            }
            last = Long.parseLong(batch.get(batch.size() - 1)[0]);
            int changed = 0;
            db.beginTransaction();
            try {
                for (String[] found : batch) {
                    String plain = sealed ? columns.decode(target.bound, found[2], found[1]) : found[1];
                    if (sealed && plain.equals(found[1])) {
                        // Not opened: changed, or bound to another row. It stays as it is, and is not tried again now.
                        continue;
                    }
                    String encoded = columns.encode(target.bound, found[2], plain, false);
                    if (encoded == null) {
                        // The batch is undone with its transaction; what was moved before it stays.
                        Log.w(TAG, "stopped: the key did not encrypt");
                        return moved;
                    }
                    ContentValues values = new ContentValues();
                    values.put(target.column, encoded);
                    // Only if the text did not change meanwhile; then it was written encoded already.
                    changed += db.update(target.table, values, update, new String[]{found[1], found[0]});
                }
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
            moved += changed;
            if (batch.size() < BATCH) {
                break;
            }
        }
        if (moved > 0 && target == ENGINE_MESSAGES) {
            try {
                // The search index held the plain words; merging it drops the old ones.
                db.execSQL("INSERT INTO messages_index(messages_index) VALUES('optimize')");
            } catch (RuntimeException e) {
                Log.w(TAG, "the search index was not merged: " + e.getClass().getSimpleName());
            }
        }
        return moved;
    }

    /**
     * The earlier texts of edited messages (Message.EDITED, a JSON list of edits), as Message.editsToStore keeps them:
     * each body encoded like a message's text, bound to the row the edit names, or to the message's uuid where it
     * names none, which it then does. Texts sealed while the key was shut are encrypted with the open key.
     */
    static int runEdits(SQLiteDatabase db, ContentKey key, ContentColumns columns) {
        String select = "SELECT rowid, uuid, edited FROM messages WHERE edited LIKE '%\"body\"%' AND rowid > ? ORDER BY rowid LIMIT "
                + BATCH;
        String update = "rowid = ? AND edited = ?";
        int moved = 0;
        long last = -1;
        while (key.needsPasscode() && key.isOpen()) {
            ArrayList<String[]> batch = new ArrayList<>();
            try (Cursor cursor = db.rawQuery(select, new String[]{String.valueOf(last)})) {
                while (cursor.moveToNext()) {
                    batch.add(new String[]{cursor.getString(0), cursor.getString(1), cursor.getString(2)});
                }
            }
            if (batch.isEmpty()) {
                break;
            }
            last = Long.parseLong(batch.get(batch.size() - 1)[0]);
            int changed = 0;
            db.beginTransaction();
            try {
                for (String[] found : batch) {
                    String edits;
                    try {
                        edits = encodeEdits(found[2], found[1], columns);
                    } catch (org.json.JSONException e) {
                        // Not edits as the engine writes them: left as they are.
                        continue;
                    }
                    if (edits == null) {
                        continue;
                    }
                    ContentValues values = new ContentValues();
                    values.put("edited", edits);
                    changed += db.update("messages", values, update, new String[]{found[0], found[2]});
                }
                db.setTransactionSuccessful();
            } catch (IllegalStateException e) {
                Log.w(TAG, "stopped: the key did not encrypt");
                return moved;
            } finally {
                db.endTransaction();
            }
            moved += changed;
            if (batch.size() < BATCH) {
                break;
            }
        }
        return moved;
    }

    /** The edits with every body encrypted with the open key; null when none needed it. */
    static String encodeEdits(String stored, String uuid, ContentColumns columns) throws org.json.JSONException {
        org.json.JSONArray edits = new org.json.JSONArray(stored);
        boolean changed = false;
        for (int i = 0; i < edits.length(); i++) {
            org.json.JSONObject edit = edits.optJSONObject(i);
            if (edit == null || edit.isNull("body")) {
                continue;
            }
            String body = edit.getString("body");
            String row = edit.isNull("row") ? uuid : edit.getString("row");
            String plain;
            if (!ContentColumns.isEncodedValue(body)) {
                plain = body;
            } else if (body.startsWith(ContentColumns.PREFIX + ContentColumns.SEALED)) {
                plain = columns.decode("body", row, body);
                if (plain.equals(body)) {
                    // Not opened: it stays as it is.
                    continue;
                }
            } else {
                continue;
            }
            if (plain.isEmpty()) {
                continue;
            }
            String encoded = columns.encode("body", row, plain, false);
            if (encoded == null) {
                throw new IllegalStateException("not encrypted");
            }
            edit.put("body", encoded);
            edit.put("row", row);
            changed = true;
        }
        return changed ? edits.toString() : null;
    }

    /** Encodes bytes stored before the passcode, as Base64 text through the codec, as the app writes them now. */
    private static int runBlob(SQLiteDatabase db, ContentKey key, ContentColumns columns, Column target) {
        String select = "SELECT rowid, " + target.column + ", " + target.row[0] + " FROM " + target.table
                + " WHERE typeof(" + target.column + ") = 'blob' LIMIT " + BATCH;
        String update = "rowid = ? AND typeof(" + target.column + ") = 'blob'";
        int moved = 0;
        while (key.needsPasscode() && key.isOpen()) {
            ArrayList<Object[]> batch = new ArrayList<>();
            try (Cursor cursor = db.rawQuery(select, new String[0])) {
                while (cursor.moveToNext()) {
                    batch.add(new Object[]{cursor.getString(0), cursor.getBlob(1), cursor.getString(2)});
                }
            }
            if (batch.isEmpty()) {
                break;
            }
            int changed = 0;
            db.beginTransaction();
            try {
                for (Object[] found : batch) {
                    String text = android.util.Base64.encodeToString((byte[]) found[1], android.util.Base64.NO_WRAP);
                    String encoded = columns.encode(target.bound, (String) found[2], text, false);
                    if (encoded == null) {
                        Log.w(TAG, "stopped: the key did not encrypt");
                        return moved;
                    }
                    ContentValues values = new ContentValues();
                    values.put(target.column, encoded);
                    changed += db.update(target.table, values, update, new String[]{(String) found[0]});
                }
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
            moved += changed;
            if (changed == 0 || batch.size() < BATCH) {
                break;
            }
        }
        return moved;
    }

    /** A pragma answers with a row, and runs only once that row is read. */
    private static void pragma(SQLiteDatabase db, String sql) {
        try (Cursor cursor = db.rawQuery(sql, new String[0])) {
            cursor.moveToFirst();
        }
    }
}
