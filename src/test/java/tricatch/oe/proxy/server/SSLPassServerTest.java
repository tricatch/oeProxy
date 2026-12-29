package tricatch.oe.proxy.server;

import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLSocketFactory;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;

import static org.assertj.core.api.Assertions.assertThat;

class SSLPassServerTest {

    private static void set(SSLPassServer server, String field, Object value) throws Exception {
        var f = SSLPassServer.class.getDeclaredField(field);
        f.setAccessible(true);
        f.set(server, value);
    }

    /** Fails for every connection, as a full heap would. */
    private static final class Failing extends SSLSocketFactory {
        @Override public Socket createSocket(Socket s, java.io.InputStream consumed, boolean autoClose) { throw new OutOfMemoryError("test"); }
        @Override public Socket createSocket(Socket s, String host, int port, boolean autoClose) { throw new OutOfMemoryError("test"); }
        @Override public Socket createSocket(String host, int port) { throw new OutOfMemoryError("test"); }
        @Override public Socket createSocket(String host, int port, InetAddress local, int localPort) { throw new OutOfMemoryError("test"); }
        @Override public Socket createSocket(InetAddress host, int port) { throw new OutOfMemoryError("test"); }
        @Override public Socket createSocket(InetAddress host, int port, InetAddress local, int localPort) { throw new OutOfMemoryError("test"); }
        @Override public String[] getDefaultCipherSuites() { return new String[0]; }
        @Override public String[] getSupportedCipherSuites() { return new String[0]; }
    }

    @Test
    void anErrorForOneConnection_doesNotEndTheListener() throws Exception {
        InetAddress loopback = InetAddress.getLoopbackAddress();
        SSLPassServer server = new SSLPassServer(loopback);
        try (ServerSocket socket = new ServerSocket(0, 50, loopback)) {
            set(server, "svrSocket", socket);
            set(server, "sslSocketFactory", new Failing());
            Thread thread = Thread.ofPlatform().daemon().start(server);
            for (int i = 0; i < 2; i++) {
                try (Socket client = new Socket(loopback, socket.getLocalPort())) {
                    client.setSoTimeout(3000);
                    assertThat(client.getInputStream().read()).isEqualTo(-1);
                } catch (java.net.SocketException e) {
                    assertThat(socket.isClosed()).as("connection " + i).isFalse(); // reset rather than closed
                }
            }
            assertThat(thread.isAlive()).isTrue();
            server.stop();
            thread.join(3000);
            assertThat(server.getRunState()).isEqualTo(RunState.STOPPED);
        }
    }
}
