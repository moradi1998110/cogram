package app.phogram.dbbench;

import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyInfo;
import android.security.keystore.KeyProperties;

import java.security.KeyStore;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;

/** Wraps a database key as the app would: does the phone's Keystore work, where does it keep its key, how long does it take. */
final class KeyStoreCheck {

    private static final String STORE = "AndroidKeyStore";
    private static final String ALIAS = "dbbench";
    private static final String CIPHER = "AES/GCM/NoPadding";

    final String level;
    final Timing unwrap;

    private KeyStoreCheck(String level, Timing unwrap) {
        this.level = level;
        this.unwrap = unwrap;
    }

    static KeyStoreCheck run(byte[] secret) throws Exception {
        KeyStore store = KeyStore.getInstance(STORE);
        store.load(null);
        try {
            KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE);
            generator.init(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build());
            SecretKey key = generator.generateKey();
            Cipher seal = Cipher.getInstance(CIPHER);
            seal.init(Cipher.ENCRYPT_MODE, key);
            byte[] sealed = seal.doFinal(secret);
            byte[] iv = seal.getIV();
            Timing unwrap = Timing.of(11, i -> {
                Cipher open = Cipher.getInstance(CIPHER);
                open.init(Cipher.DECRYPT_MODE, store.getKey(ALIAS, null), new GCMParameterSpec(128, iv));
                if (!Arrays.equals(secret, open.doFinal(sealed))) {
                    throw new IllegalStateException("another secret came back");
                }
            });
            return new KeyStoreCheck(level(key), unwrap);
        } finally {
            store.deleteEntry(ALIAS);
        }
    }

    private static String level(SecretKey key) throws Exception {
        KeyInfo info = (KeyInfo) SecretKeyFactory.getInstance(key.getAlgorithm(), STORE).getKeySpec(key, KeyInfo.class);
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return info.isInsideSecureHardware() ? "hardware" : "software";
        }
        return switch (info.getSecurityLevel()) {
            case KeyProperties.SECURITY_LEVEL_STRONGBOX -> "strongbox";
            case KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT, KeyProperties.SECURITY_LEVEL_UNKNOWN_SECURE -> "hardware";
            case KeyProperties.SECURITY_LEVEL_SOFTWARE -> "software";
            default -> "unknown";
        };
    }
}
