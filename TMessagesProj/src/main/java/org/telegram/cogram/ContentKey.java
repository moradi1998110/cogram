package org.telegram.cogram;

import android.content.Context;
import android.os.SystemClock;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.AtomicFile;
import android.util.Log;

import org.bouncycastle.crypto.AsymmetricCipherKeyPair;
import org.bouncycastle.crypto.InvalidCipherTextException;
import org.bouncycastle.crypto.hpke.HPKE;
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.UnrecoverableKeyException;
import java.util.Arrays;
import java.security.KeyFactory;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.cert.Certificate;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.X509EncodedKeySpec;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import javax.crypto.spec.SecretKeySpec;

/**
 * The key of what people write and receive, kept apart from {@link DataKey}, which the connection needs at every moment.
 * It is 32 random bytes that never change, in two copies, each wrapped by a key of Android's keystore that never leaves
 * it, and, once the app lock has a passcode, also by a key made of the passcode with Argon2id. So with a passcode
 * neither the keystore alone nor the files alone (a copy) open it, and on Android 9 and later the keystore keys of
 * those copies work only while the phone is unlocked. What is left: someone who has the phone unlocked and rooted can
 * use the keystore and then try passcodes away from the phone, as fast as Argon2id allows; a four-digit PIN falls in
 * minutes that way, a long password does not. Setting, changing or removing the
 * passcode wraps the same key anew and deletes the keystore's old keys; what was encrypted with it is never touched.
 *
 * <p>With it comes a pair of X25519 keys: the public one is kept plain, so that what arrives while the key is shut can
 * still be sealed to it with HPKE (RFC 9180), and read only once the key opens again. The private one is encrypted
 * with the key.
 */
public final class ContentKey implements LockMachine.Key {

    static final int COPIES = 2;

    private static final String TAG = "ContentKey";
    private static final String KEYSTORE = "AndroidKeyStore";
    private static final String CIPHER = "AES/GCM/NoPadding";
    private static final byte FORMAT = 1;
    private static final byte MODE_KEYSTORE = 0;
    private static final byte MODE_PASSCODE = 1;
    private static final int KEY_BYTES = 32;
    private static final int IV_BYTES = 12;
    private static final int TAG_BYTES = 16;
    private static final int SALT_BYTES = PasscodeHash.SALT_LENGTH;
    /** Format, mode, which of two keystore keys wraps the copy, and the passcode's salt (zeros without one). */
    private static final int HEADER_BYTES = 3 + SALT_BYTES;
    private static final int INNER_PASSCODE_BYTES = IV_BYTES + KEY_BYTES + TAG_BYTES;
    private static final int PAIR_BYTES = 1 + KEY_BYTES + IV_BYTES + KEY_BYTES + TAG_BYTES;
    private static final int SEALED_HEADER_BYTES = 1 + KEY_BYTES;
    private static final byte[] SEAL_INFO = "phogram-content-seal-1".getBytes(StandardCharsets.UTF_8);
    private static final String PRIVATE_PURPOSE = "content-private-key";
    private static final int ATTEMPTS = 3;
    private static final int PAUSE_MILLIS = 50;

    private static ContentKey instance;
    /** Told, in the order they were added, on a thread of their own each time the passcode opens or wraps the key. */
    private static final java.util.List<Runnable> openListeners = new java.util.concurrent.CopyOnWriteArrayList<>();
    private static final java.util.concurrent.Executor NOTIFIER = java.util.concurrent.Executors.newSingleThreadExecutor();

    private final File directory;
    private final String name;
    /** The key while open; null while shut. */
    // Read without the lock, so that asking whether it is open never waits for an unlock's Argon2id.
    private volatile byte[] key;
    /** How many times the key was opened since the app started: a lock asked before the last one is let go. */
    private long opens;
    /** The pair's public half as last read; dropped as the pair is written or deleted. */
    private volatile byte[] publicKey;
    private AsymmetricCipherKeyPair pair;
    /** Whether a copy needs the passcode, read once from the files and then kept as they change. */
    private volatile Boolean bound;

    /** @param name begins the names of the files and of the keystore's keys */
    ContentKey(File directory, String name) {
        this.directory = directory;
        this.name = name;
    }

    public static synchronized ContentKey of(Context context) {
        if (instance == null) {
            instance = new ContentKey(context.getNoBackupFilesDir(), "content-key");
        }
        return instance;
    }

    /** Whether there is a key, open or not. */
    public synchronized boolean exists() {
        for (int copy = 0; copy < COPIES; copy++) {
            if (file(copy).exists()) {
                return true;
            }
        }
        return false;
    }

    /** Whether a copy is wrapped by a passcode: then the passcode, and nothing else, opens the key. */
    @Override
    public boolean needsPasscode() {
        Boolean known = bound;
        if (known != null) {
            return known;
        }
        synchronized (this) {
            return readBound();
        }
    }

