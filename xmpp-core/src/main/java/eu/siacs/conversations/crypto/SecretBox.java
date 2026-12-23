package eu.siacs.conversations.crypto;

import android.os.SystemClock;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.util.Log;
import eu.siacs.conversations.Config;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Encrypts an account's secrets for the database with a key that Android's keystore keeps and never
 * gives out, so a copy of the database alone signs in nowhere.
 *
 * <p>A keystore can fail. A secret it cannot encrypt, or not decrypt again, is stored as it is; one
 * it cannot decrypt now is left encrypted, so it is not lost and may open the next time.
 */
public final class SecretBox {

    // The control character keeps apart what someone might choose as a password.
    private static final String PREFIX = "\u0001box1:";
    private static final String KEYSTORE = "AndroidKeyStore";
    private static final String KEY_ALIAS = "account-secrets";
    private static final String CIPHER = "AES/GCM/NoPadding";
    private static final int TAG_BITS = 128;
    private static final int OPEN_ATTEMPTS = 3;
    private static final int CACHE_SIZE = 8;

    // Accounts are written often, and the keystore is slow.
    private static final Map<String, String> SEALED = new ConcurrentHashMap<>();
    // After a failure the keystore is left alone for a while, then tried again.
    private static final long RETRY_MILLIS = 60_000;
    private static long retryAt;

    private SecretBox() {}

    public static boolean isSealed(final String stored) {
        return stored != null && stored.startsWith(PREFIX);
    }

    /** What to store for a secret. */
    public static synchronized String seal(final String secret) {
        if (secret == null || secret.isEmpty() || isSealed(secret)) {
            return secret;
        }
        final String known = SEALED.get(secret);
        if (known != null) {
            return known;
        }
        if (retryAt != 0 && SystemClock.elapsedRealtime() < retryAt) {
            return secret;
        }
        try {
            final Cipher cipher = Cipher.getInstance(CIPHER);
            cipher.init(Cipher.ENCRYPT_MODE, key(true));
            final byte[] encrypted = cipher.doFinal(secret.getBytes(StandardCharsets.UTF_8));
            final String sealed = PREFIX + encode(cipher.getIV()) + ":" + encode(encrypted);
            if (secret.equals(decrypt(sealed))) {
                remember(secret, sealed);
                return sealed;
            }
        } catch (final GeneralSecurityException | IOException | RuntimeException e) {
            Log.w(Config.LOGTAG, "keystore could not encrypt: " + e.getClass().getSimpleName());
        }
        retryAt = SystemClock.elapsedRealtime() + RETRY_MILLIS;
        return secret;
    }

    /** The secret in what was stored. */
    public static synchronized String open(final String stored) {
        if (!isSealed(stored)) {
            return stored;
        }
        for (int attempt = 0; attempt < OPEN_ATTEMPTS; ++attempt) {
            try {
                final String secret = decrypt(stored);
                remember(secret, stored);
                return secret;
            } catch (final GeneralSecurityException | IOException | RuntimeException e) {
                Log.w(Config.LOGTAG, "keystore could not decrypt: " + e.getClass().getSimpleName());
            }
        }
        return stored;
    }

    private static void remember(final String secret, final String sealed) {
        if (SEALED.size() >= CACHE_SIZE) {
            SEALED.clear();
        }
        SEALED.put(secret, sealed);
    }

    private static String decrypt(final String sealed)
            throws GeneralSecurityException, IOException {
        final String[] parts = sealed.substring(PREFIX.length()).split(":", 2);
        if (parts.length != 2) {
            throw new GeneralSecurityException("incomplete");
        }
        final Cipher cipher = Cipher.getInstance(CIPHER);
        cipher.init(
                Cipher.DECRYPT_MODE,
                key(false),
                new GCMParameterSpec(TAG_BITS, Base64.decode(parts[0], Base64.NO_WRAP)));
        return new String(
                cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), StandardCharsets.UTF_8);
    }

    private static Key key(final boolean create) throws GeneralSecurityException, IOException {
        final KeyStore store = KeyStore.getInstance(KEYSTORE);
        store.load(null);
        // Never made anew over one that only fails to load, which would lose what it encrypted.
        if (create && !store.containsAlias(KEY_ALIAS)) {
            final KeyGenerator generator =
                    KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE);
            generator.init(
                    new KeyGenParameterSpec.Builder(
                                    KEY_ALIAS,
                                    KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                            .setKeySize(256)
                            .build());
            return generator.generateKey();
        }
        final Key key = store.getKey(KEY_ALIAS, null);
        if (key == null) {
            throw new KeyStoreException("no key");
        }
        return key;
    }

    private static String encode(final byte[] bytes) {
        return Base64.encodeToString(bytes, Base64.NO_WRAP);
    }
}
