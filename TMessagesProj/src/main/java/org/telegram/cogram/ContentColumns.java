package org.telegram.cogram;

import android.util.Base64;
import android.util.Log;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import eu.siacs.conversations.persistance.ColumnCodec;

/**
 * Keeps columns of the engine's database encrypted with the {@link ContentKey}: with the key itself while it is open, or
 * sealed to its public key while it is shut, so that what arrives while the app is locked is stored and read only after
 * the passcode. Each value is bound to its column and row, so it cannot be moved to another message.
 *
 * <p>Reading takes plain values as they are, so values written before stay readable. Writing encoded is switched on
 * separately ({@link #setWriting}), only once everything that reads these columns goes through here.
 */
final class ContentColumns implements ColumnCodec.Codec {

    /** A character of Unicode's private area, which no text a person sends starts with by chance. */
    static final String PREFIX = "pc1";
    static final char SYMMETRIC = 's';
    static final char SEALED = 'h';

    private static final String CIPHER = "AES/GCM/NoPadding";
    private static final String PURPOSE = "engine-columns";
    private static final int IV_BYTES = 12;
    private static final int TAG_BYTES = 16;
    private static final String TAG = "ContentColumns";

    private final ContentKey key;
    private volatile boolean writing;

    ContentColumns(ContentKey key) {
        this.key = key;
    }

    void setWriting(boolean value) {
        writing = value;
    }

    /** How many values were kept unencrypted since the app started, for the lock's log; see encode. */
    static final java.util.concurrent.atomic.AtomicInteger plainKept = new java.util.concurrent.atomic.AtomicInteger();

    @Override
    public String encode(String column, String row, String value) {
        // A message read while the key was shut keeps its stored value, which is written back as it is.
        // Empty text stays empty: the app's queries tell rows apart by it.
        if (!writing || value == null || value.isEmpty() || isEncodedValue(value)) {
            return value;
        }
        String encoded = encode(column, row, value, !key.isOpen());
        if (encoded == null) {
            // The key shut as it was asked: sealed instead, which needs only its public half.
            encoded = encode(column, row, value, true);
        }
        if (encoded == null) {
            // Only with a damaged key pair. Losing a message would be worse than keeping it under the data key
            // alone; the migration encrypts it once the key opens again.
            Log.e(TAG, "a value was kept unencrypted: the content key could neither encrypt nor seal");
            plainKept.incrementAndGet();
            return value;
        }
        return encoded;
    }

    /** The value encrypted with the open key, or sealed to its public key; null where that is not possible. */
    String encode(String column, String row, String value, boolean sealed) {
        byte[] plain = value.getBytes(StandardCharsets.UTF_8);
        byte[] context = context(column, row);
        byte[] payload;
        try {
            payload = sealed ? key.seal(plain, context) : encrypt(plain, context);
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
        if (payload == null) {
            return null;
        }
        return PREFIX + (sealed ? SEALED : SYMMETRIC) + Base64.encodeToString(payload, Base64.NO_WRAP);
    }

    @Override
    public String decode(String column, String row, String stored) {
        if (stored == null || !stored.startsWith(PREFIX) || stored.length() <= PREFIX.length() + 1) {
            return stored;
        }
        char mode = stored.charAt(PREFIX.length());
        if (mode != SYMMETRIC && mode != SEALED) {
            return stored;
        }
        byte[] plain = null;
        try {
            byte[] payload = Base64.decode(stored.substring(PREFIX.length() + 1), Base64.NO_WRAP);
            byte[] context = context(column, row);
            plain = mode == SEALED ? key.openSealed(payload, context) : decrypt(payload, context);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            // Shut, changed, or text that only looks encoded: it stays as stored, and is read again once the key opens.
            Log.w(TAG, "a value stays encoded: " + e.getClass().getSimpleName());
            return stored;
        } finally {
            if (plain != null) {
                Arrays.fill(plain, (byte) 0);
            }
        }
    }

    @Override
    public boolean isEncoded(String value) {
        return isEncodedValue(value);
    }

    /** Whether the stored value is encoded, opened or not. */
    static boolean isEncodedValue(String stored) {
        return stored != null && stored.startsWith(PREFIX);
    }

    private byte[] encrypt(byte[] plain, byte[] context) {
        byte[] subkey = key.derive(PURPOSE);
        if (subkey == null) {
            return null;
        }
        try {
            byte[] iv = new byte[IV_BYTES];
            new SecureRandom().nextBytes(iv);
            Cipher cipher = Cipher.getInstance(CIPHER);
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(subkey, "AES"), new GCMParameterSpec(TAG_BYTES * 8, iv));
            cipher.updateAAD(context);
            byte[] encrypted = cipher.doFinal(plain);
            byte[] payload = new byte[IV_BYTES + encrypted.length];
            System.arraycopy(iv, 0, payload, 0, IV_BYTES);
            System.arraycopy(encrypted, 0, payload, IV_BYTES, encrypted.length);
            return payload;
        } catch (GeneralSecurityException | RuntimeException e) {
            Log.e(TAG, "not encrypted: " + e.getClass().getSimpleName());
            return null;
        } finally {
            Arrays.fill(subkey, (byte) 0);
        }
    }

    private byte[] decrypt(byte[] payload, byte[] context) throws GeneralSecurityException {
        byte[] subkey = key.derive(PURPOSE);
        if (subkey == null) {
            throw new GeneralSecurityException("the key is shut");
        }
        if (payload.length < IV_BYTES + TAG_BYTES) {
            throw new GeneralSecurityException("too short");
        }
        try {
            Cipher cipher = Cipher.getInstance(CIPHER);
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(subkey, "AES"), new GCMParameterSpec(TAG_BYTES * 8, payload, 0, IV_BYTES));
            cipher.updateAAD(context);
            return cipher.doFinal(payload, IV_BYTES, payload.length - IV_BYTES);
        } finally {
            Arrays.fill(subkey, (byte) 0);
        }
    }

    private static byte[] context(String column, String row) {
        return ("phogram-column-1\u0000" + column + "\u0000" + (row == null ? "" : row)).getBytes(StandardCharsets.UTF_8);
    }
}
