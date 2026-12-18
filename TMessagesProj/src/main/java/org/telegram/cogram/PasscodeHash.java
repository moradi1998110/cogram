package org.telegram.cogram;

import org.bouncycastle.crypto.generators.Argon2BytesGenerator;
import org.bouncycastle.crypto.params.Argon2Parameters;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;

/**
 * How the app lock's passcode is kept: with Argon2id, which makes every guess cost time and memory, so that a copy of the
 * settings does not give the passcode away in seconds as a single SHA-256 does.
 *
 * <p>The cost belongs to the format's version, here in the code, and is never read from what is stored: a changed file
 * cannot make the app work for as long as it likes.
 */
public final class PasscodeHash {

    public static final int SALT_LENGTH = 16;

    /** Older hashes are MD5 or SHA-256 in hexadecimal, which never hold a '$'. */
    private static final String PREFIX = "argon2id-1$";
    // OWASP's first choice for Argon2id: 19 MiB, two passes, one lane.
    private static final int MEMORY_KIB = 19 * 1024;
    private static final int PASSES = 2;
    private static final int LANES = 1;
    private static final int LENGTH = 32;
    private static final char[] DIGITS = "0123456789abcdef".toCharArray();

    private PasscodeHash() {
    }

    /** The hash to keep for the passcode, with a salt of {@link #SALT_LENGTH} random bytes made for it. Takes a moment. */
    public static String make(String passcode, byte[] salt) {
        return PREFIX + hex(derive(passcode, salt));
    }

    /** Whether the hash is in this format; an older one is to be replaced once the passcode is entered right. */
    public static boolean isCurrent(String hash) {
        return hash != null && hash.startsWith(PREFIX);
    }

    /** Whether the passcode is the one the hash was made of. Takes a moment, the same whatever the answer. */
    public static boolean matches(String passcode, byte[] salt, String hash) {
        if (!isCurrent(hash) || salt == null || salt.length != SALT_LENGTH) {
            return false;
        }
        byte[] actual = derive(passcode, salt);
        byte[] expected = unhex(hash.substring(PREFIX.length()));
        return expected != null && MessageDigest.isEqual(expected, actual);
    }

    /** The passcode made into {@link #LENGTH} bytes with Argon2id; also the key {@link ContentKey} wraps with it. */
    static byte[] derive(String passcode, byte[] salt) {
        if (salt.length != SALT_LENGTH) {
            throw new IllegalArgumentException("a salt of " + salt.length + " bytes");
        }
        byte[] secret = passcode.getBytes(StandardCharsets.UTF_8);
        try {
            Argon2BytesGenerator generator = new Argon2BytesGenerator();
            generator.init(new Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
                    .withVersion(Argon2Parameters.ARGON2_VERSION_13)
                    .withMemoryAsKB(MEMORY_KIB)
                    .withIterations(PASSES)
                    .withParallelism(LANES)
                    .withSalt(salt)
                    .build());
            byte[] hash = new byte[LENGTH];
            generator.generateBytes(secret, hash);
            return hash;
        } finally {
            Arrays.fill(secret, (byte) 0);
        }
    }

    private static String hex(byte[] bytes) {
        char[] text = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            text[2 * i] = DIGITS[(bytes[i] >> 4) & 0xf];
            text[2 * i + 1] = DIGITS[bytes[i] & 0xf];
        }
        return new String(text);
    }

    /** Null when the text is not {@link #LENGTH} bytes in lowercase hexadecimal. */
    private static byte[] unhex(String text) {
        if (text.length() != LENGTH * 2) {
            return null;
        }
        byte[] bytes = new byte[LENGTH];
        for (int i = 0; i < LENGTH; i++) {
            int high = Character.digit(text.charAt(2 * i), 16);
            int low = Character.digit(text.charAt(2 * i + 1), 16);
            if (high < 0 || low < 0) {
                return null;
            }
            bytes[i] = (byte) ((high << 4) | low);
        }
        return bytes;
    }
}
