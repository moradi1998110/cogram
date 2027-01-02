package eu.siacs.conversations.crypto.axolotl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import eu.siacs.conversations.Config;
import eu.siacs.conversations.xmpp.Jid;
import java.security.Security;
import java.util.Arrays;
import java.util.List;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.junit.BeforeClass;
import org.junit.Test;
import org.whispersystems.libsignal.SignalProtocolAddress;

/** Messages with a 128 and with a 256 bit key, over a session that hands the key over as it is. */
public class XmppAxolotlMessageTest {

    private static final Jid SENDER = Jid.of("sender@example.com");
    private static final int DEVICE = 7;
    private static final String TEXT = "Hello, \u0645\u0631\u062d\u0628\u0627";

    @BeforeClass
    public static void addProvider() {
        // Android before 9, which a unit test looks like, asks for this provider by name.
        Security.addProvider(new BouncyCastleProvider());
    }

    @Test
    public void readsA128BitKey() throws Exception {
        final PlainSession session = new PlainSession();
        assertEquals(TEXT, encrypted(16, session).decrypt(session, DEVICE).getPlaintext());
        assertEquals(16 + 16, session.sent.length);
    }

    @Test
    public void readsA256BitKey() throws Exception {
        final PlainSession session = new PlainSession();
        assertEquals(TEXT, encrypted(32, session).decrypt(session, DEVICE).getPlaintext());
        assertEquals(32 + 16, session.sent.length);
    }

    @Test
    public void sendsWhatInstalledVersionsRead() {
        // Fails when the length is raised, on purpose: only do that once every device reads 256 bits.
        assertEquals(16, Config.OMEMO_MESSAGE_KEY_BYTES);
    }

    @Test
    public void keyTransportStaysAt128Bits() {
        assertEquals(16, new XmppAxolotlMessage(SENDER, 1).getInnerKey().length);
    }

    @Test
    public void refusesAChangedKeyOrTag() throws Exception {
        for (final int keyBytes : new int[] {16, 32}) {
            for (int i = 0; i < keyBytes + 16; i++) {
                final PlainSession session = new PlainSession();
                final XmppAxolotlMessage message = encrypted(keyBytes, session);
                session.received = session.sent.clone();
                session.received[i] ^= 1;
                assertThrows(
                        CryptoFailedException.class, () -> message.decrypt(session, DEVICE));
            }
        }
    }

    @Test
    public void refusesOtherLengths() throws Exception {
        for (final int length : new int[] {0, 16, 31, 33, 40, 47, 49, 64}) {
            final PlainSession session = new PlainSession();
            final XmppAxolotlMessage message = encrypted(32, session);
            session.received = Arrays.copyOf(session.sent, length);
            assertThrows(CryptoFailedException.class, () -> message.decrypt(session, DEVICE));
        }
    }

    private static XmppAxolotlMessage encrypted(final int keyBytes, final PlainSession session)
            throws CryptoFailedException {
        final XmppAxolotlMessage message = new XmppAxolotlMessage(SENDER, 1, keyBytes);
        message.encrypt(TEXT);
        message.addDevice(session);
        return message;
    }

    private static class PlainSession extends XmppAxolotlSession {
        private byte[] sent;
        private byte[] received;

        PlainSession() {
            super(null, null, new SignalProtocolAddress("receiver@example.com", DEVICE));
        }

        @Override
        public AxolotlKey processSending(final byte[] outgoing, final boolean ignoreTrust) {
            sent = outgoing.clone();
            return new AxolotlKey(DEVICE, sent, false);
        }

        @Override
        byte[] processReceiving(final List<AxolotlKey> possibleKeys) {
            return received == null ? possibleKeys.get(0).key : received;
        }
    }
}
