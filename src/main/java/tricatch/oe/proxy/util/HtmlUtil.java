package tricatch.oe.proxy.util;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tricatch.oe.proxy.ReverseProxyServer;
import tricatch.oe.proxy.exception.BadGatewayException;
import tricatch.oe.proxy.exception.GatewayTimeoutException;
import tricatch.oe.proxy.exception.RewriteFailedException;
import tricatch.oe.proxy.http.io.ByteBuffer;
import tricatch.oe.proxy.http.io.HeaderLines;
import tricatch.oe.proxy.http.io.HttpStreamWriter;
import tricatch.oe.proxy.spi.ClientHints;
import tricatch.oe.proxy.spi.ErrorPageRenderer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

public class HtmlUtil {

    private static final Logger logger = LoggerFactory.getLogger(HtmlUtil.class);

    public static Page badGateway(BadGatewayException ex, ClientHints hints) {
        String html = renderOrNull(r -> r.badGateway(ex, hints));
        if (html == null) {
            html = "<html><body><h1>502 Bad Gateway</h1><p>" + escapeHtml(ex.getMessage()) + "</p></body></html>";
        }
        return page("502 Bad Gateway", html);
    }

    public static Page gatewayTimeout(GatewayTimeoutException ex, ClientHints hints) {
        String html = renderOrNull(r -> r.gatewayTimeout(ex, hints));
        if (html == null) {
            html = "<html><body><h1>504 Gateway Timeout</h1><p>" + escapeHtml(ex.getMessage()) + "</p></body></html>";
        }
        return page("504 Gateway Timeout", html);
    }

    /** The page of the 502 for a rewrite rule that cannot work. */
    public static String rewriteFailedPage(RewriteFailedException ex, ClientHints hints) {
        String html = renderOrNull(r -> r.rewriteFailed(ex, hints));
        return html != null ? html : "<html><body><h1>502 Bad Gateway</h1><p>" + escapeHtml(ex.getMessage()) + "</p></body></html>";
    }

    public static Page notFoundVhost(String requestHost, String requestPath, ClientHints hints) {
        String host = requestHost != null ? requestHost : "";
        String html = renderOrNull(r -> r.notFoundVhost(host, requestPath, hints));
        if (html == null) {
            html = "<html><body><h1>404 Not Found</h1><p>No proxy route configured for " + escapeHtml(host) + "</p></body></html>";
        }
        return page("404 Not Found", html);
    }

    public static Page noVhosts(String clientIp, String identifierHeader, ClientHints hints) {
        boolean ipIdentifierEnabled = ReverseProxyServer.isIpIdentifierEnabled();
        String html = renderOrNull(r -> r.noVhosts(clientIp, identifierHeader, ipIdentifierEnabled, hints));
        if (html == null) {
            html = "<html><body><h1>503 Service Unavailable</h1><p>No virtual host configuration is active for this client.</p></body></html>";
        }
        return page("503 Service Unavailable", html);
    }

    /**
     * A plain 400 for a request rejected before routing/upstream connection ever
     * happens (malformed request line, ambiguous Content-Length/Transfer-Encoding framing) — no
     * vhost/routing context exists yet at this point, so unlike the other error pages this isn't
     * templated/branded.
     */
    public static Page badRequest(String reason) {
        String html = "<html><body><h1>400 Bad Request</h1><p>" + escapeHtml(reason) + "</p></body></html>";
        return page("400 Bad Request", html);
    }

    /** A plain 421 for a request whose Host is not the name its connection was opened for. */
    public static Page misdirectedRequest(String reason) {
        String html = "<html><body><h1>421 Misdirected Request</h1><p>" + escapeHtml(reason) + "</p></body></html>";
        return page("421 Misdirected Request", html);
    }

    @FunctionalInterface
    private interface RenderCall {
        String render(ErrorPageRenderer renderer);
    }

    private static String renderOrNull(RenderCall call) {
        var renderer = ReverseProxyServer.getErrorPageRenderer();
        if (renderer == null) return null;
        try {
            return call.render(renderer);
        } catch (Exception e) {
            logger.warn("ErrorPageRenderer threw, falling back to built-in page: {}", e.getMessage());
            return null;
        }
    }

    /** A response the proxy makes itself; the connection ends after it. */
    public record Page(HeaderLines headers, byte[] body) {

        /** @param head whether it answers a HEAD request, which gets no body */
        public void writeTo(HttpStreamWriter out, boolean head) throws IOException {
            out.writeHeaders(headers);
            if (!head) out.write(body);
            out.flush();
        }
    }

    private static Page page(String status, String html) {
        byte[] body = html.getBytes(StandardCharsets.UTF_8);
        HeaderLines headers = new HeaderLines(4);
        for (String line : new String[]{"HTTP/1.1 " + status, "Content-Type: text/html; charset=utf-8",
                "Connection: close", "Content-Length: " + body.length}) {
            headers.add(new ByteBuffer(line.getBytes(StandardCharsets.US_ASCII)));
        }
        return new Page(headers, body);
    }

    private static String escapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

}
