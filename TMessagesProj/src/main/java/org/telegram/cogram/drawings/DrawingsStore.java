package org.telegram.cogram.drawings;

import android.content.ContentValues;
import android.database.Cursor;

import org.json.JSONObject;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.Utilities;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

import eu.siacs.conversations.persistance.ColumnCodec;
import eu.siacs.conversations.persistance.EncryptedOpenHelper;
import net.zetetic.database.sqlcipher.SQLiteDatabase;

/**
 * The drawings kept on this phone: layers (folders) and their drawings. Each drawing keeps
 * its shape as GeoJSON and its bounding box, so the map asks only for what it shows; its length and area are kept
 * too, for lists that do not measure again.
 */
public final class DrawingsStore extends EncryptedOpenHelper {

    public static final class Layer {
        public long id;
        public String name;
        public boolean visible;
        /** Its drawings. */
        public int count;
    }

    private static DrawingsStore instance;
    private final List<Runnable> listeners = new ArrayList<>();

    // Phogram: with a passcode, what tells where and what was drawn is kept with the content key, each value bound to
    // its column and row: names, notes, shapes, properties and sources. The bounding box and measures, which would tell
    // the place too, are then not kept; nothing reads them back.
    static final String LAYER_NAME = "layers.name";
    static final String[] FEATURE_TEXT = {"name", "note", "geometry", "properties", "source"};

    private static String bound(String column) {
        return "features." + column;
    }

    private static String encode(String column, String row, String value) {
        return ColumnCodec.encode(column, row, value);
    }

    private static String decode(String column, String row, String stored) {
        return ColumnCodec.decode(column, row, stored);
    }

    /** Whether the drawings' database was made, so that encrypting what it holds does not make one. */
    public static boolean exists() {
        final android.content.Context context = ApplicationLoader.applicationContext;
        return context.getDatabasePath(EncryptedOpenHelper.encryptedName("phogram_drawings.db")).exists()
                || context.getDatabasePath("phogram_drawings.db").exists();
    }

    public static synchronized DrawingsStore get() {
        if (instance == null) instance = new DrawingsStore();
        return instance;
    }

    private DrawingsStore() {
        super(ApplicationLoader.applicationContext, "phogram_drawings.db", 2);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE layers (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, visible INTEGER NOT NULL DEFAULT 1, created INTEGER)");
        db.execSQL("CREATE TABLE features (id TEXT PRIMARY KEY, layer_id INTEGER NOT NULL, kind TEXT NOT NULL, name TEXT, note TEXT,"
                + " color INTEGER, geometry TEXT NOT NULL, min_lat REAL, min_lon REAL, max_lat REAL, max_lon REAL,"
                + " length_m REAL, area_m2 REAL, properties TEXT, source TEXT, created INTEGER, updated INTEGER,"
                + " hidden INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("CREATE INDEX features_layer ON features (layer_id)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        // 2: each drawing shown or hidden on its own; the ones kept before stay shown.
        if (oldVersion < 2) db.execSQL("ALTER TABLE features ADD COLUMN hidden INTEGER NOT NULL DEFAULT 0");
    }

    /** Runs whenever a drawing or a layer changes. */
    public void addListener(Runnable listener) {
        listeners.add(listener);
    }

    public void removeListener(Runnable listener) {
        listeners.remove(listener);
    }

    private void changed() {
        for (Runnable listener : new ArrayList<>(listeners)) listener.run();
    }

    // Layers.

    public List<Layer> layers() {
        final List<Layer> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery("SELECT id, name, visible,"
                + " (SELECT COUNT(*) FROM features WHERE layer_id = layers.id) FROM layers ORDER BY id", null)) {
            while (c.moveToNext()) {
                final Layer layer = new Layer();
                layer.id = c.getLong(0);
                layer.name = decode(LAYER_NAME, String.valueOf(layer.id), c.getString(1));
                layer.visible = c.getInt(2) != 0;
                layer.count = c.getInt(3);
                out.add(layer);
            }
        }
        return out;
    }

    /** The layer new drawings go to: the first one, "My drawings" made when there is none. */
    public long defaultLayer() {
        final List<Layer> layers = layers();
        return layers.isEmpty() ? addLayer(LocaleController.getString(R.string.PhogramDrawingsTitle)) : layers.get(0).id;
    }

