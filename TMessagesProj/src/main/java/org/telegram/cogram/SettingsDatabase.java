package org.telegram.cogram;

import android.content.Context;
import android.database.Cursor;

import org.json.JSONArray;
import org.json.JSONException;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import eu.siacs.conversations.persistance.EncryptedOpenHelper;
import net.zetetic.database.sqlcipher.SQLiteDatabase;
import net.zetetic.database.sqlcipher.SQLiteStatement;

/**
 * Named groups of values that tell something about the person, each value with a key, as Android's preferences keep them
 * but encrypted with the app's other databases. {@link EncryptedPreferences} is how most of the app uses it.
 */
final class SettingsDatabase extends EncryptedOpenHelper {

    static final String DATABASE = "phogram_settings.db";

    // Kept in the database; never change one.
    private static final int TEXT = 0;
    private static final int INT = 1;
    private static final int LONG = 2;
    private static final int FLOAT = 3;
    private static final int BOOLEAN = 4;
    private static final int TEXTS = 5;

    private static SettingsDatabase instance;

    SettingsDatabase(Context context) {
        super(context, DATABASE, 1);
    }

    static synchronized SettingsDatabase of(Context context) {
        if (instance == null) {
            instance = new SettingsDatabase(context.getApplicationContext());
        }
        return instance;
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE settings (name TEXT NOT NULL, key TEXT NOT NULL, type INTEGER NOT NULL, value NOT NULL, PRIMARY KEY (name, key))");
        // The groups whose values from before this database are in it.
        db.execSQL("CREATE TABLE imported (name TEXT PRIMARY KEY NOT NULL)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
    }

    Map<String, Object> read(String name) {
        Map<String, Object> values = new HashMap<>();
        try (Cursor cursor = getReadableDatabase().rawQuery("SELECT key, type, value FROM settings WHERE name = ?", new String[]{name})) {
            while (cursor.moveToNext()) {
                values.put(cursor.getString(0), value(cursor, cursor.getInt(1)));
            }
        }
        return values;
    }

    /** Writes all of the changes or none, with null for a value to remove, after removing every other one if asked to. */
    void write(String name, boolean clear, Map<String, ?> changes) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            write(db, name, clear, changes, "INSERT OR REPLACE");
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    boolean isImported(String name) {
        try (Cursor cursor = getReadableDatabase().rawQuery("SELECT 1 FROM imported WHERE name = ?", new String[]{name})) {
            return cursor.moveToFirst();
        }
    }

    /**
     * Takes over the values a group had elsewhere, except where it already has a value, which is newer. They are on the
     * disk when this returns, and may go from there.
     */
    void importOld(String name, Map<String, ?> values) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            write(db, name, false, values, "INSERT OR IGNORE");
            db.execSQL("INSERT INTO imported (name) VALUES (?)", new Object[]{name});
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    private static void write(SQLiteDatabase db, String name, boolean clear, Map<String, ?> changes, String insert) {
        if (clear) {
            db.execSQL("DELETE FROM settings WHERE name = ?", new Object[]{name});
        }
        try (SQLiteStatement put = db.compileStatement(insert + " INTO settings (name, key, type, value) VALUES (?, ?, ?, ?)");
             SQLiteStatement remove = db.compileStatement("DELETE FROM settings WHERE name = ? AND key = ?")) {
            for (Map.Entry<String, ?> change : changes.entrySet()) {
                SQLiteStatement statement = change.getValue() == null ? remove : put;
                statement.bindString(1, name);
                statement.bindString(2, change.getKey());
                if (statement == put) {
                    bind(put, change.getValue());
                }
                statement.execute();
            }
        }
    }

    private static void bind(SQLiteStatement put, Object value) {
        if (value instanceof String) {
            put.bindLong(3, TEXT);
            put.bindString(4, (String) value);
        } else if (value instanceof Integer) {
            put.bindLong(3, INT);
            put.bindLong(4, (Integer) value);
        } else if (value instanceof Long) {
            put.bindLong(3, LONG);
            put.bindLong(4, (Long) value);
        } else if (value instanceof Float) {
            put.bindLong(3, FLOAT);
            put.bindDouble(4, (Float) value);
        } else if (value instanceof Boolean) {
            put.bindLong(3, BOOLEAN);
            put.bindLong(4, (Boolean) value ? 1 : 0);
        } else if (value instanceof Set) {
            put.bindLong(3, TEXTS);
            put.bindString(4, new JSONArray((Collection<?>) value).toString());
        } else {
            throw new IllegalArgumentException("a " + value.getClass().getName() + " is not a setting");
        }
    }

    private static Object value(Cursor cursor, int type) {
        switch (type) {
            case TEXT:
                return cursor.getString(2);
            case INT:
                return cursor.getInt(2);
            case LONG:
                return cursor.getLong(2);
            case FLOAT:
                return cursor.getFloat(2);
            case BOOLEAN:
                return cursor.getInt(2) != 0;
            case TEXTS:
                return texts(cursor.getString(2));
            default:
                throw new IllegalStateException("type " + type);
        }
    }

    private static Set<String> texts(String json) {
        try {
            JSONArray array = new JSONArray(json);
            Set<String> texts = new HashSet<>();
            for (int i = 0; i < array.length(); i++) {
                texts.add(array.getString(i));
            }
            return texts;
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }
}
