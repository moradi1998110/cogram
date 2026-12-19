package org.telegram.cogram;

import java.security.GeneralSecurityException;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Wraps each media file's key with the content key: AES-GCM under a key of its own made from it while it is open, and
 * sealed to its public key (HPKE, once per file however large) while it is shut, to be wrapped anew once it opens. The
 * mode is part of what is authenticated, so a slot cannot be passed off as the other kind.
 */
final class MediaKeys implements MediaCrypt.Keys {

    private static final String PURPOSE = "media-file-key-1";
    private static final int IV = 12;
    private static final int TAG = 16;

    private final ContentKey key;

    MediaKeys(ContentKey key) {
        this.key = key;
    }

    @Override
    public byte[] wrap(byte[] fileKey, byte[] context) {
        byte[] subkey = key.derive(PURPOSE);
        if (subkey == null) {
            // Shut: sealed, or nothing where the public key cannot be trusted (MediaCrypt then writes nothing).
            byte[] sealed = key.seal(fileKey, withMode(context, MediaCrypt.MODE_SEALED));
            return sealed == null ? null : prepend(MediaCrypt.MODE_SEALED, sealed);
        }
        try {
            byte[] iv = MediaCrypt.randomBytes(IV);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(subkey, "AES"), new GCMParameterSpec(TAG * 8, iv));
            cipher.updateAAD(withMode(context, MediaCrypt.MODE_SYMMETRIC));
            byte[] encrypted = cipher.doFinal(fileKey);
            byte[] out = new byte[1 + IV + encrypted.length];
            out[0] = MediaCrypt.MODE_SYMMETRIC;
            System.arraycopy(iv, 0, out, 1, IV);
            System.arraycopy(encrypted, 0, out, 1 + IV, encrypted.length);
            return out;
        } catch (GeneralSecurityException e) {
            return null;
        } finally {
            MediaCrypt.wipe(subkey);
        }
    }

    @Override
    public byte[] unwrap(byte mode, byte[] wrapped, byte[] context) throws GeneralSecurityException {
        if (mode == MediaCrypt.MODE_SEALED) {
            return key.openSealed(wrapped, withMode(context, mode));
        }
        if (mode != MediaCrypt.MODE_SYMMETRIC || wrapped.length != IV + MediaCrypt.KEY + TAG) {
            throw new GeneralSecurityException("not a key of ours");
        }
        byte[] subkey = key.derive(PURPOSE);
        if (subkey == null) {
            throw new GeneralSecurityException("the key is shut");
        }
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(subkey, "AES"), new GCMParameterSpec(TAG * 8, wrapped, 0, IV));
            cipher.updateAAD(withMode(context, mode));
            return cipher.doFinal(wrapped, IV, wrapped.length - IV);
        } finally {
            MediaCrypt.wipe(subkey);
        }
    }

    private static byte[] withMode(byte[] context, byte mode) {
        byte[] out = Arrays.copyOf(context, context.length + 1);
        out[context.length] = mode;
        return out;
    }

    private static byte[] prepend(byte first, byte[] rest) {
        byte[] out = new byte[rest.length + 1];
        out[0] = first;
        System.arraycopy(rest, 0, out, 1, rest.length);
        return out;
    }
}
