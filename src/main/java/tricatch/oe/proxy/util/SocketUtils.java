package tricatch.oe.proxy.util;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.*;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;

public class SocketUtils {

    private static final Logger logger = LoggerFactory.getLogger(SocketUtils.class);

    public static Socket createHttp(String host, int port, int connectTimeout, int readTimeout) throws IOException {
        return createHttp(host, port, connectTimeout, readTimeout, false);
    }

    // internalOnly reflects the admin-configured "internal-network backends only" setting
    // (ReverseProxyServer.isInternalOnlyUpstream()): the address the name resolves to is checked
    // before connecting, and the connection is then made to that very address, so a name that
    // later resolves elsewhere (DNS rebinding) cannot slip past the check.
    public static Socket createHttp(String host, int port, int connectTimeout, int readTimeout, boolean internalOnly) throws IOException {
        return createHttp(host, port, connectTimeout, readTimeout, internalOnly, null);
    }

    /** As above, through a tunnel of the HTTP proxy {@code proxy} when that is not null. */
    public static Socket createHttp(String host, int port, int connectTimeout, int readTimeout, boolean internalOnly, InetSocketAddress proxy) throws IOException {
        return connect(host, port, connectTimeout, readTimeout, internalOnly, proxy);
    }

    private static Socket connect(String host, int port, int connectTimeout, int readTimeout, boolean internalOnly, InetSocketAddress proxy) throws IOException {
        if (proxy == null) return connectDirectly(host, port, connectTimeout, readTimeout, internalOnly);
        // Behind a proxy the backend's address is not known here, so it cannot be checked.
        if (internalOnly) {
            throw new IOException("Backend " + host + " is behind a proxy, which is not possible while internal-network backends only is on");
        }
        // The proxy resolves the name: this network may not know it.
        InetSocketAddress endpoint = proxy.isUnresolved() ? new InetSocketAddress(proxy.getHostString(), proxy.getPort()) : proxy;

        Socket socket = new Socket();
        try {
            String name = "Proxy " + proxy.getHostString() + ":" + proxy.getPort();
            try {
                if (endpoint.isUnresolved()) throw new IOException("unknown host");
                socket.setTcpNoDelay(true);
                socket.connect(endpoint, connectTimeout);
            } catch (IOException e) {
                throw new IOException(name + " cannot be reached: " + e.getMessage(), e);
            }
            openTunnel(socket, name, host, port, connectTimeout == 0 ? 0 : Math.max(connectTimeout, CONNECT_ANSWER_TIMEOUT_MS));
            socket.setSoTimeout(readTimeout);
        } catch (IOException e) {
            closeQuietly(socket);
            throw e;
        }
        return socket;
    }

    /**
     * Connects to the first address of {@code host} that accepts: a development server on "localhost"
     * may listen on ::1 only. The next one is tried after a refusal, not after a timeout, so that a
     * host that is down takes no longer to report than one timeout.
     */
    private static Socket connectDirectly(String host, int port, int connectTimeout, int readTimeout, boolean internalOnly) throws IOException {
        IOException first = null;
        for (InetAddress address : InetAddress.getAllByName(host)) {
            InetSocketAddress endpoint = new InetSocketAddress(address, port);
            requireInternalIfRestricted(endpoint, internalOnly);
            Socket socket = new Socket();
            try {
                socket.setSoTimeout(readTimeout);
                socket.setTcpNoDelay(true); // see SSLPassServer
                socket.connect(endpoint, connectTimeout);
                return socket;
            } catch (SocketTimeoutException e) {
                closeQuietly(socket);
                throw first != null ? first : e;
            } catch (IOException e) {
                closeQuietly(socket);
                if (first == null) first = e;
            }
        }
        throw first;
    }

    /**
     * How long a proxy may take to answer a CONNECT, when the connect timeout is not longer (or 0, no
     * limit): it looks the name up, checks its rules and connects to the backend first.
     */
    static final int CONNECT_ANSWER_TIMEOUT_MS = 10_000;

