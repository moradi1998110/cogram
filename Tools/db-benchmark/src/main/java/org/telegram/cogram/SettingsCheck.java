package org.telegram.cogram;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.AtomicFile;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;

import eu.siacs.conversations.persistance.EncryptedOpenHelper;

/** Checks the app's own {@link EncryptedPreferences} against Android's, taking them over included. */
public final class SettingsCheck {

    private static final String NAME = "checked";
    private static final String SECRET = "a message that waits for tomorrow, رسالة تنتظر الغد 🕰";
    private static final int LARGE = 6_000_000;

    /** Each check's failure, or null where it passed. */
    private final Map<String, String> checks = new LinkedHashMap<>();
    private final Context context;

    private SettingsCheck(Context context) {
        this.context = context;
    }

    public static Map<String, String> run(Context context) throws Exception {
        SettingsCheck check = new SettingsCheck(context);
        byte[] key = new byte[32];
        Arrays.fill(key, (byte) 7);
        check.clean();
        EncryptedOpenHelper.setKeys(name -> key);
        try {
            check.values();
            return check.checks;
        } finally {
            EncryptedOpenHelper.setKeys(name -> null);
            check.clean();
        }
    }

    private void values() throws Exception {
        SharedPreferences old = old();
        fill(old.edit()).commit();
        Map<String, ?> expected = new LinkedHashMap<>(old.getAll());
        try (SettingsDatabase database = new SettingsDatabase(context)) {
            SharedPreferences taken = open(database);
            check("settings_taken_over", taken.getAll().equals(expected));
            check("settings_old_deleted", !oldFile().exists());
            check("settings_types", SECRET.equals(taken.getString("text", null)) && taken.getInt("int", 0) == Integer.MIN_VALUE
                    && taken.getLong("long", 0) == Long.MAX_VALUE && taken.getFloat("float", 0) == 1.1f
                    && taken.getBoolean("yes", false) && !taken.getBoolean("no", true) && taken.getStringSet("texts", null).size() == 2);
            check("settings_missing", taken.getString("other", "missing").equals("missing") && !taken.contains("other"));
            taken.getStringSet("texts", null).clear();
            check("settings_set_is_a_copy", taken.getStringSet("texts", null).size() == 2);
            for (int i = 0; i < 200; i++) {
                taken.edit().putInt("counter", i).apply();
            }
            check("settings_seen_at_once", taken.getInt("counter", 0) == 199);
            char[] large = new char[LARGE];
            Arrays.fill(large, 'ن');
            check("settings_commit", taken.edit().putString("large", new String(large)).remove("int").commit());
        }
        // As after a start that was stopped before it deleted the old file, which must not win over what came later.
        old().edit().putInt("counter", -1).commit();
        try (SettingsDatabase database = new SettingsDatabase(context)) {
            SharedPreferences again = open(database);
            check("settings_kept_in_order", again.getInt("counter", 0) == 199);
            check("settings_removed", !again.contains("int"));
            check("settings_large", again.getString("large", "").length() == LARGE);
            check("settings_same_after_all", SECRET.equals(again.getString("text", null))
                    && new HashSet<>(Arrays.asList("", SECRET)).equals(again.getStringSet("texts", null)));
            check("settings_old_not_taken_twice", !oldFile().exists());
            check("settings_not_readable", !holds(SECRET) && !holds("counter"));
            open(database, "another").edit().putString("text", "stays").commit();
            again.edit().putString("text", "new").clear().commit();
            check("settings_cleared_first", again.getAll().equals(Collections.singletonMap("text", "new")));
        }
        try (SettingsDatabase database = new SettingsDatabase(context)) {
            check("settings_clear_kept", open(database).getAll().equals(Collections.singletonMap("text", "new")));
            check("settings_names_apart", "stays".equals(open(database, "another").getString("text", null)));
            // A value written while the old one could not be read yet stays when that is taken over later.
            database.write("late", false, Collections.singletonMap("text", "newer"));
            Map<String, Object> older = new LinkedHashMap<>();
            older.put("text", "older");
            older.put("other", "only there");
            database.importOld("late", older);
            Map<String, Object> merged = new LinkedHashMap<>();
            merged.put("text", "newer");
            merged.put("other", "only there");
            check("settings_import_keeps_newer", database.read("late").equals(merged) && database.isImported("late"));
        }
    }

    private static SharedPreferences.Editor fill(SharedPreferences.Editor edit) {
        return edit.putString("text", SECRET).putInt("int", Integer.MIN_VALUE).putLong("long", Long.MAX_VALUE).putFloat("float", 1.1f)
                .putBoolean("yes", true).putBoolean("no", false).putStringSet("texts", new HashSet<>(Arrays.asList("", SECRET)));
    }

    private SharedPreferences old() {
        return context.getSharedPreferences(NAME, Context.MODE_PRIVATE);
    }

    private File oldFile() {
        return new File(context.getDataDir(), "shared_prefs/" + NAME + ".xml");
    }

    private SharedPreferences open(SettingsDatabase database) {
        return open(database, NAME);
    }

    private SharedPreferences open(SettingsDatabase database, String name) {
        return new EncryptedPreferences(context, database, name);
    }

    /** Whether the text stands anywhere in the database's files. */
    private boolean holds(String text) throws Exception {
        File[] files = context.getDatabasePath(SettingsDatabase.DATABASE).getParentFile()
                .listFiles((directory, name) -> name.startsWith(SettingsDatabase.DATABASE));
        if (files == null || files.length == 0) {
            throw new IllegalStateException("no database to look in");
        }
        String wanted = new String(text.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1);
        for (File file : files) {
            if (new String(new AtomicFile(file).readFully(), StandardCharsets.ISO_8859_1).contains(wanted)) {
                return true;
            }
        }
        return false;
    }

    private void clean() {
        context.deleteSharedPreferences(NAME);
        context.deleteDatabase(EncryptedOpenHelper.encryptedName(SettingsDatabase.DATABASE));
    }

    private void check(String name, boolean passed) {
        checks.put(name, passed ? null : "not as expected");
    }
}
