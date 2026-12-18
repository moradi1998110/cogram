package org.telegram.cogram;

import android.content.Context;
import android.os.SystemClock;
import android.util.AtomicFile;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Checks the app's own {@link ContentKey}, compiled here from the app's sources, on a phone's real keystore: setting,
 * changing and removing the passcode, wrong passcodes, sealing while shut, and changed or missing files. A new
 * ContentKey over the same files stands for a new start of the app.
 */
public final class ContentKeyCheck {

    private static final String NAME = "content-check";
    private static final byte[] PLAIN = "a message that arrived while the app was locked".getBytes(StandardCharsets.UTF_8);
    private static final byte[] CONTEXT = "message 1, body".getBytes(StandardCharsets.UTF_8);

    /** Each check's failure, or null where it passed. */
    private final Map<String, String> checks = new LinkedHashMap<>();
    private final File directory;
    private long unlockMillis;

    private ContentKeyCheck(File directory) {
        this.directory = directory;
    }

    public static Map<String, String> run(Context context) {
        File directory = new File(context.getCacheDir(), "content-keys");
        directory.mkdirs();
        ContentKeyCheck check = new ContentKeyCheck(directory);
        try {
            check.passcodes();
            check.sealing();
            check.downgrade();
            check.repair();
            check.changedPublicKey();
            check.reset();
        } catch (Exception e) {
            check.checks.put("content_key_runs", e.toString());
        } finally {
            fresh(directory).reset();
            directory.delete();
        }
        check.checks.put("content_key_unlock_time", check.unlockMillis < 3_000 ? null : check.unlockMillis + " ms");
        return check.checks;
    }

    private static ContentKey fresh(File directory) {
        return new ContentKey(directory, NAME);
    }

    private void expect(String name, boolean passed, String failure) {
        checks.put(name, passed ? null : failure);
    }

    private void passcodes() {
        ContentKey made = fresh(directory);
        made.reset();
        expect("content_key_none_at_first", !made.exists() && !made.needsPasscode(), "a key was there");
        expect("content_key_bound", made.bind("246810") && made.isOpen() && made.needsPasscode(), "not bound");
        byte[] first = made.derive("check");

        ContentKey started = fresh(directory);
        expect("content_key_shut_after_start", !started.isOpen() && started.derive("check") == null, "open without the passcode");
        expect("content_key_no_open_without_passcode", !started.openWithoutPasscode(), "opened without the passcode");
        expect("content_key_wrong_passcode", !started.unlock("246811"), "a wrong passcode opened it");
        long start = SystemClock.elapsedRealtime();
        boolean opened = started.unlock("246810");
        unlockMillis = SystemClock.elapsedRealtime() - start;
        expect("content_key_right_passcode", opened && Arrays.equals(first, started.derive("check")), "the passcode did not open the same key");

        int[] oldSlots = slots();
        expect("content_key_changed", started.bind("new passcode!"), "not changed");
        ContentKey afterChange = fresh(directory);
        expect("content_key_old_passcode_refused", !afterChange.unlock("246810"), "the old passcode still opens it");
        expect("content_key_new_passcode", afterChange.unlock("new passcode!") && Arrays.equals(first, afterChange.derive("check")),
                "the new passcode did not open the same key");
        boolean oldGone = true;
        for (int copy = 0; copy < ContentKey.COPIES; copy++) {
            oldGone &= !hasAlias(afterChange.alias(copy, oldSlots[copy]));
        }
        expect("content_key_old_keystore_keys_deleted", oldGone, "an old keystore key is left");

        expect("content_key_unbound", afterChange.unbind() && !afterChange.needsPasscode(), "not unbound");
        ContentKey afterRemoval = fresh(directory);
        expect("content_key_opens_without_passcode", afterRemoval.openWithoutPasscode() && Arrays.equals(first, afterRemoval.derive("check")),
                "the key did not open by the keystore alone");
        expect("content_key_bound_again", afterRemoval.bind("246810"), "not bound again");
    }

