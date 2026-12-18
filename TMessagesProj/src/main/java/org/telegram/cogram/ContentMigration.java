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
    };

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
        // Text written plain before the passcode.
        int moved = run(db, key, columns, target, "substr(" + target.column + ", 1, " + ContentColumns.PREFIX.length() + ") != ?",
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
                .append(target.column).append(" != '' AND ").append(condition).append(" LIMIT ").append(BATCH);
        String update = target.column + " = ? AND rowid = ?";
        int moved = 0;
        while (key.needsPasscode() && key.isOpen()) {
            ArrayList<String[]> batch = new ArrayList<>();
            try (Cursor cursor = db.rawQuery(select.toString(), new String[]{argument})) {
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
            if (changed == 0 || batch.size() < BATCH) {
                // Rows the update could not take; trying again would only repeat them.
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

    /** A pragma answers with a row, and runs only once that row is read. */
    private static void pragma(SQLiteDatabase db, String sql) {
        try (Cursor cursor = db.rawQuery(sql, new String[0])) {
            cursor.moveToFirst();
        }
    }
}
