package de.gultsch.minidns;

import static org.junit.Assert.assertThrows;

import java.io.DataInputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.Test;
import org.minidns.dnsmessage.DnsMessage;
import org.minidns.dnsmessage.Question;
import org.minidns.record.Record;

public class DNSSocketTest {

    @Test
    public void closeInsideResponseFailsQuery() throws Exception {
        assertQueryFails(new byte[] {0, 100, 1, 2});
    }

    @Test
    public void malformedResponseFailsQuery() throws Exception {
        assertQueryFails(new byte[] {0, 2, 1, 2});
    }

    private static void assertQueryFails(final byte[] response) throws Exception {
        try (final var server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            final var responder =
                    new Thread(
                            () -> {
                                try (final var socket = server.accept()) {
                                    final var in = new DataInputStream(socket.getInputStream());
                                    in.readFully(new byte[in.readUnsignedShort()]);
                                    socket.getOutputStream().write(response);
                                } catch (final Exception ignored) {
                                    // the query then fails on its own
                                }
                            });
            responder.start();
            final var dnsServer =
                    new DNSServer(server.getInetAddress(), server.getLocalPort(), Transport.TCP);
            try (final var socket = DNSSocket.connect(dnsServer)) {
                final var query =
                        DnsMessage.builder()
                                .setId(1)
                                .setQuestion(new Question("example.com", Record.TYPE.A))
                                .build();
                final var future = socket.queryAsync(query);
                // shorter than the socket's own timeout, which would fail the query as well
                assertThrows(ExecutionException.class, () -> future.get(3, TimeUnit.SECONDS));
            }
        }
    }
}