    public long addLayer(String name) {
        final SQLiteDatabase db = getWritableDatabase();
        final long id;
        db.beginTransaction();
        try {
            final ContentValues values = new ContentValues();
            // The name is bound to the row's id, which the insert gives.
            values.put("name", "");
            values.put("created", System.currentTimeMillis());
            id = db.insert("layers", null, values);
            final ContentValues named = new ContentValues();
            named.put("name", encode(LAYER_NAME, String.valueOf(id), name));
            db.update("layers", named, "id = ?", new String[] { String.valueOf(id) });
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        changed();
        return id;
    }

    public void renameLayer(long id, String name) {
        final ContentValues values = new ContentValues();
        values.put("name", encode(LAYER_NAME, String.valueOf(id), name));
        getWritableDatabase().update("layers", values, "id = ?", new String[] { String.valueOf(id) });
        changed();
    }

    public void setLayerVisible(long id, boolean visible) {
        final ContentValues values = new ContentValues();
        values.put("visible", visible ? 1 : 0);
        getWritableDatabase().update("layers", values, "id = ?", new String[] { String.valueOf(id) });
        changed();
    }

    /** The layer and every drawing in it. */
    public void deleteLayer(long id) {
        final SQLiteDatabase db = getWritableDatabase();
        db.delete("features", "layer_id = ?", new String[] { String.valueOf(id) });
        db.delete("layers", "id = ?", new String[] { String.valueOf(id) });
        changed();
    }

    // Drawings.

    public List<Drawing> drawings(long layerId) {
        return query("layer_id = ?", new String[] { String.valueOf(layerId) });
    }

    /** The drawings shown on the map: not hidden, in a layer shown. */
    public List<Drawing> visible() {
        return query("hidden = 0 AND layer_id IN (SELECT id FROM layers WHERE visible = 1)", null);
    }

    public Drawing find(String id) {
        final List<Drawing> found = query("id = ?", new String[] { id });
        return found.isEmpty() ? null : found.get(0);
    }

    public void save(Drawing drawing) {
        saveAll(Collections.singletonList(drawing));
    }

    /** In one transaction, as an import brings many. */
    public void saveAll(List<Drawing> drawings) {
        final SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            for (Drawing drawing : drawings) {
                final double[] bounds = drawing.bounds();
                final double[] measure = drawing.measure();
                final ContentValues values = new ContentValues();
                values.put("id", drawing.id);
                values.put("layer_id", drawing.layerId);
                values.put("kind", Drawing.KINDS[drawing.kind]);
                values.put("name", encode(bound("name"), drawing.id, drawing.name));
                values.put("note", encode(bound("note"), drawing.id, drawing.note));
                values.put("color", drawing.color);
                final String geometry = encode(bound("geometry"), drawing.id, DrawingFormats.geometry(drawing).toString());
                values.put("geometry", geometry);
                if (ColumnCodec.isEncoded(geometry)) {
                    for (String plain : new String[] { "min_lat", "min_lon", "max_lat", "max_lon", "length_m", "area_m2" }) {
                        values.putNull(plain);
                    }
                } else {
                    values.put("min_lat", bounds[0]);
                    values.put("min_lon", bounds[1]);
                    values.put("max_lat", bounds[2]);
                    values.put("max_lon", bounds[3]);
                    values.put("length_m", measure[0]);
                    values.put("area_m2", measure[1]);
                }
                values.put("properties", encode(bound("properties"), drawing.id, drawing.properties.toString()));
                values.put("source", encode(bound("source"), drawing.id, drawing.source));
                values.put("created", drawing.created);
                values.put("updated", drawing.updated);
                values.put("hidden", drawing.hidden ? 1 : 0);
                db.insertWithOnConflict("features", null, values, SQLiteDatabase.CONFLICT_REPLACE);
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        changed();
    }

    public void setHidden(String id, boolean hidden) {
        final ContentValues values = new ContentValues();
        values.put("hidden", hidden ? 1 : 0);
        getWritableDatabase().update("features", values, "id = ?", new String[] { id });
        changed();
    }

    public void delete(String id) {
        delete(Collections.singletonList(id));
    }

    /** The drawings picked, in one transaction. */
    public void delete(Collection<String> ids) {
        change(ids, id -> getWritableDatabase().delete("features", "id = ?", new String[] { id }));
    }

    /** The drawings picked, to another layer. */
    public void move(Collection<String> ids, long layerId) {
        final ContentValues values = new ContentValues();
        values.put("layer_id", layerId);
        change(ids, id -> getWritableDatabase().update("features", values, "id = ?", new String[] { id }));
    }

    private void change(Collection<String> ids, Utilities.Callback<String> each) {
        final SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            for (String id : ids) each.run(id);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        changed();
    }

    private List<Drawing> query(String where, String[] args) {
        final List<Drawing> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().query("features",
                new String[] { "id", "layer_id", "kind", "name", "note", "color", "geometry", "properties", "source", "created", "updated", "hidden" },
                where, args, null, null, "created")) {
            while (c.moveToNext()) {
                try {
                    final Drawing drawing = new Drawing();
                    drawing.id = c.getString(0);
                    drawing.layerId = c.getLong(1);
                    drawing.kind = java.util.Arrays.asList(Drawing.KINDS).indexOf(c.getString(2));
                    drawing.name = decode(bound("name"), drawing.id, c.getString(3));
                    drawing.note = decode(bound("note"), drawing.id, c.getString(4));
                    drawing.color = c.getInt(5);
                    drawing.coordinates = DrawingFormats.coordinates(new JSONObject(decode(bound("geometry"), drawing.id, c.getString(6))));
                    drawing.properties = new JSONObject(c.isNull(7) ? "{}" : decode(bound("properties"), drawing.id, c.getString(7)));
                    drawing.source = decode(bound("source"), drawing.id, c.getString(8));
                    drawing.created = c.getLong(9);
                    drawing.updated = c.getLong(10);
                    drawing.hidden = c.getInt(11) != 0;
                    out.add(drawing);
                } catch (Exception e) {
                    FileLog.e(e);
                }
            }
        }
        return out;
    }
}