    @Override
    public boolean isOpen() {
        return key != null;
    }

    /** Whether what the key keeps cannot be read now: a passcode wraps it and it was not entered since the app started. */
    public boolean isShut() {
        return needsPasscode() && !isOpen();
    }

    /** Called on a thread of its own each time the passcode opens or wraps the key, after those added before it. */
    public static void addOpenListener(Runnable listener) {
        openListeners.add(listener);
    }

    private boolean readBound() {
        boolean result = false;
        for (int copy = 0; copy < COPIES; copy++) {
            byte[] stored = read(copy);
            if (stored != null && stored[1] == MODE_PASSCODE) {
                result = true;
            }
        }
        bound = result;
        return result;
    }

    /**
     * Opens the key with the passcode, and answers whether the passcode is the one it is wrapped by. Only a copy wrapped
     * by a passcode counts, so a copy without one never makes a wrong passcode right. Takes a moment (Argon2id).
     */
    public synchronized boolean unlock(String passcode) {
        byte[][] stored = readAll();
        byte[] derivedFor = null;
        byte[] derived = null;
        byte[] found = null;
        boolean whole = true;
        try {
            for (int copy = 0; copy < COPIES; copy++) {
                if (stored[copy] == null || stored[copy][1] != MODE_PASSCODE) {
                    whole = false;
                    continue;
                }
                byte[] salt = Arrays.copyOfRange(stored[copy], 3, HEADER_BYTES);
                if (derived == null || !Arrays.equals(salt, derivedFor)) {
                    wipe(derived);
                    derived = PasscodeHash.derive(passcode, salt);
                    derivedFor = salt;
                }
                byte[] opened = open(copy, stored[copy], derived);
                if (opened == null) {
                    whole = false;
                } else if (found == null) {
                    found = opened;
                } else {
                    whole &= MessageDigest.isEqual(found, opened);
                    wipe(opened);
                }
            }
        } catch (RuntimeException | OutOfMemoryError e) {
            Log.e(TAG, "not unlocked: " + e.getClass().getSimpleName());
            wipe(found);
            return false;
        } finally {
            wipe(derived);
        }
        if (found == null || !take(found)) {
            return false;
        }
        // A copy left behind by a change that stopped halfway is wrapped again, as the passcode just entered says.
        if (!whole && !wrapAll(passcode)) {
            Log.w(TAG, "the copies were not wrapped again");
        }
        notifyOpened();
        return true;
    }

    // A further copy of the key, which only a strong fingerprint opens: wrapped to an RSA key of the keystore whose
    // private half works once per fingerprint, and stops working for good when a fingerprint is added or removed.
    // Wrapping needs only the public half, so it is made without asking for a fingerprint.
    private static final String BIOMETRIC_CIPHER = "RSA/ECB/OAEPWithSHA-256AndMGF1Padding";
    // SHA-1 for MGF1 is what keystores of every Android version take; the OAEP digest is SHA-256.
    private static final OAEPParameterSpec BIOMETRIC_OAEP = new OAEPParameterSpec("SHA-256", "MGF1",
            MGF1ParameterSpec.SHA1, PSource.PSpecified.DEFAULT);

    File biometricFile() {
        return new File(directory, name + "-biometric");
    }

    String biometricAlias() {
        return name + "-biometric";
    }

    /** Whether a fingerprint can open the key. */
    public boolean hasBiometric() {
        return biometricFile().exists();
    }

