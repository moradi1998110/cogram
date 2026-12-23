package org.telegram.cogram;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class PasscodeHashTest {

    /** Bytes 0 to 15. */
    private static final byte[] SALT = salt(0);
    // Made with OpenSSL, not with this code: Argon2id, version 19, 19456 KiB, 2 passes, 1 lane, 32 bytes, that salt.
    private static final String DIGITS = "argon2id-1$fd2f78617f352bccb028644658898796b04bbedaa07d06ee028bbf0fef35f068";
    private static final String ARABIC = "argon2id-1$27ec6a3f92e79bf6079b850d774c82c19b9eedfa7027df06939e7cb85fbb0449";
    private static final String EMPTY = "argon2id-1$31548c3f7ac123313b17ce8558728d7a646713a864818d8ed9bb99771b7b1a4c";

    @Test
    public void makesTheHashOpenSslMakes() {
        assertEquals(DIGITS, PasscodeHash.make("1234", SALT));
        assertEquals(ARABIC, PasscodeHash.make("كلمة مرور", SALT));
        assertEquals(EMPTY, PasscodeHash.make("", SALT));
    }

    @Test
    public void matchesOnlyTheRightPasscode() {
        assertTrue(PasscodeHash.matches("1234", SALT, DIGITS));
        assertFalse(PasscodeHash.matches("1235", SALT, DIGITS));
        assertFalse(PasscodeHash.matches("", SALT, DIGITS));
        assertTrue(PasscodeHash.matches("كلمة مرور", SALT, ARABIC));
    }

    @Test
    public void anotherSaltIsAnotherHash() {
        assertNotEquals(DIGITS, PasscodeHash.make("1234", salt(1)));
        assertFalse(PasscodeHash.matches("1234", salt(1), DIGITS));
    }

    @Test
    public void damagedHashesMatchNothing() {
        assertFalse(PasscodeHash.matches("1234", SALT, null));
        assertFalse(PasscodeHash.matches("1234", SALT, ""));
        assertFalse(PasscodeHash.matches("1234", SALT, "argon2id-1$"));
        assertFalse(PasscodeHash.matches("1234", SALT, DIGITS.substring(0, DIGITS.length() - 1)));
        assertFalse(PasscodeHash.matches("1234", SALT, DIGITS + "0"));
        assertFalse(PasscodeHash.matches("1234", SALT, DIGITS.substring(0, DIGITS.length() - 1) + "z"));
    }

    @Test
    public void saltsOfAnotherLengthAreRefused() {
        assertFalse(PasscodeHash.matches("1234", null, DIGITS));
        assertFalse(PasscodeHash.matches("1234", new byte[15], DIGITS));
        assertThrows(IllegalArgumentException.class, () -> PasscodeHash.make("1234", new byte[17]));
    }

    @Test
    public void olderHashesAreNotCurrent() {
        assertTrue(PasscodeHash.isCurrent(DIGITS));
        assertFalse(PasscodeHash.isCurrent("81dc9bdb52d04dc20036dbd8313ed055"));
        assertFalse(PasscodeHash.isCurrent(null));
    }

    private static byte[] salt(int first) {
        byte[] salt = new byte[PasscodeHash.SALT_LENGTH];
        for (int i = 0; i < salt.length; i++) {
            salt[i] = (byte) (first + i);
        }
        return salt;
    }
}
