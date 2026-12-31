package org.telegram.cogram;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Random;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

public class VideoStartTest {

    private static final long SIZE = 1_000_000;

    /** Boxes one after another, each its type and length, with 16 bytes of room after the last. */
    private static byte[] boxes(Object... typesAndLengths) {
        ByteBuffer bytes = ByteBuffer.allocate(4096);
        int end = 0;
        for (int i = 0; i < typesAndLengths.length; i += 2) {
            int length = (Integer) typesAndLengths[i + 1];
            bytes.putInt(end, length);
            bytes.position(end + 4);
            bytes.put(((String) typesAndLengths[i]).getBytes(StandardCharsets.US_ASCII));
            end = Math.min(end + Math.max(length, 8), 4000);
        }
        return Arrays.copyOf(bytes.array(), end + 16);
    }

    @Test
    public void anIndexBeforeTheFramesIsFirst() {
        assertEquals(VideoStart.FIRST, VideoStart.afterFrames(boxes("ftyp", 32, "moov", 500), SIZE));
    }

    @Test
    public void tellsWhereTheFramesEnd() {
        assertEquals(900_040, VideoStart.afterFrames(boxes("ftyp", 32, "free", 8, "mdat", 900_000), SIZE));
    }

    @Test
    public void readsALongLength() {
        byte[] head = boxes("ftyp", 32, "mdat", 1);
        ByteBuffer.wrap(head).putLong(40, 900_000);
        assertEquals(900_032, VideoStart.afterFrames(head, SIZE));
    }

    @Test
    public void asksForMoreWhenTheStartIsCutShort() {
        assertEquals(VideoStart.MORE, VideoStart.afterFrames(new byte[0], SIZE));
        assertEquals(VideoStart.MORE, VideoStart.afterFrames(Arrays.copyOf(boxes("ftyp", 32), 32), SIZE));
    }

    @Test
    public void leavesWhatItDoesNotUnderstand() {
        assertEquals(VideoStart.UNKNOWN, VideoStart.afterFrames(new byte[64], SIZE));
        assertEquals(VideoStart.UNKNOWN, VideoStart.afterFrames(boxes("ftyp", 32, "mdat", 0), SIZE));
        assertEquals(VideoStart.UNKNOWN, VideoStart.afterFrames(boxes("ftyp", 32, "mdat", 2_000_000), SIZE));
        assertEquals(VideoStart.UNKNOWN, VideoStart.afterFrames(new byte[8], 8));
        byte[] huge = boxes("ftyp", 32, "free", 1);
        ByteBuffer.wrap(huge).putLong(40, Long.MAX_VALUE);
        assertEquals(VideoStart.UNKNOWN, VideoStart.afterFrames(huge, SIZE));
        ByteBuffer.wrap(huge).putLong(40, -5);
        assertEquals(VideoStart.UNKNOWN, VideoStart.afterFrames(huge, SIZE));
    }

    @Test
    public void readsWhereAPartBegins() {
        assertEquals(100, VideoStart.rangeStart("bytes 100-199/200"));
        assertEquals(-1, VideoStart.rangeStart(null));
        assertEquals(-1, VideoStart.rangeStart("bytes */200"));
        assertEquals(-1, VideoStart.rangeStart("bytes x-1/2"));
    }

    @Test
    public void decryptsTheEndOfAFileAlone() throws GeneralSecurityException {
        Random random = new Random(1);
        byte[] key = new byte[32];
        byte[] iv = new byte[12];
        byte[] plain = new byte[300_001];
        random.nextBytes(key);
        random.nextBytes(iv);
        random.nextBytes(plain);
        Cipher gcm = Cipher.getInstance("AES/GCM/NoPadding");
        gcm.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
        byte[] encrypted = gcm.doFinal(plain);
        int from = 128 * 1024;
        assertArrayEquals(Arrays.copyOfRange(plain, from, plain.length),
                VideoStart.decryptPart(key, iv, from, Arrays.copyOfRange(encrypted, from, plain.length)));
    }

    @Test(expected = GeneralSecurityException.class)
    public void refusesAPartThatBeginsInsideABlock() throws GeneralSecurityException {
        VideoStart.decryptPart(new byte[32], new byte[12], 8, new byte[16]);
    }
}