    /** Lets a fingerprint open the key from now; the key must be open. Takes a moment the first time. */
    public synchronized boolean enableBiometric() {
        if (key == null) {
            return false;
        }
        if (hasBiometric()) {
            return true;
        }
        try {
            KeyStore store = KeyStore.getInstance(KEYSTORE);
            store.load(null);
            store.deleteEntry(biometricAlias());
            KeyGenParameterSpec.Builder spec = new KeyGenParameterSpec.Builder(biometricAlias(), KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(2048)
                    .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA1)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_RSA_OAEP)
                    .setUserAuthenticationRequired(true)
                    .setInvalidatedByBiometricEnrollment(true);
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                spec.setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG);
            } else {
                spec.setUserAuthenticationValidityDurationSeconds(-1);
            }
            KeyPairGenerator generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, KEYSTORE);
            generator.initialize(spec.build());
            generator.generateKeyPair();
            Certificate certificate = store.getCertificate(biometricAlias());
            // The public half outside the keystore, which would ask for a fingerprint even to encrypt.
            PublicKey publicKey = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(certificate.getPublicKey().getEncoded()));
            Cipher cipher = Cipher.getInstance(BIOMETRIC_CIPHER);
            cipher.init(Cipher.ENCRYPT_MODE, publicKey, BIOMETRIC_OAEP);
            byte[] wrapped = cipher.doFinal(key);
            byte[] content = new byte[1 + wrapped.length];
            content[0] = FORMAT;
            System.arraycopy(wrapped, 0, content, 1, wrapped.length);
            write(biometricFile(), content);
            return true;
        } catch (GeneralSecurityException | IOException | RuntimeException e) {
            Log.e(TAG, "no fingerprint copy: " + e.getClass().getSimpleName());
            disableBiometric();
            return false;
        }
    }

    /** Only the passcode opens the key from now. */
    public synchronized void disableBiometric() {
        delete(biometricFile());
        deleteAlias(biometricAlias());
    }

    /**
     * The cipher a fingerprint prompt unlocks, to give to {@link #unlockWithBiometric}; null where no fingerprint can
     * open the key, as after a fingerprint was added or removed, which takes its copy away.
     */
    public synchronized Cipher biometricCipher() {
        if (!hasBiometric()) {
            return null;
        }
        try {
            KeyStore store = KeyStore.getInstance(KEYSTORE);
            store.load(null);
            Key privateKey = store.getKey(biometricAlias(), null);
            if (!(privateKey instanceof PrivateKey)) {
                disableBiometric();
                return null;
            }
            Cipher cipher = Cipher.getInstance(BIOMETRIC_CIPHER);
            cipher.init(Cipher.DECRYPT_MODE, privateKey, BIOMETRIC_OAEP);
            return cipher;
        } catch (android.security.keystore.KeyPermanentlyInvalidatedException e) {
            Log.w(TAG, "fingerprints changed: only the passcode opens the key now");
            disableBiometric();
            return null;
        } catch (GeneralSecurityException | IOException | RuntimeException e) {
            Log.e(TAG, "no fingerprint cipher: " + e.getClass().getSimpleName());
            return null;
        }
    }

    /** Opens the key with the cipher a fingerprint just unlocked. */
    public synchronized boolean unlockWithBiometric(Cipher cipher) {
        if (cipher == null || !hasBiometric()) {
            return false;
        }
        byte[] opened = null;
        try {
            byte[] stored = new AtomicFile(biometricFile()).readFully();
            if (stored.length < 2 || stored[0] != FORMAT) {
                return false;
            }
            opened = cipher.doFinal(stored, 1, stored.length - 1);
            if (opened.length != KEY_BYTES || !take(opened)) {
                return false;
            }
            opened = null;
        } catch (GeneralSecurityException | IOException | RuntimeException e) {
            Log.e(TAG, "not opened by the fingerprint: " + e.getClass().getSimpleName());
            return false;
        } finally {
            wipe(opened);
        }
        notifyOpened();
        return true;
    }

    /** Whether the passcode opens the key, without opening it or telling anyone. Takes a moment. */
    public synchronized boolean verify(String passcode) {
        byte[][] stored = readAll();
        for (int copy = 0; copy < COPIES; copy++) {
            if (stored[copy] == null || stored[copy][1] != MODE_PASSCODE) {
                continue;
            }
            byte[] derived = null;
            byte[] opened = null;
            try {
                derived = PasscodeHash.derive(passcode, Arrays.copyOfRange(stored[copy], 3, HEADER_BYTES));
                opened = open(copy, stored[copy], derived);
                if (opened != null) {
                    return true;
                }
                // A damaged copy says nothing; the other one may.
            } catch (RuntimeException | OutOfMemoryError e) {
                Log.e(TAG, "not verified: " + e.getClass().getSimpleName());
                return false;
            } finally {
                wipe(derived);
                wipe(opened);
            }
        }
        return false;
    }

    /** Opens a key that no passcode wraps; false where there is none, or the keystore does not open it. */
    public synchronized boolean openWithoutPasscode() {
        if (key != null) {
            return true;
        }
        if (needsPasscode()) {
            return false;
        }
        for (int copy = 0; copy < COPIES; copy++) {
            byte[] stored = read(copy);
            byte[] found = stored == null ? null : open(copy, stored, null);
            if (found != null) {
                return take(found);
            }
        }
        return false;
    }

    /**
     * Wraps the key with the passcode, making the key and its pair first where there is none. A key wrapped by an
     * earlier passcode must be open. Answers whether every copy is now wrapped by this passcode.
     */
    public synchronized boolean bind(String passcode) {
        if (passcode == null || passcode.isEmpty() || !ready()) {
            return false;
        }
        if (!wrapAll(passcode)) {
            return false;
        }
        notifyOpened();
        return true;
    }

    /** Wraps the key by the keystore alone, as the passcode is removed. The key must be open. */
    public synchronized boolean unbind() {
        if (key == null && !openWithoutPasscode()) {
            return false;
        }
        if (!wrapAll(null)) {
            return false;
        }
        // Without a passcode the key opens by itself; a fingerprint copy would only be one more to keep.
        disableBiometric();
        return true;
    }

    /** How many times the key was opened; give it to {@link #lockUnlessOpenedSince}. */
    @Override
    public synchronized long opens() {
        return opens;
    }

    /**
     * Forgets the key, unless it was opened again after {@code since} was read from {@link #opens}: a passcode or a
     * fingerprint that came while the app was locking wins over that lock.
     */
    @Override
    public synchronized boolean lockUnlessOpenedSince(long since) {
        if (opens != since) {
            return false;
        }
        lock();
        return true;
    }

    /** Forgets the key from memory; it opens again with {@link #unlock} or {@link #openWithoutPasscode}. */
    public synchronized void lock() {
        wipe(key);
        key = null;
        pair = null;
    }

    /** Deletes the key for good, with the keystore's keys: only for when nothing it encrypted is left. */
    public synchronized void reset() {
        lock();
        disableBiometric();
        for (int copy = 0; copy < COPIES; copy++) {
            delete(file(copy));
            for (int slot = 0; slot < 2; slot++) {
                deleteAlias(alias(copy, slot));
            }
        }
        delete(pairFile());
        delete(pairTagFile());
        deleteAlias(pairTagAlias());
        publicKey = null;
        bound = false;
    }

    /** A key of its own for each purpose, made from the open key; null while it is shut. */
    synchronized byte[] derive(String purpose) {
        return key == null ? null : derive(key, purpose);
    }

    /**
     * Seals the bytes so that only the open key reads them, even while it is shut. The context is not hidden but must be
     * the same to open them, so that sealed bytes cannot be moved to another place. Null where there is no key.
     */
    public byte[] seal(byte[] plain, byte[] context) {
        byte[] publicKey = readPublicKey();
        if (publicKey == null) {
            return null;
        }
        try {
            HPKE hpke = suite();
            byte[][] sealed = hpke.seal(hpke.deserializePublicKey(publicKey), SEAL_INFO, context, plain, null, null, null);
            byte[] encapsulation = sealed[1];
            if (encapsulation.length != KEY_BYTES) {
                throw new IllegalStateException("unexpected encapsulation");
            }
            byte[] out = new byte[SEALED_HEADER_BYTES + sealed[0].length];
            out[0] = FORMAT;
            System.arraycopy(encapsulation, 0, out, 1, KEY_BYTES);
            System.arraycopy(sealed[0], 0, out, SEALED_HEADER_BYTES, sealed[0].length);
            return out;
        } catch (InvalidCipherTextException | RuntimeException e) {
            Log.e(TAG, "not sealed: " + e.getClass().getSimpleName());
            return null;
        }
    }

    /** Opens what {@link #seal} sealed with the same context. Fails while the key is shut, or for changed bytes. */
    public byte[] openSealed(byte[] sealed, byte[] context) throws GeneralSecurityException {
        AsymmetricCipherKeyPair opened;
        synchronized (this) {
            opened = pair;
        }
        if (opened == null) {
            throw new GeneralSecurityException("the key is shut");
        }
        if (sealed == null || sealed.length < SEALED_HEADER_BYTES + TAG_BYTES || sealed[0] != FORMAT) {
            throw new GeneralSecurityException("not sealed bytes");
        }
        try {
            return suite().open(Arrays.copyOfRange(sealed, 1, SEALED_HEADER_BYTES), opened, SEAL_INFO, context,
                    Arrays.copyOfRange(sealed, SEALED_HEADER_BYTES, sealed.length), null, null, null);
        } catch (InvalidCipherTextException | RuntimeException e) {
            throw new GeneralSecurityException("not opened", e);
        }
    }

    /** For the report people send when something is wrong; changes nothing and tells no secret. */
    synchronized String describe() {
        StringBuilder text = new StringBuilder(key != null ? "open" : "shut");
        for (int copy = 0; copy < COPIES; copy++) {
            byte[] stored = read(copy);
            text.append(", copy ").append(copy + 1).append(' ').append(stored == null
                    ? (file(copy).exists() ? "damaged" : "missing")
                    : stored[1] == MODE_PASSCODE ? "with passcode" : "keystore only");
        }
        return text.append(pairFile().exists() ? ", pair" : ", no pair").toString();
    }

    File file(int copy) {
        return new File(directory, name + "-" + copy);
    }

    File pairFile() {
        return new File(directory, name + "-pair");
    }

    // The public key is kept plain, as it seals while the key is shut; an HMAC of it by a keystore key of its own,
    // which needs no unlocked phone, tells while shut that it is the key's own. A public key put in its place by
    // whoever can write the app's files would otherwise receive what comes while the app is locked.
    File pairTagFile() {
        return new File(directory, name + "-pair-tag");
    }

    String pairTagAlias() {
        return name + "-pair-tag";
    }

    /** A new keystore key to wrap a copy with; see seal. */
    private static javax.crypto.SecretKey wrappingKey(String alias, boolean unlockedDevice) throws GeneralSecurityException {
        KeyGenParameterSpec.Builder spec = new KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(KEY_BYTES * 8);
        if (unlockedDevice && android.os.Build.VERSION.SDK_INT >= 28) {
            spec.setUnlockedDeviceRequired(true);
        }
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE);
        generator.init(spec.build());
        return generator.generateKey();
    }

    String alias(int copy, int slot) {
        return name + "-" + copy + "-" + slot;
    }

    /** Opens the key where it is wrapped by the keystore alone, or makes it where there is none. */
    private boolean ready() {
        if (key != null) {
            return true;
        }
        if (exists()) {
            return openWithoutPasscode();
        }
        byte[] fresh = new byte[KEY_BYTES];
        new SecureRandom().nextBytes(fresh);
        try {
            HPKE hpke = suite();
            AsymmetricCipherKeyPair made = hpke.generatePrivateKey();
            writePair(fresh, hpke.serializePrivateKey(made.getPrivate()), hpke.serializePublicKey(made.getPublic()));
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            Log.e(TAG, "no pair was made: " + e.getClass().getSimpleName());
            wipe(fresh);
            return false;
        }
        return take(fresh);
    }

    /** Keeps the key once its pair opens with it; a pair that does not is a key that cannot be used. */
    private boolean take(byte[] opened) {
        AsymmetricCipherKeyPair loaded = loadPair(opened);
        if (loaded == null) {
            wipe(opened);
            return false;
        }
        if (key != null && key != opened) {
            wipe(key);
        }
        key = opened;
        pair = loaded;
        opens++;
        return true;
    }

    /** Tells, after the passcode opened or wrapped the key, that what it keeps can be read and encrypted now. */
    private static void notifyOpened() {
        for (Runnable listener : openListeners) {
            NOTIFIER.execute(listener);
        }
    }

    /**
     * Writes every copy wrapped as asked, each under a new keystore key, checks it opens, and only then deletes the old
     * keystore keys: should it stop on the way, each copy still opens as before or as asked.
     */
    private boolean wrapAll(String passcode) {
        if (key == null) {
            return false;
        }
        byte[] salt = new byte[SALT_BYTES];
        byte[] derived = null;
        int[] oldSlots = new int[COPIES];
        try {
            if (passcode != null) {
                new SecureRandom().nextBytes(salt);
                derived = PasscodeHash.derive(passcode, salt);
            }
            for (int copy = 0; copy < COPIES; copy++) {
                byte[] stored = read(copy);
                oldSlots[copy] = stored == null ? -1 : stored[2];
                int slot = oldSlots[copy] == 0 ? 1 : 0;
                if (!seal(copy, slot, salt, derived)) {
                    if (derived != null && copy > 0) {
                        dropKeystoreOnlyCopies(copy, oldSlots);
                    }
                    return false;
                }
            }
        } catch (RuntimeException | OutOfMemoryError e) {
            Log.e(TAG, "not wrapped: " + e.getClass().getSimpleName());
            return false;
        } finally {
            wipe(derived);
        }
        for (int copy = 0; copy < COPIES; copy++) {
            if (oldSlots[copy] >= 0) {
                deleteAlias(alias(copy, oldSlots[copy]));
            }
        }
        readBound();
        return true;
    }

    /**
     * A passcode was being set and a copy from {@code from} on was not wrapped by it, though one before was. Such a copy
     * would open the key without the new passcode: with the keystore alone on a rooted phone, or with the passcode it
     * replaces, whose unlock would even wrap everything back to it. It goes, with its keystore keys, and the copies
     * wrapped by the new passcode keep the key; the next unlock makes the missing copy again. The old keystore keys of
     * the copies already wrapped go too.
     */
    private void dropKeystoreOnlyCopies(int from, int[] oldSlots) {
        for (int copy = 0; copy < COPIES; copy++) {
            if (copy < from) {
                if (oldSlots[copy] >= 0) {
                    deleteAlias(alias(copy, oldSlots[copy]));
                }
                continue;
            }
            // Whatever wraps it: the keystore alone, an earlier passcode, or a new copy that did not open again.
            delete(file(copy));
            for (int slot = 0; slot < 2; slot++) {
                deleteAlias(alias(copy, slot));
            }
        }
        bound = null;
        Log.w(TAG, "copies not wrapped by the new passcode were deleted; they are made again at the next unlock");
    }

    /**
     * Writes a copy under a new keystore key in the slot, and says whether it opens again to the same key. A copy the
     * passcode wraps too is opened only as the passcode is typed, so its keystore key works only while the phone is
     * unlocked (Android 9 and later): a phone taken while locked does not peel even the outer layer off, rooted or
     * not, and gives no way to test passcodes. Where the phone does not make or use such a key, as some do without a
     * screen lock, it is made as before. Copies the keystore alone wraps stay usable while the phone is locked, as
     * the engine needs them.
     */
    private boolean seal(int copy, int slot, byte[] salt, byte[] derived) {
        if (derived != null && android.os.Build.VERSION.SDK_INT >= 28) {
            if (seal(copy, slot, salt, derived, true)) {
                return true;
            }
            Log.w(TAG, "copy " + copy + " is not bound to an unlocked phone");
        }
        return seal(copy, slot, salt, derived, false);
    }

    private boolean seal(int copy, int slot, byte[] salt, byte[] derived, boolean unlockedDevice) {
        // The files change here; what they say is read again when next asked.
        bound = null;
        byte[] header = new byte[HEADER_BYTES];
        header[0] = FORMAT;
        header[1] = derived == null ? MODE_KEYSTORE : MODE_PASSCODE;
        header[2] = (byte) slot;
        System.arraycopy(salt, 0, header, 3, SALT_BYTES);
        byte[] inner = null;
        try {
            if (derived == null) {
                inner = key.clone();
            } else {
                Cipher cipher = Cipher.getInstance(CIPHER);
                byte[] iv = new byte[IV_BYTES];
                new SecureRandom().nextBytes(iv);
                cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(derived, "AES"), new GCMParameterSpec(TAG_BYTES * 8, iv));
                cipher.updateAAD(header);
                byte[] encrypted = cipher.doFinal(key);
                inner = new byte[INNER_PASSCODE_BYTES];
                System.arraycopy(iv, 0, inner, 0, IV_BYTES);
                System.arraycopy(encrypted, 0, inner, IV_BYTES, encrypted.length);
            }
            Cipher outer = Cipher.getInstance(CIPHER);
            outer.init(Cipher.ENCRYPT_MODE, wrappingKey(alias(copy, slot), unlockedDevice));
            outer.updateAAD(header);
            byte[] encrypted = outer.doFinal(inner);
            byte[] iv = outer.getIV();
            if (iv.length != IV_BYTES || encrypted.length != inner.length + TAG_BYTES) {
                throw new GeneralSecurityException("unexpected sizes");
            }
            byte[] stored = new byte[HEADER_BYTES + IV_BYTES + encrypted.length];
            System.arraycopy(header, 0, stored, 0, HEADER_BYTES);
            System.arraycopy(iv, 0, stored, HEADER_BYTES, IV_BYTES);
            System.arraycopy(encrypted, 0, stored, HEADER_BYTES + IV_BYTES, encrypted.length);
            write(file(copy), stored);
        } catch (GeneralSecurityException | IOException | RuntimeException e) {
            Log.w(TAG, "copy " + copy + " was not written: " + e.getClass().getSimpleName());
            return false;
        } finally {
            wipe(inner);
        }
        byte[] stored = read(copy);
        byte[] opened = stored == null ? null : open(copy, stored, derived);
        boolean same = opened != null && MessageDigest.isEqual(opened, key);
        wipe(opened);
        return same;
    }

    /** The key in the copy, or null when it does not open: wrong passcode, damage, or a keystore that fails a few times. */
    private byte[] open(int copy, byte[] stored, byte[] derived) {
        boolean withPasscode = stored[1] == MODE_PASSCODE;
        if (withPasscode != (derived != null)) {
            return null;
        }
        int innerBytes = withPasscode ? INNER_PASSCODE_BYTES : KEY_BYTES;
        if (stored.length != HEADER_BYTES + IV_BYTES + innerBytes + TAG_BYTES) {
            return null;
        }
        byte[] header = Arrays.copyOfRange(stored, 0, HEADER_BYTES);
        byte[] inner = null;
        for (int attempt = 1; attempt <= ATTEMPTS && inner == null; attempt++) {
            try {
                KeyStore store = KeyStore.getInstance(KEYSTORE);
                store.load(null);
                Key wrapper = store.getKey(alias(copy, stored[2]), null);
                if (wrapper == null) {
                    throw new UnrecoverableKeyException("no key in the keystore");
                }
                Cipher cipher = Cipher.getInstance(CIPHER);
                cipher.init(Cipher.DECRYPT_MODE, wrapper, new GCMParameterSpec(TAG_BYTES * 8, stored, HEADER_BYTES, IV_BYTES));
                cipher.updateAAD(header);
                inner = cipher.doFinal(stored, HEADER_BYTES + IV_BYTES, innerBytes + TAG_BYTES);
            } catch (javax.crypto.AEADBadTagException | UnrecoverableKeyException e) {
                // Changed bytes, or a keystore key that is gone: trying again changes nothing.
                Log.w(TAG, "copy " + copy + " does not open: " + e.getClass().getSimpleName());
                return null;
            } catch (GeneralSecurityException | IOException | RuntimeException e) {
                Log.w(TAG, "copy " + copy + " did not open: " + e.getClass().getSimpleName());
                // A busy keystore answers with errors for a moment, mostly while the phone starts.
                if (attempt < ATTEMPTS) {
                    SystemClock.sleep(PAUSE_MILLIS);
                }
            }
        }
        if (inner == null || !withPasscode) {
            return inner;
        }
        try {
            Cipher cipher = Cipher.getInstance(CIPHER);
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(derived, "AES"), new GCMParameterSpec(TAG_BYTES * 8, inner, 0, IV_BYTES));
            cipher.updateAAD(header);
            return cipher.doFinal(inner, IV_BYTES, KEY_BYTES + TAG_BYTES);
        } catch (GeneralSecurityException | RuntimeException e) {
            // The passcode is not this one.
            return null;
        } finally {
            wipe(inner);
        }
    }

    private void writePair(byte[] contentKey, byte[] privateKey, byte[] publicKey) throws IOException, GeneralSecurityException {
        if (privateKey.length != KEY_BYTES || publicKey.length != KEY_BYTES) {
            throw new GeneralSecurityException("unexpected key sizes");
        }
        byte[] subkey = derive(contentKey, PRIVATE_PURPOSE);
        try {
            byte[] stored = new byte[PAIR_BYTES];
            stored[0] = FORMAT;
            System.arraycopy(publicKey, 0, stored, 1, KEY_BYTES);
            byte[] iv = new byte[IV_BYTES];
            new SecureRandom().nextBytes(iv);
            Cipher cipher = Cipher.getInstance(CIPHER);
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(subkey, "AES"), new GCMParameterSpec(TAG_BYTES * 8, iv));
            cipher.updateAAD(stored, 0, 1 + KEY_BYTES);
            byte[] encrypted = cipher.doFinal(privateKey);
            System.arraycopy(iv, 0, stored, 1 + KEY_BYTES, IV_BYTES);
            System.arraycopy(encrypted, 0, stored, 1 + KEY_BYTES + IV_BYTES, encrypted.length);
            write(pairFile(), stored);
            // A new pair: its tag at once, so that it seals while shut from the start.
            this.publicKey = null;
            trustPublicKey(publicKey);
        } finally {
            wipe(subkey);
            wipe(privateKey);
        }
    }

    /** The pair, checked against the public key kept plain, so that a changed public key is noticed; null otherwise. */
    private AsymmetricCipherKeyPair loadPair(byte[] contentKey) {
        byte[] stored = readFile(pairFile(), PAIR_BYTES);
        if (stored == null) {
            return null;
        }
        byte[] subkey = derive(contentKey, PRIVATE_PURPOSE);
        byte[] privateKey = null;
        try {
            Cipher cipher = Cipher.getInstance(CIPHER);
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(subkey, "AES"), new GCMParameterSpec(TAG_BYTES * 8, stored, 1 + KEY_BYTES, IV_BYTES));
            cipher.updateAAD(stored, 0, 1 + KEY_BYTES);
            privateKey = cipher.doFinal(stored, 1 + KEY_BYTES + IV_BYTES, KEY_BYTES + TAG_BYTES);
            byte[] publicKey = Arrays.copyOfRange(stored, 1, 1 + KEY_BYTES);
            byte[] actual = new X25519PrivateKeyParameters(privateKey, 0).generatePublicKey().getEncoded();
            if (!MessageDigest.isEqual(actual, publicKey)) {
                Log.e(TAG, "the public key was changed");
                return null;
            }
            // Proven the pair's own just now: trusted for sealing, and its tag made where it is missing.
            trustPublicKey(publicKey);
            return suite().deserializePrivateKey(privateKey, publicKey);
        } catch (GeneralSecurityException | RuntimeException e) {
            Log.e(TAG, "the pair does not open: " + e.getClass().getSimpleName());
            return null;
        } finally {
            wipe(subkey);
            wipe(privateKey);
        }
    }

    /**
     * The public key to seal to, once it is known to be the key's own: proven by the pair as the key opened, or by its
     * tag. Public, so kept in memory: sealing every message as the app locks would otherwise read the file each time.
     * Null where it cannot be trusted: then nothing is sealed (ContentColumns keeps the value under the data key and
     * the lock's log says so).
     */
    private byte[] readPublicKey() {
        byte[] known = publicKey;
        if (known != null) {
            return known;
        }
        byte[] stored = readFile(pairFile(), PAIR_BYTES);
        if (stored == null) {
            return null;
        }
        byte[] candidate = Arrays.copyOfRange(stored, 1, 1 + KEY_BYTES);
        try {
            byte[] expected = pairTag(candidate, false);
            if (expected == null) {
                // A pair made before tags were: trusted as it was, until the next unlock proves it and makes its tag.
                publicKey = candidate;
                return candidate;
            }
            byte[] tag = readFile(pairTagFile(), expected.length);
            if (tag == null || !MessageDigest.isEqual(expected, tag)) {
                Log.e(TAG, "the public key is not the key's own: nothing is sealed to it");
                return null;
            }
        } catch (GeneralSecurityException | IOException | RuntimeException e) {
            Log.e(TAG, "the public key was not checked: " + e.getClass().getSimpleName());
            return null;
        }
        publicKey = candidate;
        return candidate;
    }

    /** A public key the pair just proved: kept for sealing, and its tag written if it is not the one kept. */
    private void trustPublicKey(byte[] proven) {
        byte[] copy = proven.clone();
        try {
            byte[] tag = pairTag(copy, true);
            byte[] kept = readFile(pairTagFile(), tag.length);
            if (kept == null || !MessageDigest.isEqual(tag, kept)) {
                write(pairTagFile(), tag);
            }
        } catch (GeneralSecurityException | IOException | RuntimeException e) {
            // Sealing goes on with the proven key in memory; the tag is made at a later unlock.
            Log.w(TAG, "the public key's tag was not written: " + e.getClass().getSimpleName());
        }
        publicKey = copy;
    }

    /** The public key's HMAC by the keystore key kept for it; null where that key was never made and is not to be. */
    private byte[] pairTag(byte[] publicKey, boolean make) throws GeneralSecurityException, IOException {
        KeyStore store = KeyStore.getInstance(KEYSTORE);
        store.load(null);
        String alias = pairTagAlias();
        if (!store.containsAlias(alias)) {
            if (!make) {
                return null;
            }
            KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, KEYSTORE);
            // No unlocked phone asked: what comes while the phone is locked is sealed too.
            generator.init(new KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN).build());
            generator.generateKey();
        }
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(store.getKey(alias, null));
        return mac.doFinal(publicKey);
    }

    private static HPKE suite() {
        return new HPKE(HPKE.mode_base, HPKE.kem_X25519_SHA256, HPKE.kdf_HKDF_SHA256, HPKE.aead_AES_GCM256);
    }

    private static byte[] derive(byte[] secret, String purpose) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return mac.doFinal(purpose.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private byte[][] readAll() {
        byte[][] stored = new byte[COPIES][];
        for (int copy = 0; copy < COPIES; copy++) {
            stored[copy] = read(copy);
        }
        return stored;
    }

    /** The copy when it is whole in this format, else null. */
    private byte[] read(int copy) {
        byte[] stored = readFile(file(copy), -1);
        if (stored == null || stored.length < HEADER_BYTES + IV_BYTES + KEY_BYTES + TAG_BYTES || stored[0] != FORMAT
                || (stored[1] != MODE_KEYSTORE && stored[1] != MODE_PASSCODE) || (stored[2] != 0 && stored[2] != 1)) {
            return null;
        }
        return stored;
    }

    private static byte[] readFile(File target, int length) {
        if (!target.exists()) {
            return null;
        }
        try {
            byte[] stored = new AtomicFile(target).readFully();
            return length < 0 || stored.length == length ? stored : null;
        } catch (IOException e) {
            Log.w(TAG, target.getName() + " was not read: " + e.getClass().getSimpleName());
            return null;
        }
    }

    private static void deleteAlias(String alias) {
        try {
            KeyStore store = KeyStore.getInstance(KEYSTORE);
            store.load(null);
            if (store.containsAlias(alias)) {
                store.deleteEntry(alias);
            }
        } catch (GeneralSecurityException | IOException | RuntimeException e) {
            Log.w(TAG, "a keystore key was not deleted: " + e.getClass().getSimpleName());
        }
    }

    private static void delete(File target) {
        new AtomicFile(target).delete();
    }

    private static void wipe(byte[] secret) {
        if (secret != null) {
            Arrays.fill(secret, (byte) 0);
        }
    }

    /** Whole or not at all, and on the disk when it returns. */
    private static void write(File target, byte[] content) throws IOException {
        AtomicFile file = new AtomicFile(target);
        FileOutputStream out = file.startWrite();
        try {
            out.write(content);
            file.finishWrite(out);
        } catch (IOException e) {
            file.failWrite(out);
            throw e;
        }
    }
}
