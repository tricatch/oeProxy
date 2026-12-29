package tricatch.oe.proxy.spi;

import java.net.InetSocketAddress;

/**
 * Decides whether a virtual host's backend is reached through another HTTP proxy (a company's proxy
 * that is the only way out, for one). Registered by the embedding application via
 * {@code ReverseProxyServer.setUpstreamProxyResolver}; none is registered by default, and every
 * backend is then connected to directly. A default route names its own proxy
 * ({@link DefaultRoute#proxy}).
 *
 * <p>The proxy is asked for a tunnel ({@code CONNECT host:port}) for http backends as well, so the
 * request reaches the backend with its own Host. It gets the backend's name as it is written in the
 * virtual host: the name is not resolved here. Without an address of the backend to look at, its
 * certificate is always verified (the "trust internal certificates" setting does not apply), and
 * the connection is refused while {@code ReverseProxyServer.isInternalOnlyUpstream()} is on.
 */
@FunctionalInterface
public interface UpstreamProxyResolver {

    /**
     * Called for every request to a virtual host, so it should return quickly (no name lookups).
     *
     * @param host the backend's host name or IP address as the virtual host has it
     * @param port the backend's port
     * @return the proxy to go through, resolved or not, or null to connect directly
     */
    InetSocketAddress resolve(String host, int port);
}
