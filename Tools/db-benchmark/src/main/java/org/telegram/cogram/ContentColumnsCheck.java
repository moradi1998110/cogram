package org.telegram.cogram;

import android.content.Context;
import android.os.SystemClock;

import java.io.File;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Checks the app's own {@link ContentColumns} on a phone: plain values pass, encrypted and sealed values come back the
 * same, sealed ones only once the key opens, and none can be moved to another message or column, or changed.
 */
public final class ContentColumnsCheck {

    private static final String TEXT = "مرحبا، this is a message 😀 with a link https://example.org/a#key";
    private static final int TIMED = 1000;

    private final Map<String, String> checks = new LinkedHashMap<>();

    public static Map<String, String> run(Context context) {
        File directory = new File(context.getCacheDir(), "content-columns");
        directory.mkdirs();
        ContentKey key = new ContentKey(directory, "columns-check");
        ContentColumnsCheck check = new ContentColumnsCheck();
        try {
            key.reset();
            check.run(directory, key);
        } catch (Exception e) {
            check.checks.put("columns_run", e.toString());
        } finally {
            key.reset();
            directory.delete();
        }
        return check.checks;
    }

    private void expect(String name, boolean passed, String failure) {
        checks.put(name, passed ? null : failure);
    }

    private static void overwrite(File target, byte[] content) throws java.io.IOException {
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(target)) {
            out.write(content);
        }
    }

    private void run(File directory, ContentKey key) throws java.io.IOException {
        expect("columns_key_bound", key.bind("135790"), "not bound");
        ContentColumns columns = new ContentColumns(key);

        expect("columns_plain_passes", TEXT.equals(columns.decode("body", "row-1", TEXT)), "plain text changed");
        expect("columns_off_writes_plain", TEXT.equals(columns.encode("body", "row-1", TEXT)), "written encoded while off");

        String symmetric = columns.encode("body", "row-1", TEXT, false);
        expect("columns_symmetric_hidden", symmetric != null && ContentColumns.isEncodedValue(symmetric) && !symmetric.contains("example"),
                "not encoded");
        expect("columns_symmetric_reads", TEXT.equals(columns.decode("body", "row-1", symmetric)), "not the same text");
        expect("columns_other_row_refused", symmetric.equals(columns.decode("body", "row-2", symmetric)), "read in another row");
        expect("columns_other_column_refused", symmetric.equals(columns.decode("reactions", "row-1", symmetric)), "read in another column");
        // One bit of the ciphertext flipped. (Changing a Base64 letter near the end could leave the bytes as they were,
        // when only its unused padding bits changed.)
        int head = ContentColumns.PREFIX.length() + 1;
        byte[] payload = android.util.Base64.decode(symmetric.substring(head), android.util.Base64.NO_WRAP);
        payload[payload.length / 2] ^= 0x01;
        String changed = symmetric.substring(0, head) + android.util.Base64.encodeToString(payload, android.util.Base64.NO_WRAP);
        expect("columns_changed_refused", changed.equals(columns.decode("body", "row-1", changed)), "changed text read");

        ContentKey shut = new ContentKey(directory, "columns-check");
        ContentColumns locked = new ContentColumns(shut);
        locked.setWriting(true);
        String sealed = locked.encode("body", "row-3", TEXT);
        expect("columns_sealed_while_shut", sealed != null && sealed.startsWith(ContentColumns.PREFIX + ContentColumns.SEALED),
                "not sealed while shut");
        expect("columns_sealed_unreadable_while_shut", sealed.equals(locked.decode("body", "row-3", sealed)), "read while shut");
        expect("columns_symmetric_unreadable_while_shut", symmetric.equals(locked.decode("body", "row-1", symmetric)), "read while shut");
        // A public key put in place of the key's own, by whoever can write the files: nothing is sealed to it.
        java.io.File pair = shut.pairFile();
        byte[] kept = new android.util.AtomicFile(pair).readFully();
        byte[] swapped = kept.clone();
        swapped[1] ^= 0x01;
        overwrite(pair, swapped);
        ContentKey fooled = new ContentKey(directory, "columns-check");
        expect("columns_swapped_public_key_refused", fooled.seal(TEXT.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                new byte[]{1}) == null, "sealed to a public key that is not the key's own");
        overwrite(pair, kept);
        ContentKey trusted = new ContentKey(directory, "columns-check");
        expect("columns_own_public_key_seals_while_shut", trusted.seal(TEXT.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                new byte[]{1}) != null, "the key's own public key did not seal");
        expect("columns_unlock", shut.unlock("135790"), "not unlocked");
        expect("columns_sealed_reads_after_unlock", TEXT.equals(locked.decode("body", "row-3", sealed)), "not the same text");
        expect("columns_symmetric_reads_after_unlock", TEXT.equals(locked.decode("body", "row-1", symmetric)), "not the same text");
        String open = locked.encode("body", "row-4", TEXT);
        expect("columns_symmetric_while_open", open != null && open.startsWith(ContentColumns.PREFIX + ContentColumns.SYMMETRIC),
                "not encrypted with the open key");
        String lookalike = ContentColumns.PREFIX + "s not really encoded";
        expect("columns_lookalike_kept", lookalike.equals(locked.decode("body", "row-5", lookalike)), "a look-alike was changed");

        long start = SystemClock.elapsedRealtime();
        for (int i = 0; i < TIMED; i++) {
            locked.decode("body", "row-4", open);
        }
        long readMicros = (SystemClock.elapsedRealtime() - start) * 1000 / TIMED;
        start = SystemClock.elapsedRealtime();
        for (int i = 0; i < 100; i++) {
            columns.encode("body", "row-6", TEXT, true);
        }
        long sealMicros = (SystemClock.elapsedRealtime() - start) * 1000 / 100;
        // Reading sealed text back, as every unlock does for what the engine held in memory as the app locked.
        String sealedText = columns.encode("body", "row-7", TEXT, true);
        start = SystemClock.elapsedRealtime();
        for (int i = 0; i < 100; i++) {
            columns.decode("body", "row-7", sealedText);
        }
        long openMicros = (SystemClock.elapsedRealtime() - start) * 1000 / 100;
        checks.put("columns_sealed_read_time_" + openMicros + "us", openMicros < 20_000 ? null : "too slow");
        checks.put("columns_read_time_" + readMicros + "us", readMicros < 2_000 ? null : "too slow");
        checks.put("columns_seal_time_" + sealMicros + "us", sealMicros < 20_000 ? null : "too slow");
    }
}
