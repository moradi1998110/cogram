package org.telegram.cogram;

import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * What lets a video play before the whole of it is here. Players read its index (the MP4 "moov" box) first; a video
 * that keeps it after its frames has its end fetched apart, which these find and decrypt.
 */
final class VideoStart {

    /** The index comes before the frames: the video plays from its start. */
    static final long FIRST = -1;
    /** More of the video's start is needed to tell. */
    static final long MORE = -2;
    /** Not a video this understands. */
    static final long UNKNOWN = -3;

    static final int IV_BYTES = 12;
    private static final int BLOCK = 16;
    private static final int MOOV = 0x6d6f6f76;
    private static final int MDAT = 0x6d646174;

    private VideoStart() {
    }

    /** Where what follows the frames begins in a video of this size, from its first bytes, or one of the answers above. */
    static long afterFrames(byte[] head, long size) {
        ByteBuffer bytes = ByteBuffer.wrap(head);
        for (long at = 0; ; ) {
            if (at + 16 > head.length) {
                return at + 16 > size ? UNKNOWN : MORE;
            }
            long length = bytes.getInt((int) at) & 0xffffffffL;
            int type = bytes.getInt((int) at + 4);
            int header = 8;
            if (length == 1) {
                length = bytes.getLong((int) at + 8);
                header = 16;
            }
            if (type == MOOV) {
                return FIRST;
            }
            // A length of 0 says the box goes on to the end, so nothing follows it.
            if (length < header || length >= size - at) {
                return UNKNOWN;
            }
            at += length;
            if (type == MDAT) {
                return at;
            }
        }
    }

    /** Where the part a server answered with begins ("bytes 100-199/200"), or -1 when it does not say. */
    static long rangeStart(String contentRange) {
        if (contentRange == null || !contentRange.startsWith("bytes ")) {
            return -1;
        }
        int dash = contentRange.indexOf('-');
        try {
            return dash < 0 ? -1 : Long.parseLong(contentRange.substring("bytes ".length(), dash).trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /**
     * Decrypts part of a file encrypted with AES-GCM and a 12 byte nonce, from a multiple of 16 bytes on. It is not
     * checked: only the whole file can be.
     */
    static byte[] decryptPart(byte[] key, byte[] iv, long from, byte[] bytes) throws GeneralSecurityException {
        if (iv.length != IV_BYTES || from % BLOCK != 0) {
            throw new GeneralSecurityException("not a part that decrypts");
        }
        // GCM encrypts in counter mode, its first block with the counter at 2.
        byte[] counter = ByteBuffer.wrap(Arrays.copyOf(iv, BLOCK)).putInt(IV_BYTES, (int) (from / BLOCK + 2)).array();
        Cipher cipher = Cipher.getInstance("AES/CTR/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(counter));
        return cipher.doFinal(bytes);
    }
}
