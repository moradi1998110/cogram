package org.telegram.cogram;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;

/**
 * Preferences kept in {@link SettingsDatabase} instead of a file anyone with the phone's storage can read. They work as
 * Android's do: values are read from memory, and a change is seen at once and written in the background. The first use
 * takes over what Android's preferences of the same name hold, and deletes those.
 */
public final class EncryptedPreferences implements SharedPreferences {

    private static final String TAG = "EncryptedPreferences";
    private static final Map<String, EncryptedPreferences> OPEN = new HashMap<>();
    /** One thread, so that changes are written in the order they were made. */
    private static final Executor WRITER = Executors.newSingleThreadExecutor(work -> new Thread(work, TAG));

    private final SettingsDatabase database;
    private final String name;
    private final Map<String, Object> values;

    public static EncryptedPreferences of(Context context, String name) {
        synchronized (OPEN) {
            EncryptedPreferences preferences = OPEN.get(name);
            if (preferences == null) {
                preferences = new EncryptedPreferences(context, SettingsDatabase.of(context), name);
                OPEN.put(name, preferences);
            }
            return preferences;
        }
    }

    EncryptedPreferences(Context context, SettingsDatabase database, String name) {
        this.database = database;
        this.name = name;
        if (!database.isImported(name)) {
            database.importOld(name, context.getSharedPreferences(name, Context.MODE_PRIVATE).getAll());
        }
        // Also when an earlier start was stopped right before this.
        if (!context.deleteSharedPreferences(name)) {
            Log.w(TAG, "the old file of " + name + " was not deleted");
        }
        values = database.read(name);
    }

    @Override
    public synchronized Map<String, ?> getAll() {
        return new HashMap<>(values);
    }

    private synchronized <T> T get(String key, Class<T> type, T missing) {
        Object value = values.get(key);
        return value == null ? missing : type.cast(value);
    }

    @Override
    public String getString(String key, String missing) {
        return get(key, String.class, missing);
    }

    @Override
    @SuppressWarnings("unchecked")
    public Set<String> getStringSet(String key, Set<String> missing) {
        Set<String> value = get(key, Set.class, null);
        return value == null ? missing : new HashSet<>(value);
    }

    @Override
    public int getInt(String key, int missing) {
        return get(key, Integer.class, missing);
    }

    @Override
    public long getLong(String key, long missing) {
        return get(key, Long.class, missing);
    }

    @Override
    public float getFloat(String key, float missing) {
        return get(key, Float.class, missing);
    }

    @Override
    public boolean getBoolean(String key, boolean missing) {
        return get(key, Boolean.class, missing);
    }

    @Override
    public synchronized boolean contains(String key) {
        return values.containsKey(key);
    }

    @Override
    public Editor edit() {
        return new Change();
    }

    /** Nothing in the app listens to these; better to say so than to stay silent. */
    @Override
    public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {
        throw new UnsupportedOperationException();
    }

    @Override
    public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {
        throw new UnsupportedOperationException();
    }

    /** Changes the values in memory and answers the work that writes what is different, already on its way. */
    private synchronized FutureTask<Void> change(boolean clear, Map<String, Object> changes) {
        boolean cleared = clear && !values.isEmpty();
        if (cleared) {
            values.clear();
        }
        Map<String, Object> different = new HashMap<>();
        for (Map.Entry<String, Object> change : changes.entrySet()) {
            Object value = change.getValue();
            Object before = value == null ? values.remove(change.getKey()) : values.put(change.getKey(), value);
            if (!Objects.equals(before, value)) {
                different.put(change.getKey(), value);
            }
        }
        FutureTask<Void> write = new FutureTask<>(() -> {
            if (cleared || !different.isEmpty()) {
                try {
                    database.write(name, cleared, different);
                } catch (RuntimeException e) {
                    Log.e(TAG, name + " was not written", e);
                    throw e;
                }
            }
            return null;
        });
        WRITER.execute(write);
        return write;
    }

    private final class Change implements Editor {

        private Map<String, Object> changes = new HashMap<>();
        private boolean clear;

        private synchronized Editor put(String key, Object value) {
            changes.put(key, value);
            return this;
        }

        @Override
        public Editor putString(String key, String value) {
            return put(key, value);
        }

        @Override
        public Editor putStringSet(String key, Set<String> value) {
            return put(key, value == null ? null : new HashSet<>(value));
        }

        @Override
        public Editor putInt(String key, int value) {
            return put(key, value);
        }

        @Override
        public Editor putLong(String key, long value) {
            return put(key, value);
        }

        @Override
        public Editor putFloat(String key, float value) {
            return put(key, value);
        }

        @Override
        public Editor putBoolean(String key, boolean value) {
            return put(key, value);
        }

        @Override
        public Editor remove(String key) {
            return put(key, null);
        }

        @Override
        public synchronized Editor clear() {
            clear = true;
            return this;
        }

        private synchronized FutureTask<Void> finish() {
            FutureTask<Void> write = change(clear, changes);
            changes = new HashMap<>();
            clear = false;
            return write;
        }

        @Override
        public void apply() {
            finish();
        }

        @Override
        public boolean commit() {
            FutureTask<Void> write = finish();
            try {
                write.get();
                return true;
            } catch (ExecutionException e) {
                return false;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }
}
