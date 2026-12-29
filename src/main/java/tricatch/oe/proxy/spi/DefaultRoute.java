package tricatch.oe.proxy.spi;

import java.net.InetSocketAddress;

/**
 * Where a request for a domain without a virtual host goes - see {@link DefaultRouteResolver}.
 * The connection is always HTTPS, with the requested domain as SNI and as the name the
 * certificate is verified for.
 *
 * @param connectHost   host name or IP address to connect to; it may differ from the requested domain
 * @param port          TCP port
 * @param readTimeoutMs how long the upstream may take to begin a response, or 0 for the proxy's configured read timeout
 * @param proxy         the HTTP proxy to reach {@code connectHost} through (a {@code CONNECT} tunnel), resolved
 *                      or not, or null to connect directly. {@code connectHost} is then not resolved here but
 *                      sent to the proxy, and the route is refused while
 *                      {@code ReverseProxyServer.isInternalOnlyUpstream()} is on
 */
public record DefaultRoute(String connectHost, int port, int readTimeoutMs, InetSocketAddress proxy) {

    /** A route connected to directly. */
    public DefaultRoute(String connectHost, int port, int readTimeoutMs) {
        this(connectHost, port, readTimeoutMs, null);
    }

    public DefaultRoute {
        if (connectHost == null || connectHost.isBlank()) throw new IllegalArgumentException("connectHost is required");
        if (port < 1 || port > 65535) throw new IllegalArgumentException("port out of range: " + port);
        if (readTimeoutMs < 0) throw new IllegalArgumentException("readTimeoutMs must not be negative: " + readTimeoutMs);
    }
}
