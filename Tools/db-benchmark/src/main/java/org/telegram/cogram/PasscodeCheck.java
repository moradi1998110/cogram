package org.telegram.cogram;

import android.os.SystemClock;

import org.bouncycastle.crypto.generators.Argon2BytesGenerator;
import org.bouncycastle.crypto.params.Argon2Parameters;

import java.security.SecureRandom;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/** Checks the app lock's {@link PasscodeHash}, and how long it makes the person wait. */
public final class PasscodeCheck {

    // RFC 9106, 5.3: the Argon2id test vector.
    private static final String RFC_TAG = "0d640df58d78766c08c037a34a8b53c9d01ef0452d75b65eb52520e96b01e659";

    private final Map<String, String> checks = new LinkedHashMap<>();
    private final SecureRandom random = new SecureRandom();

    private PasscodeCheck() {
    }

    public static Map<String, String> run() {
        PasscodeCheck check = new PasscodeCheck();
        check.library();
        check.hashes();
        return check.checks;
    }

    /** The slowest of a few hashes, in milliseconds: what entering the passcode adds. */
    public static long millis() {
        byte[] salt = new byte[PasscodeHash.SALT_LENGTH];
        long slowest = 0;
        for (int i = 0; i < 3; i++) {
            long start = SystemClock.elapsedRealtime();
            PasscodeHash.make("123456", salt);
            slowest = Math.max(slowest, SystemClock.elapsedRealtime() - start);
        }
        return slowest;
    }

    private void library() {
        byte[] password = filled(32, 1);
        Argon2BytesGenerator generator = new Argon2BytesGenerator();
        generator.init(new Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
                .withVersion(Argon2Parameters.ARGON2_VERSION_13)
                .withMemoryAsKB(32).withIterations(3).withParallelism(4)
                .withSalt(filled(16, 2)).withSecret(filled(8, 3)).withAdditional(filled(12, 4))
                .build());
        byte[] tag = new byte[32];
        generator.generateBytes(password, tag);
        check("passcode_rfc9106_vector", RFC_TAG.equals(hex(tag)));
    }

    private void hashes() {
        byte[] salt = salt();
        String hash = PasscodeHash.make("1234", salt);
        check("passcode_current", PasscodeHash.isCurrent(hash));
        check("passcode_matches", PasscodeHash.matches("1234", salt, hash));
        check("passcode_wrong", !PasscodeHash.matches("1235", salt, hash) && !PasscodeHash.matches("", salt, hash));
        check("passcode_other_salt", !PasscodeHash.matches("1234", salt(), hash));
        check("passcode_salt_counts", !hash.equals(PasscodeHash.make("1234", salt())));
        check("passcode_same_twice", hash.equals(PasscodeHash.make("1234", salt)));

        char last = hash.charAt(hash.length() - 1);
        String changed = hash.substring(0, hash.length() - 1) + (last == '0' ? '1' : '0');
        check("passcode_changed_hash", !PasscodeHash.matches("1234", salt, changed));
        check("passcode_short_hash", !PasscodeHash.matches("1234", salt, hash.substring(0, hash.length() - 2)));
        check("passcode_not_hex", !PasscodeHash.matches("1234", salt, hash.substring(0, hash.length() - 1) + 'z'));
        check("passcode_bad_salt", !PasscodeHash.matches("1234", new byte[8], hash) && !PasscodeHash.matches("1234", null, hash));

        String sha256 = "03ac674216f3e15c761ee1a5e255f067953623c8b388b4459e13f978d7c846f4";
        check("passcode_old_not_current", !PasscodeHash.isCurrent(sha256) && !PasscodeHash.isCurrent("")
                && !PasscodeHash.isCurrent(null) && !PasscodeHash.matches("1234", salt, sha256));

        String words = "كلمة سر طويلة 🔐 with words";
        String wordsHash = PasscodeHash.make(words, salt);
        check("passcode_any_text", PasscodeHash.matches(words, salt, wordsHash) && !PasscodeHash.matches("كلمة سر طويلة", salt, wordsHash));
    }

    private byte[] salt() {
        byte[] salt = new byte[PasscodeHash.SALT_LENGTH];
        random.nextBytes(salt);
        return salt;
    }

    private static byte[] filled(int length, int value) {
        byte[] bytes = new byte[length];
        Arrays.fill(bytes, (byte) value);
        return bytes;
    }

    private static String hex(byte[] bytes) {
        StringBuilder text = new StringBuilder();
        for (byte b : bytes) {
            text.append(String.format("%02x", b));
        }
        return text.toString();
    }

    private void check(String name, boolean passed) {
        checks.put(name, passed ? null : "not as expected");
    }
}
