package tricatch.oe.proxy.util;

import io.github.tricatch.gotpache.cert.CertificateKeyPair;
import io.github.tricatch.gotpache.cert.RootCertificateCreator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tricatch.oe.proxy.cert.MultiDomainCertKeyManager;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The TLS contexts kept between backend connections: sessions are resumed, but no verification is skipped. */
class SocketUtilsTlsTest {

    private static final String[] PROPERTIES = {"javax.net.ssl.trustStore", "javax.net.ssl.trustStorePassword", "javax.net.ssl.trustStoreType"};

    @TempDir
    Path dir;
    private final String[] saved = new String[PROPERTIES.length];
    private CertificateKeyPair ca;

    @BeforeEach
    void trust() throws Exception {
        for (int i = 0; i < saved.length; i++) saved[i] = System.getProperty(PROPERTIES[i]);
        ca = new RootCertificateCreator().generateRootCertificate("Backend CA");
        writeStore(ca, "ca");
        System.setProperty(PROPERTIES[0], dir.resolve("trust.p12").toString());
        System.setProperty(PROPERTIES[1], "test");
    }

    @AfterEach
    void restore() {
        for (int i = 0; i < saved.length; i++) {
            if (saved[i] == null) System.clearProperty(PROPERTIES[i]);
            else System.setProperty(PROPERTIES[i], saved[i]);
        }
    }

    @Test
    void aSecondConnection_resumesTheSessionOfTheSameNameOnly() throws Exception {
        try (SSLServerSocket server = server(ca)) {
            byte[] first = session(server, "a.test", false);
            assertThat(first).isNotEmpty();
            assertThat(session(server, "a.test", false)).isEqualTo(first);
            assertThat(session(server, "b.test", false)).isNotEqualTo(first);
        }
    }

    @Test
    void aSessionMadeWithoutVerification_isNotUsedWhereItIsNeeded() throws Exception {
        CertificateKeyPair unknown = new RootCertificateCreator().generateRootCertificate("Unknown CA");
        try (SSLServerSocket server = server(unknown)) {
            byte[] first = session(server, "a.test", true);
            assertThat(session(server, "a.test", true)).isEqualTo(first);
            assertThatThrownBy(() -> session(server, "a.test", false)).isInstanceOf(IOException.class);
        }
    }

    @Test
    void aChangedTrustStore_isRead() throws Exception {
        try (SSLServerSocket server = server(ca)) {
            session(server, "a.test", false);
            // Another CA in its place (an alias of another length: the file's size changes too).
            writeStore(new RootCertificateCreator().generateRootCertificate("Another Backend CA"), "another-ca");
            assertThatThrownBy(() -> session(server, "a.test", false)).isInstanceOf(IOException.class);
        }
    }

    private void writeStore(CertificateKeyPair trusted, String alias) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        store.setCertificateEntry(alias, trusted.getCertificate());
        try (OutputStream out = Files.newOutputStream(dir.resolve("trust.p12"))) {
            store.store(out, "test".toCharArray());
        }
    }

    private static byte[] session(SSLServerSocket server, String name, boolean trustInternal) throws IOException {
        try (Socket s = SocketUtils.createHttps(name, "127.0.0.1", server.getLocalPort(), 3000, 3000, trustInternal)) {
            return ((SSLSocket) s).getSession().getId();
        }
    }

    /** TLS 1.2 only: there a resumed session shows by its id. */
    private static SSLServerSocket server(CertificateKeyPair ca) throws Exception {
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(new KeyManager[]{new MultiDomainCertKeyManager(ca.getCertificate(), ca.getPrivateKey())}, null, null);
        SSLServerSocket server = (SSLServerSocket) context.getServerSocketFactory()
                .createServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        server.setEnabledProtocols(new String[]{"TLSv1.2"});
        Thread.ofPlatform().daemon().start(() -> {
            while (!server.isClosed()) {
                try {
                    Socket socket = server.accept();
                    Thread.ofVirtual().start(() -> {
                        try (socket) {
                            socket.getInputStream().read();
                        } catch (IOException ignored) {
                        }
                    });
                } catch (IOException e) {
                    return;
                }
            }
        });
        return server;
    }

    @Test
    void aTrustStoreThatCannotBeRead_isAnIOException() throws Exception {
        try (SSLServerSocket server = server(ca)) {
            // After the server's context, which reads the store too: the JDK reports the error only once.
            System.setProperty(PROPERTIES[2], "no-such-type");
            assertThatThrownBy(() -> session(server, "a.test", false)).isInstanceOf(IOException.class)
                    .hasMessageContaining("trust store");
        }
    }
}