    /** The longest answer to a CONNECT that is read. */
    private static final int MAX_CONNECT_ANSWER = 16 * 1024;

    /** Asks the proxy {@code socket} is connected to for a tunnel; the socket is the backend's afterwards. */
    private static void openTunnel(Socket socket, String proxyName, String host, int port, int timeout) throws IOException {
        String target = (host.indexOf(':') >= 0 && !host.startsWith("[") ? "[" + host + "]" : host) + ":" + port;
        OutputStream out = socket.getOutputStream();
        out.write(("CONNECT " + target + " HTTP/1.1\r\nHost: " + target + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
        out.flush();

        // Byte by byte: what follows the empty line is the backend's already.
        InputStream in = socket.getInputStream();
        StringBuilder head = new StringBuilder();
        long deadline = System.nanoTime() + timeout * 1_000_000L;
        while (head.indexOf("\r\n\r\n", Math.max(0, head.length() - 4)) < 0) {
            if (timeout > 0) {
                long left = (deadline - System.nanoTime()) / 1_000_000;
                if (left <= 0) throw new SocketTimeoutException(proxyName + " did not answer in time");
                socket.setSoTimeout((int) left);
            }
            int c;
            try {
                c = in.read();
            } catch (SocketTimeoutException e) {
                throw new SocketTimeoutException(proxyName + " did not answer in time");
            }
            if (c < 0) throw new IOException(proxyName + " closed the connection to " + target);
            if (head.length() >= MAX_CONNECT_ANSWER) throw new IOException(proxyName + " sent no valid answer for " + target);
            head.append((char) c);
        }
        String status = head.substring(0, head.indexOf("\r\n"));
        if (!status.matches("HTTP/1\\.[01] 2[0-9][0-9]( .*)?")) {
            throw new IOException(proxyName + " refused the connection to " + target + ": "
                    + status.replaceAll("[^\\x20-\\x7e]", "?").substring(0, Math.min(status.length(), 200)));
        }
    }

    public static Socket createHttps(String domain, String host, int port, int connectTimeout, int readTimeout) throws IOException {
        return createHttps(domain, host, port, connectTimeout, readTimeout, false);
    }

    // trustInternal reflects the admin-configured "trust certificates for internal-network
    // backends" setting (ReverseProxyServer.isTrustInternalCertEnabled(), on by default). Even
    // when enabled, the bypass only takes effect once the resolved address is confirmed
    // private/loopback/link-local (see isPrivateNetworkAddress) - so the setting can never be
    // used to skip validation against a public backend; that still fails loudly (PKIX path
    // building failed) exactly as before.
    public static Socket createHttps(String domain, String host, int port, int connectTimeout, int readTimeout, boolean trustInternal) throws IOException {
        return createHttps(domain, host, port, connectTimeout, readTimeout, trustInternal, false);
    }

    public static Socket createHttps(String domain, String host, int port, int connectTimeout, int readTimeout, boolean trustInternal, boolean internalOnly) throws IOException {
        return createHttps(domain, host, port, connectTimeout, readTimeout, trustInternal, internalOnly, null);
    }

    /**
     * As above, through a tunnel of the HTTP proxy {@code proxy} when that is not null. The certificate
     * is then always verified: the socket's address is the proxy's, which says nothing about the backend.
     */
    public static Socket createHttps(String domain, String host, int port, int connectTimeout, int readTimeout, boolean trustInternal, boolean internalOnly, InetSocketAddress proxy) throws IOException {

        Socket tcpSocket = connect(host, port, connectTimeout, readTimeout, internalOnly, proxy);
        Socket socket = null;
        try {
            boolean skipVerification = proxy == null && trustInternal && isPrivateNetworkAddress(tcpSocket.getInetAddress());
            if (skipVerification && logger.isDebugEnabled()) {
                logger.debug("Upstream certificate validation skipped for internal-network backend {}:{} ({})", host, port, domain);
            }

            SSLContext sc = skipVerification ? trustingContext() : verifyingContext();

            // autoClose=true: callers only hold the SSLSocket, so closing it must close tcpSocket too.
            // Without it close() leaves the TCP connection open and keeps draining it until the peer
            // answers close_notify, which a streaming backend may never do.
            socket = sc.getSocketFactory().createSocket(tcpSocket, domain, port, true);

            ((SSLSocket) socket).startHandshake();

            return socket;
        } catch (IOException e) {
            closeQuietly(socket);
            closeQuietly(tcpSocket);
            throw e;
        }
    }

    // One context each, kept: a new one per connection reads the trust store again and has no TLS session
    // to resume. They are never shared, or a session made without verification would be resumed where
    // the certificate has to be verified. Sessions are kept per server name and port, so a resumed
    // one was verified for that same name.
    private static volatile SSLContext trusting;
    private static volatile Verifying verifying;

    private record Verifying(TrustStoreState store, SSLContext context) {}

    /** What the default trust store depends on; null for a store that is not a file, which is read every time. */
    private record TrustStoreState(String path, String type, String provider, String password, long modified, long size) {

        static TrustStoreState now() {
            String path = System.getProperty("javax.net.ssl.trustStore");
            File file;
            if (path != null) {
                file = new File(path);
            } else {
                File dir = new File(System.getProperty("java.home"), "lib/security");
                file = new File(dir, "jssecacerts");
                if (!file.exists()) file = new File(dir, "cacerts");
            }
            if (!file.isFile()) return null;
            return new TrustStoreState(file.getPath(), System.getProperty("javax.net.ssl.trustStoreType"),
                    System.getProperty("javax.net.ssl.trustStoreProvider"), System.getProperty("javax.net.ssl.trustStorePassword"),
                    file.lastModified(), file.length());
        }
    }

    private static SSLContext trustingContext() throws IOException {
        SSLContext context = trusting;
        if (context == null) trusting = context = context(trustAllManager());
        return context;
    }

    private static SSLContext verifyingContext() throws IOException {
        TrustStoreState now = TrustStoreState.now(); // before the store is read
        Verifying v = verifying;
        if (v == null || now == null || !now.equals(v.store())) {
            X509TrustManager defaults;
            try {
                defaults = loadDefaultTrustManager();
            } catch (IllegalStateException e) {
                throw new IOException("the trust store cannot be read: " + e.getCause(), e);
            }
            verifying = v = new Verifying(now, context(new VerifyingTrustManager(defaults)));
        }
        return v.context();
    }

    private static SSLContext context(TrustManager trustManager) throws IOException {
        try {
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, new TrustManager[]{ trustManager }, new SecureRandom());
            return context;
        } catch (java.security.GeneralSecurityException e) {
            throw new IOException(e);
        }
    }

    /**
     * Chain-validated against the JVM's default trust store, but that alone doesn't confirm the
     * certificate is actually for the server name the socket was made with - a CA will happily issue a
     * valid chain for any domain its owner controls. Without this check, an attacker who can redirect
     * the TCP connection (DNS/ARP spoofing, a compromised router) could present any CA-trusted cert for
     * a domain *they* own and MITM the upstream connection.
     */
    private static final class VerifyingTrustManager extends X509ExtendedTrustManager {
        private final X509TrustManager defaultTrustManager;

        VerifyingTrustManager(X509TrustManager defaultTrustManager) {
            this.defaultTrustManager = defaultTrustManager;
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException {
            if (defaultTrustManager instanceof X509ExtendedTrustManager extended) extended.checkServerTrusted(chain, authType, socket);
            else defaultTrustManager.checkServerTrusted(chain, authType);
            SSLSession session = socket instanceof SSLSocket ssl ? ssl.getHandshakeSession() : null;
            if (session == null || session.getPeerHost() == null) throw new CertificateException("No server name to verify the certificate for");
            verifyHostname(chain[0], session.getPeerHost());
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException {
            throw new CertificateException("Only for sockets");
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            throw new CertificateException("Only for sockets");
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException {
            throw new CertificateException("Not a server");
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException {
            throw new CertificateException("Not a server");
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            throw new CertificateException("Not a server");
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }

    private static X509TrustManager trustAllManager() {
        return new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        };
    }

    private static void requireInternalIfRestricted(InetSocketAddress endpoint, boolean internalOnly) throws IOException {
        if (!internalOnly) return;
        var address = endpoint.getAddress();
        if (!isInternalAddress(address)) {
            throw new IOException("Backend " + endpoint.getHostString() + " resolves to " + address.getHostAddress()
                    + ", which is not an internal-network address (internal-network backends only is on)");
        }
    }

    /** Loopback, link-local, RFC 1918 / RFC 4193 private space, or the wildcard address (which a
     *  connect() reaches as this host itself): where a backend may live when the "internal-network
     *  backends only" setting is on. */
    public static boolean isInternalAddress(java.net.InetAddress address) {
        return address.isAnyLocalAddress() || isPrivateNetworkAddress(address);
    }

    /** RFC 1918 / RFC 4193 private ranges plus loopback and link-local - the address space a
     *  backend must resolve to for the "trust internal certificates" setting to skip validation,
     *  so it stays a local dev convenience rather than a MITM-able bypass against a public host. */
    private static boolean isPrivateNetworkAddress(java.net.InetAddress address) {
        if (address.isLoopbackAddress() || address.isLinkLocalAddress() || address.isSiteLocalAddress()) {
            return true;
        }
        byte[] bytes = address.getAddress();
        // IPv6 unique local address, fc00::/7 - InetAddress#isSiteLocalAddress only recognizes
        // the deprecated fec0::/10 range, so ULA needs an explicit check.
        return bytes.length == 16 && (bytes[0] & 0xfe) == 0xfc;
    }

    private static X509TrustManager loadDefaultTrustManager() {
        try {
            var tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init((KeyStore) null); // null = JVM's default cacerts trust store
            for (TrustManager tm : tmf.getTrustManagers()) {
                if (tm instanceof X509TrustManager x509) return x509;
            }
            throw new IllegalStateException("No X509TrustManager in default TrustManagerFactory");
        } catch (Exception e) {
            throw new IllegalStateException("Failed to load default trust manager", e);
        }
    }

    /** Confirms cert's Subject Alternative Names include a dNSName entry matching hostname
     *  (case-insensitive, single-leftmost-label wildcards only - RFC 6125 style). CN is
     *  deliberately not consulted as a fallback, matching current browser/CA practice where a
     *  SAN is required; a cert without any matching dNSName SAN is rejected outright. */
    private static void verifyHostname(X509Certificate cert, String hostname) throws CertificateException {
        java.util.Collection<java.util.List<?>> sans;
        try {
            sans = cert.getSubjectAlternativeNames();
        } catch (java.security.cert.CertificateParsingException e) {
            throw new CertificateException("Failed to parse certificate SAN entries", e);
        }
        if (sans != null) {
            for (var san : sans) {
                if (san.size() < 2 || !(san.get(0) instanceof Integer type) || type != 2) continue; // 2 = dNSName
                if (san.get(1) instanceof String dnsName && matchesHostname(hostname, dnsName)) return;
            }
        }
        throw new CertificateException("Certificate for " + subjectOf(cert) + " does not match hostname " + hostname);
    }

    private static boolean matchesHostname(String hostname, String pattern) {
        var h = hostname.toLowerCase();
        var p = pattern.toLowerCase();
        if (p.startsWith("*.")) {
            var suffix = p.substring(1); // ".example.com"
            return h.length() > suffix.length() && h.endsWith(suffix) && h.substring(0, h.length() - suffix.length()).indexOf('.') < 0;
        }
        return h.equals(p);
    }

    private static String subjectOf(X509Certificate cert) {
        try {
            return cert.getSubjectX500Principal().getName();
        } catch (Exception e) {
            return "<unknown>";
        }
    }

    private static void closeQuietly(Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }
}