    private void sealing() throws Exception {
        ContentKey shut = fresh(directory);
        byte[] sealed = shut.seal(PLAIN, CONTEXT);
        expect("seal_while_shut", sealed != null && !contains(sealed, PLAIN), "not sealed, or plain inside");
        boolean refused;
        try {
            shut.openSealed(sealed, CONTEXT);
            refused = false;
        } catch (java.security.GeneralSecurityException e) {
            refused = true;
        }
        expect("seal_unreadable_while_shut", refused, "read while shut");
        expect("seal_unlock", shut.unlock("246810"), "not unlocked");
        expect("seal_read_after_unlock", Arrays.equals(PLAIN, shut.openSealed(sealed, CONTEXT)), "not the same bytes");
        expect("seal_other_context_refused", fails(shut, sealed, "message 2, body".getBytes(StandardCharsets.UTF_8)), "opened in another place");
        byte[] changed = sealed.clone();
        changed[changed.length - 1] ^= 1;
        expect("seal_changed_refused", fails(shut, changed, CONTEXT), "changed bytes opened");
        byte[] again = shut.seal(PLAIN, CONTEXT);
        expect("seal_each_different", again != null && !Arrays.equals(sealed, again), "the same sealed bytes twice");
    }

    /** A passcode copy marked as keystore only must not open: the mark is bound to the copy. */
    private void downgrade() throws IOException {
        for (int copy = 0; copy < ContentKey.COPIES; copy++) {
            byte[] stored = new AtomicFile(fresh(directory).file(copy)).readFully();
            stored[1] = 0;
            write(fresh(directory).file(copy), stored);
        }
        ContentKey changed = fresh(directory);
        expect("content_key_downgrade_refused", !changed.openWithoutPasscode() && !changed.unlock("246810"), "opened without the passcode");
        changed.reset();
        expect("content_key_bound_after_downgrade", fresh(directory).bind("246810"), "not bound");
    }

    /** A copy lost or damaged is written again at the next unlock. */
    private void repair() throws IOException {
        ContentKey key = fresh(directory);
        key.file(1).delete();
        expect("content_key_one_copy_opens", key.unlock("246810"), "one copy did not open it");
        expect("content_key_copy_repaired", key.file(1).exists() && fresh(directory).unlock("246810"), "not repaired");
        byte[] stored = new AtomicFile(key.file(0)).readFully();
        stored[stored.length - 1] ^= 1;
        write(key.file(0), stored);
        ContentKey damaged = fresh(directory);
        expect("content_key_damaged_copy", damaged.unlock("246810"), "a damaged copy stopped it");
        expect("content_key_damaged_repaired", fresh(directory).unlock("246810"), "not repaired");
    }

    /** A public key changed on the disk, which would seal to someone else, stops the key instead of going unnoticed. */
    private void changedPublicKey() throws IOException {
        ContentKey key = fresh(directory);
        byte[] stored = new AtomicFile(key.pairFile()).readFully();
        byte[] original = stored.clone();
        stored[5] ^= 1;
        write(key.pairFile(), stored);
        expect("content_key_changed_public_key", !fresh(directory).unlock("246810"), "opened with a changed public key");
        write(key.pairFile(), original);
        expect("content_key_public_key_restored", fresh(directory).unlock("246810"), "not opened again");
    }

    private void reset() {
        ContentKey key = fresh(directory);
        int[] slots = slots();
        key.reset();
        boolean gone = !key.exists() && !key.pairFile().exists();
        for (int copy = 0; copy < ContentKey.COPIES; copy++) {
            gone &= !hasAlias(key.alias(copy, slots[copy]));
        }
        expect("content_key_reset", gone, "something is left");
    }

    private int[] slots() {
        int[] slots = new int[ContentKey.COPIES];
        for (int copy = 0; copy < ContentKey.COPIES; copy++) {
            try {
                slots[copy] = new AtomicFile(fresh(directory).file(copy)).readFully()[2];
            } catch (IOException e) {
                slots[copy] = -1;
            }
        }
        return slots;
    }

    private static boolean fails(ContentKey key, byte[] sealed, byte[] context) {
        try {
            key.openSealed(sealed, context);
            return false;
        } catch (java.security.GeneralSecurityException e) {
            return true;
        }
    }

    private static boolean contains(byte[] data, byte[] part) {
        outer:
        for (int i = 0; i + part.length <= data.length; i++) {
            for (int j = 0; j < part.length; j++) {
                if (data[i + j] != part[j]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }

    private static boolean hasAlias(String alias) {
        try {
            KeyStore store = KeyStore.getInstance("AndroidKeyStore");
            store.load(null);
            return store.containsAlias(alias);
        } catch (Exception e) {
            return true;
        }
    }

    private static void write(File target, byte[] content) throws IOException {
        AtomicFile file = new AtomicFile(target);
        FileOutputStream out = file.startWrite();
        out.write(content);
        file.finishWrite(out);
    }
}
