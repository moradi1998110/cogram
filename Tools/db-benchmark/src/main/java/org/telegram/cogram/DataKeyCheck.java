package org.telegram.cogram;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.security.KeyStore;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Checks the app's own {@link DataKey}, which this tool compiles from the app's sources, against what can go wrong on a
 * phone. A new DataKey over the same files stands for a new start of the app.
 */
public final class DataKeyCheck {

    /** Each check's failure, or null where it passed. */
    private final Map<String, String> checks = new LinkedHashMap<>();
    private final File directory;

    private DataKeyCheck(File directory) {
        this.directory = directory;
    }

    public static Map<String, String> run(Context context) throws Exception {
        File directory = new File(context.getCacheDir(), "keys");
        directory.mkdirs();
        DataKeyCheck check = new DataKeyCheck(directory);
        try {
            check.clear();
            check.damage();
            check.clear();
            check.loss();
            check.clear();
            check.interruption();
            return check.checks;
        } finally {
            check.clear();
            directory.delete();
        }
    }

    /**
     * The key this tool keeps between its starts: made at the first one, and the same at every later one, whatever
     * happened to the phone between them. Answers what happened.
     */
    public static String lasting(Context context) throws IOException {
        DataKey key = new DataKey(context.getNoBackupFilesDir(), "lasting");
        DataKey.State state = key.load();
        File known = new File(context.getFilesDir(), "lasting");
        if (state == DataKey.State.NEW && !known.exists()) {
            write(known, key.get());
            key.setInUse();
            return "made";
        }
        if (state == DataKey.State.READY && Arrays.equals(read(known), key.get())) {
            return "the same";
        }
        return "FAILED, " + state + ", " + key.describe();
    }

    private void damage() throws Exception {
        DataKey first = start();
        expect("key_made", DataKey.State.NEW, first.load());
        byte[] key = first.get();
        expect("key_stays_new", DataKey.State.NEW, first.load());
        first.setInUse();

        DataKey second = start();
        check("key_closed_before_load", second.get() == null);
        expect("key_reopened", DataKey.State.READY, second.load());
        check("key_same", Arrays.equals(key, second.get()));

        // Each copy in turn is damaged; the other opens the key and repairs it.
        for (int copy = 0; copy < DataKey.COPIES; copy++) {
            byte[] stored = read(second.file(copy));
            stored[stored.length - 1] ^= 1;
            write(second.file(copy), stored);
            DataKey later = start();
            expect("copy_" + copy + "_changed", DataKey.State.READY, later.load());
            check("copy_" + copy + "_changed_same", Arrays.equals(key, later.get()));
        }
        for (int copy = 0; copy < DataKey.COPIES; copy++) {
            keyStore().deleteEntry(second.alias(copy));
            DataKey later = start();
            expect("keystore_lost_" + copy, DataKey.State.READY, later.load());
            check("keystore_lost_" + copy + "_same", Arrays.equals(key, later.get()));
        }
        check("copies_repaired", start().describe().equals("in use, copy 1 opens, copy 2 opens"));
        second.load();
        check("derived_differ", !Arrays.equals(second.derive("a"), second.derive("b")));
        check("derived_same", Arrays.equals(second.derive("a"), start(DataKey.State.READY).derive("a")));
        check("no_readable_key", !contains(read(second.file(0)), key) && !contains(read(second.file(1)), key));
    }

    private void loss() throws Exception {
        DataKey first = start();
        first.load();
        byte[] key = first.get();
        for (int copy = 0; copy < DataKey.COPIES; copy++) {
            write(first.file(copy), new byte[0]);
        }
        DataKey second = start();
        expect("lost_before_use", DataKey.State.NEW, second.load());
        check("lost_before_use_other", !Arrays.equals(key, second.get()));

        key = second.get();
        second.setInUse();
        byte[][] stored = new byte[DataKey.COPIES][];
        for (int copy = 0; copy < DataKey.COPIES; copy++) {
            stored[copy] = read(second.file(copy));
            write(second.file(copy), new byte[0]);
        }
        DataKey third = start();
        expect("lost_in_use", DataKey.State.LOCKED, third.load());
        check("lost_in_use_closed", third.get() == null);
        check("lost_in_use_untouched", third.file(0).length() == 0 && third.file(1).length() == 0);
        // As after a fault that passes: the same process opens the key once a copy is readable again.
        write(third.file(1), stored[1]);
        check("recovered", third.load() == DataKey.State.READY && Arrays.equals(key, third.get()));
        check("recovered_repaired", start().describe().equals("in use, copy 1 opens, copy 2 opens"));

        for (int copy = 0; copy < DataKey.COPIES; copy++) {
            check("file_gone_" + copy, third.file(copy).delete());
        }
        expect("files_gone_in_use", DataKey.State.LOCKED, start().load());
        check("files_gone_none_made", !third.file(0).exists() && !third.file(1).exists());
    }

    private void interruption() throws Exception {
        // The app was stopped after the first copy was written.
        DataKey first = start();
        first.load();
        byte[] key = first.get();
        check("second_copy_gone", first.file(1).delete());
        DataKey second = start();
        expect("half_made", DataKey.State.READY, second.load());
        check("half_made_same", Arrays.equals(key, second.get()));
        check("half_made_repaired", start().describe().equals("not in use, copy 1 opens, copy 2 opens"));
    }

    private DataKey start() {
        return new DataKey(directory, "check");
    }

    private DataKey start(DataKey.State expected) {
        DataKey key = start();
        expect("start_" + checks.size(), expected, key.load());
        return key;
    }

    private void expect(String name, DataKey.State expected, DataKey.State actual) {
        checks.put(name, expected == actual ? null : "expected " + expected + ", got " + actual);
    }

    private void check(String name, boolean passed) {
        checks.put(name, passed ? null : "not so");
    }

    private void clear() throws Exception {
        File[] files = directory.listFiles();
        if (files != null) {
            for (File file : files) {
                file.delete();
            }
        }
        for (int copy = 0; copy < DataKey.COPIES; copy++) {
            keyStore().deleteEntry(start().alias(copy));
        }
    }

    private static KeyStore keyStore() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        return store;
    }

    private static boolean contains(byte[] bytes, byte[] part) {
        for (int i = 0; i + part.length <= bytes.length; i++) {
            if (Arrays.equals(part, Arrays.copyOfRange(bytes, i, i + part.length))) return true;
        }
        return false;
    }

    private static byte[] read(File file) throws IOException {
        byte[] bytes = new byte[(int) file.length()];
        try (FileInputStream in = new FileInputStream(file)) {
            int length = 0;
            while (length < bytes.length) {
                int read = in.read(bytes, length, bytes.length - length);
                if (read < 0) throw new IOException("cut short");
                length += read;
            }
        }
        return bytes;
    }

    private static void write(File file, byte[] bytes) throws IOException {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(bytes);
        }
    }
}
