package org.telegram.cogram;

import android.content.ContentValues;
import android.database.Cursor;
import android.util.Log;

import net.zetetic.database.sqlcipher.SQLiteDatabase;

import java.util.ArrayList;


/**
 * Encrypts with the content key the messages' text written plain before a passcode wrapped it. Runs in small batches in
 * the background once the key is open, with freed pages overwritten, and stops as soon as the key shuts or writing
 * encoded is switched off; what is left is done the next time.
 */
final class ContentMigration {

    private static final String TAG = "ContentMigration";
    private static final int BATCH = 200;
    // The engine's names (TABLE, UUID, BODY), written out so that this compiles without the engine.
    private static final String TABLE = "messages";
    private static final String UUID = "uuid";
    private static final String BODY = "body";

    private ContentMigration() {
    }

    /** Answers how many messages were encrypted. Not for the main thread. */
    static int run(SQLiteDatabase db, ContentKey key, ContentColumns columns) {
        if (!key.needsPasscode() || !key.isOpen()) {
            return 0;
        }
        // Old text overwritten where it was, not only marked free.
        pragma(db, "PRAGMA secure_delete = ON");
        int moved = 0;
        while (key.needsPasscode() && key.isOpen()) {
            ArrayList<String[]> batch = new ArrayList<>();
            try (Cursor cursor = db.rawQuery("SELECT " + UUID + ", " + BODY + " FROM " + TABLE
                    + " WHERE " + BODY + " IS NOT NULL AND " + BODY + " != '' AND substr(" + BODY
                    + ", 1, " + ContentColumns.PREFIX.length() + ") != ? LIMIT " + BATCH, new String[]{ContentColumns.PREFIX})) {
                while (cursor.moveToNext()) {
                    batch.add(new String[]{cursor.getString(0), cursor.getString(1)});
                }
            }
            if (batch.isEmpty()) {
                break;
            }
            int changed = 0;
            db.beginTransaction();
            try {
                for (String[] row : batch) {
                    String encoded = columns.encode(BODY, row[0], row[1], false);
                    if (encoded == null) {
                        // The batch is undone with its transaction; what was moved before it stays.
                        Log.w(TAG, "stopped: the key did not encrypt");
                        return moved;
                    }
                    ContentValues values = new ContentValues();
                    values.put(BODY, encoded);
                    // Only if the engine did not change the text meanwhile; then it wrote it encoded itself.
                    changed += db.update(TABLE, values, UUID + "=? AND " + BODY + "=?", row);
                }
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
            moved += changed;
            if (changed == 0) {
                // Rows the update could not take; trying again would only repeat them.
                break;
            }
        }
        if (moved > 0) {
            try {
                // The search index held the plain words; merging it drops the old ones, and the log is emptied.
                db.execSQL("INSERT INTO messages_index(messages_index) VALUES('optimize')");
            } catch (RuntimeException e) {
                Log.w(TAG, "the search index was not merged: " + e.getClass().getSimpleName());
            }
            pragma(db, "PRAGMA wal_checkpoint(TRUNCATE)");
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
