package tricatch.oe.proxy.pass;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import tricatch.oe.proxy.ReverseProxyServer;
import tricatch.oe.proxy.exception.NotFoundProxyVirtualHostsException;
import tricatch.oe.proxy.http.HTTP;
import tricatch.oe.proxy.http.io.HttpStream;
import tricatch.oe.proxy.http.io.HeaderLines;
import tricatch.oe.proxy.http.io.HttpRequest;
import tricatch.oe.proxy.http.io.HttpStreamReader;
import tricatch.oe.proxy.http.io.HttpStreamWriter;
import tricatch.oe.proxy.event.HttpEvent;
import tricatch.oe.proxy.event.HttpEventManager;
import tricatch.oe.proxy.event.HttpEventType;
import tricatch.oe.proxy.rewrite.RewritePlan;
import tricatch.oe.proxy.server.VThreadExecutor;
import tricatch.oe.proxy.server.VirtualHosts;
import tricatch.oe.proxy.server.VirtualPath;
import tricatch.oe.proxy.exception.BadGatewayException;
import tricatch.oe.proxy.exception.MisdirectedRequestException;
import tricatch.oe.proxy.exception.NotFoundVhostException;
import tricatch.oe.proxy.exception.RewriteFailedException;
import tricatch.oe.proxy.spi.ClientHints;
import tricatch.oe.proxy.spi.DefaultRoute;
import tricatch.oe.proxy.spi.UpstreamProxyResolver;
import tricatch.oe.proxy.util.HtmlUtil;
import tricatch.oe.proxy.util.PathMatcher;
import tricatch.oe.proxy.util.SelfLoopOwnerRegistry;
import tricatch.oe.proxy.util.SocketUtils;
import tricatch.oe.proxy.util.SysUtil;

import javax.net.ssl.SSLHandshakeException;
import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

public class PassRequestExecutor implements Stopable {

    private static final Logger logger = LoggerFactory.getLogger(PassRequestExecutor.class);

    // WebSocket connections are long-lived and often sit idle between messages, so they get their
    // own (longer) socket timeout instead of the configurable connectTimeout/readTimeout used for
    // everything else. Not yet admin-configurable like those two — just named here for now so the
    // value isn't a duplicated magic number.
    static final int WEBSOCKET_IDLE_TIMEOUT_MS = 1000 * 60 * 5;
    private static volatile int webSocketIdleTimeoutMs = WEBSOCKET_IDLE_TIMEOUT_MS;

    /** For tests. */
    static void setWebSocketIdleTimeoutMs(int millis) {
        webSocketIdleTimeoutMs = millis;
    }

    // How long a response that has begun may pause (an event stream without a heartbeat, say), when
    // the read timeout, which its beginning has to meet, is not longer.
    private static final int RESPONSE_PAUSE_TIMEOUT_MS = 1000 * 60 * 5;

    private Socket clientSocket;
    // The TCP connection below the TLS of clientSocket.
    private final Socket clientConnection;
    private HttpStreamReader clientIn = null;
    private HttpStreamWriter clientOut = null;

    private Socket serverSocket = null;
    private HttpStreamReader serverIn = null;
    private HttpStreamWriter serverOut = null;
    private VirtualPath preVirtualPath = null;
    // The default route the current server socket was opened for; null for a vhost's socket.
    private DefaultRoute preDefaultRoute = null;
    private String preDefaultRouteName = null;
    // The name the current server socket sent as SNI and verified; for an https vhost backend.
    private String preServerName = null;
    // The proxy the current server socket goes through; null for a direct one.
    private InetSocketAddress preProxy = null;
    private volatile int serverReadTimeout;

    // clientOut is handed to a spawned PassResponseExecutor as well, and a target change can
    // force-close the server socket it's blocked reading from, waking it into its own error path.
    // At most one HTTP response may reach the client per connection, so whichever thread (this
    // one or the child) hits an error first claims the write; the loser skips it rather than
    // racing unsynchronized writes onto the shared HttpStreamWriter.
    private final AtomicBoolean errorResponseClaimed = new AtomicBoolean(false);

    // Bumped every time a new server socket/child PassResponseExecutor replaces the previous one
    // (target change). A child captures the generation it was spawned for; if forceCloseServerSocket()
    // wakes it with an error after a newer generation has already started, it can tell it's been
    // superseded and must not write anything (error or otherwise) to the shared clientOut.
    private final AtomicLong socketGeneration = new AtomicLong(0);

    private final int connectTimeout;
    private final int readTimeout;

    private volatile boolean stop = false;

    // True from just before a request goes upstream until its final response has been relayed.
    // The request loop waits on this rather than on a bare park(): a permit from unpark() can be
    // used up by a park inside socket I/O on a virtual thread (an early response while the request
    // body is still being sent), and park() may also return on its own.
    // It also tells the response thread whether an upstream failure has anyone to answer.
    private volatile boolean awaitingResponse = false;
    private volatile long awaitingSinceNanos;

    // Where the current upstream connection stands between requests. An upstream may close a kept one
    // at any moment, the next request's included, so whoever acts on its end first has to win: every
    // step that both threads could take is a compareAndSet.
    private enum Upstream {
        /** No request: its end closes the client's connection too. */
        IDLE,
        /** That happened. */
        ENDED,
        /** A request came and was not sent yet: any request can go over a new connection instead. */
        PREPARING,
        /** A GET or HEAD without a body went out on a kept connection, and nothing of a response came:
         *  it can be sent again on a new one. */
        RESENDABLE,
        /** The connection ended in one of the two states before: the request thread makes a new one. */
        TO_REPLACE,
        /** A request is in flight that must not be sent twice: the end of the connection is a 502. */
        IN_FLIGHT
    }
    private final AtomicReference<Upstream> upstream = new AtomicReference<>(Upstream.IN_FLIGHT);

    // How long one side of a WebSocket waits for the other to finish once its own direction ended,
    // so the answer to a close frame still gets through.
    private static final long WEBSOCKET_CLOSE_WAIT_MS = 1000;
    // Set by the response thread for a confirmed 101. Until then nothing the client sends after an
    // upgrade request goes upstream: after a refusal it is the next request, to be checked as one.
    private volatile boolean upgraded = false;

    // How long the body of a request answered without it is read: per pause, and in all.
    private static final int DROP_BODY_IDLE_MS = 2000;
    // How long the response thread may take to answer a request that could not be sent.
    private static final long FAILED_SEND_ANSWER_MS = 2000;
    // How long stop() lets a client's connection end properly.
    private static final long STOP_CLOSE_MS = 500;
    // Empty lines ignored before a request: some clients send one after a request's body.
    private static final int MAX_LEADING_EMPTY_LINES = 4;
    private static final long DROP_BODY_MAX_MS = 10_000;
    private volatile boolean upstreamEnded = false;

    private Thread thisThread = null;
    private volatile Thread child = null;

    private final String uid = SysUtil.generateRequestId();
    private String rid = uid;
    private int reqCounter = 0;
    private VirtualHosts virtualHosts = null;
    private String clientId = null;
    private String ownerIdentifier = null;
    private ClientHints clientHints = ClientHints.NONE;
    private String currentHost = null;
    private String currentMethod = null;
    private String identifierHeader = null;

    // Decided once per request, right when the REQ_HEADER event is (or isn't) enqueued, and reused
    // as-is for RES_HEADER and for both body relays of this same request - so a monitor tab that
    // connects or disconnects mid-request can't split one request's events across "monitored" and
    // "not monitored", which would otherwise leave the frontend an orphaned RES_HEADER/body event
    // with no REQ_HEADER row to attach it to (see PassResponseExecutor.isMonitored()).
    private boolean monitored = false;
    // The current request's headers as received, and whether a REQ_HEADER event told of it yet: one
    // rejected before that is told of together with its error response (see answer()).
    private HeaderLines requestHeaders = null;
    private boolean requestReported = false;

    // Resolved at most once per accepted connection (not per request - a keep-alive connection
    // can carry many requests) from SelfLoopOwnerRegistry, for a ${PROXY_SVR}/loopback forward-proxy
    // self-loop connection that carries no identifier header of its own (see SelfLoopOwnerRegistry).
    // Deliberately NOT looked up right at connection-accept time: ForwardProxyServer.
    // proxyToServerConnectionSucceeded() (which does the registration) races this connection's
    // own accept() on the reverse-proxy side, and consistently loses it in practice (registration
    // is a Netty-event-loop callback; accept() unblocks a waiting virtual thread directly). Looking
    // it up here instead - only once the first request's headers have actually been read - is
    // race-free by construction: the browser can't even start its TLS handshake (whose completion
    // readHeaders() below waits on) until after the CONNECT response, which LittleProxy sends only
    // once proxyToServerConnectionSucceeded() has already run and registered this port.
    private String selfLoopIdentifierHeader = null;
    private boolean selfLoopChecked = false;
    private volatile boolean webSocketRequest = false;
    // What the rewrite rules change for the current request (null: nothing). Written by this
    // thread before the request goes upstream, read by the response thread for its response.
    private volatile RewritePlan rewritePlan = null;

    public PassRequestExecutor(Socket clientSocket, Socket clientConnection, int connectTimeout, int readTimeout){

        this.clientSocket = clientSocket;
        this.clientConnection = clientConnection;
        this.connectTimeout = connectTimeout;
        this.readTimeout = readTimeout;
        this.serverReadTimeout = readTimeout;
    }

    public void setStop(boolean stop){
        this.stop = stop;
    }

    public boolean isStop(){
        return this.stop;
    }

    public Thread getChildThread(){
        return this.child;
    }

    boolean isAwaitingResponse(){
        return this.awaitingResponse;
    }

    void setAwaitingResponse(boolean awaitingResponse){
        if (awaitingResponse) this.awaitingSinceNanos = System.nanoTime();
        this.awaitingResponse = awaitingResponse;
    }

    /** The upstream connection ended while idle: whether the client's is to be closed with it. */
    boolean endsIdle(){
        return upstream.compareAndSet(Upstream.IDLE, Upstream.ENDED);
    }

    /**
     * The upstream connection ended: whether the request thread goes on with a new one.
     *
     * @param sent also when the request was sent, if it can be sent again
     */
    boolean replacesUpstream(boolean sent){
        boolean replaced = upstream.compareAndSet(Upstream.PREPARING, Upstream.TO_REPLACE)
                || sent && upstream.compareAndSet(Upstream.RESENDABLE, Upstream.TO_REPLACE)
                || upstream.get() == Upstream.TO_REPLACE;
        if (replaced) LockSupport.unpark(this.thisThread);
        return replaced;
    }

    /** Something came from the upstream: whether it is the beginning of an answer to a request. */
    boolean responseStarts(){
        return upstream.compareAndSet(Upstream.RESENDABLE, Upstream.IN_FLIGHT) || upstream.get() == Upstream.IN_FLIGHT;
    }

    /** The final response was relayed. */
    void responseEnded(){
        this.upstream.set(Upstream.IDLE);
        setAwaitingResponse(false);
    }

    boolean isWebSocketRequest(){
        return this.webSocketRequest;
    }

    /** The upstream confirmed the upgrade: both directions now relay frames. */
    void startWebSocket() throws SocketException {
        Socket client = this.clientSocket;
        Socket server = this.serverSocket;
        HttpStreamReader fromClient = this.clientIn;
        HttpStreamReader fromServer = this.serverIn;
        if (client != null && server != null && fromClient != null && fromServer != null) {
            int timeout = webSocketIdleTimeoutMs;
            client.setSoTimeout(timeout);
            server.setSoTimeout(timeout);
            // One direction may be silent for as long as the other is not.
            fromClient.setOnTimeout(() -> webSocketGoesOn(client, timeout, fromClient, fromServer));
            fromServer.setOnTimeout(() -> webSocketGoesOn(server, timeout, fromClient, fromServer));
        }
        this.upgraded = true;
        responseEnded();
        LockSupport.unpark(this.thisThread);
    }

    /** After a read of {@code socket} timed out: whether the other direction was active meanwhile. */
    private static boolean webSocketGoesOn(Socket socket, int timeout, HttpStreamReader a, HttpStreamReader b) throws SocketException {
        long now = System.nanoTime();
        long idleMs = Math.min(now - a.getLastReadNanos(), now - b.getLastReadNanos()) / 1_000_000;
        long left = timeout - idleMs;
        if (left <= 20) return false; // a timer may fire a few ms early
        socket.setSoTimeout((int) Math.min(left, timeout));
        return true;
    }

    /**
     * The upstream direction of a WebSocket ended. Without this the client would learn of a
     * backend that went away only at the idle timeout, minutes later.
     */
    void endWebSocketFromUpstream(){
        this.upstreamEnded = true;
        Thread requestThread = this.thisThread;
        if (requestThread != null) {
            LockSupport.unpark(requestThread);
            try {
                requestThread.join(WEBSOCKET_CLOSE_WAIT_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        closeIdleClient();
    }

    // Waits for the flag, not for the response thread: that one is joining this one by then.
    private void awaitUpstreamEnd(){
        long deadline = System.nanoTime() + WEBSOCKET_CLOSE_WAIT_MS * 1_000_000;
        for (long left; !this.upstreamEnded && (left = deadline - System.nanoTime()) > 0; ) {
            LockSupport.parkNanos(left);
        }
    }

    /**
     * How much longer the response may take to start, in ms; 0 when it is overdue or no request
     * is waiting. A socket timeout alone cannot tell: its clock starts when the response thread
     * begins to read, which is when the previous response ended, or when an upload began.
     */
    int remainingResponseWait(){
        if (!this.awaitingResponse) return 0;
        long since = this.awaitingSinceNanos;
        HttpStreamWriter out = this.serverOut;
        if (out != null && out.getLastFlushNanos() - since > 0) since = out.getLastFlushNanos();
        // An upload a rewrite rule edits is collected first, so nothing is sent while it arrives.
        HttpStreamReader in = this.clientIn;
        if (in != null && in.getLastReadNanos() - since > 0) since = in.getLastReadNanos();
        long left = this.serverReadTimeout - (System.nanoTime() - since) / 1_000_000;
        // A timer may fire a few ms early; that is still "overdue".
        return left > 20 ? (int) left : 0;
    }

    void setServerSoTimeout(int timeout) throws SocketException {
        Socket server = this.serverSocket;
        if (server != null) server.setSoTimeout(timeout);
    }

    /** From here on the response's own pauses count, not how long its beginning takes. */
    void responseBodyBegins() throws SocketException {
        int timeout = this.serverReadTimeout;
        setServerSoTimeout(timeout == 0 ? 0 : Math.max(timeout, RESPONSE_PAUSE_TIMEOUT_MS)); // 0: no limit
    }

    /**
     * Ends the client's connection with a reset and without TLS's closing message. After a proper end
     * the client would take a body that only the end delimits for complete.
     */
    void abortClient(){
        this.stop = true;
        if (this.clientConnection == null) return;
        try {
            this.clientConnection.setSoLinger(true, 0);
        } catch (SocketException e) {
            logger.debug("{}, {}", uid, e.getMessage()); // closed already
        }
        closeQuietly(this.clientConnection, "clientConnection");
    }

    /**
     * Tells the client that a response only the end delimits is complete. The request thread, which
     * closes the connection, may still be waiting for an upload the client has given up.
     */
    void endClientOutput(){
        Socket client = this.clientSocket;
        if (client == null) return;
        try {
            client.shutdownOutput();
        } catch (IOException e) {
            logger.debug("{}, {}", uid, e.getMessage()); // closed already
        }
    }

    int getServerReadTimeout(){
        return this.serverReadTimeout;
    }

    /**
     * Ends a connection with no request in flight whose upstream went away. Closing the socket is
     * what wakes the request thread out of its blocking read for the next request.
     */
    void closeIdleClient(){
        this.stop = true;
        this.upstreamEnded = true;
        LockSupport.unpark(this.thisThread);
        closeQuietly(this.clientSocket, "idle clientSocket");
    }

    public String getUid(){
        return this.uid;
    }
    public String getRid(){
        return this.rid;
    }
    
    public String getClientId(){
        return this.clientId;
    }

    // Resolved owner identifier for the current/most-recent request on this connection (see
    // ReverseProxyServer.resolveIdentifier()) — used to tag HttpEvents with their true owner instead
    // of the raw client IP, so the live monitor can't cross-leak traffic between two accounts
    // sharing an egress IP. null until the first request's headers were read.
    public String getOwnerIdentifier(){
        return this.ownerIdentifier;
    }

    // Same monitored decision REQ_HEADER/the request body relay already used for this request -
    // see the field comment on `monitored` for why RES_HEADER/the response body relay must reuse
    // it rather than independently re-checking HttpEventManager.hasSubscriber().
    public boolean isMonitored(){
        return this.monitored;
    }

    public ClientHints getClientHints(){
        return this.clientHints;
    }

    public String getCurrentHost(){
        return this.currentHost;
    }

    public String getCurrentMethod(){
        return this.currentMethod;
    }

    public long getSocketGeneration(){
        return this.socketGeneration.get();
    }

    // Called by PassResponseExecutor for every final response other than a confirmed WebSocket
    // upgrade, so a keep-alive connection always continues on the configured timeouts (the
    // upstream's is the default route's own when that sets one).
    public void restoreConfiguredSoTimeout() throws SocketException {
        Socket client = this.clientSocket; // closeAll() may clear the field meanwhile
        if (client != null) client.setSoTimeout(this.readTimeout);
        setServerSoTimeout(this.serverReadTimeout);
    }

    public RewritePlan getRewritePlan(){
        return this.rewritePlan;
    }

    public VirtualPath getCurrentVirtualPath(){
        return this.preVirtualPath;
    }

    public Thread getThread(){
        return this.thisThread;
    }

    /**
     * At most one caller may write the client-facing error response for this connection.
     * @return true if the caller won the claim and may write to clientOut; false if another
     *         thread already claimed it (the caller should skip writing).
     */
    public boolean claimErrorResponse(){
        return errorResponseClaimed.compareAndSet(false, true);
    }

    @Override
    public void run() {

        try {

            this.clientId = this.clientSocket.getInetAddress().getHostAddress();

            if( logger.isDebugEnabled() ){
                logger.debug( "{}, vtStart / {}", this.uid, this.clientId );
            }

            thisThread = Thread.currentThread();
            clientIn = new HttpStreamReader(clientSocket.getInputStream(), HTTP.BODY_BUFFER_SIZE);
            clientOut = new HttpStreamWriter(clientSocket.getOutputStream());

            while (true) {

                reqCounter++;
                this.rid = this.uid + '-' + reqCounter;

                //read-req-header
                HeaderLines requestHeaders = new HeaderLines(HTTP.INIT_HEADER_LINES);
                this.requestHeaders = requestHeaders;
                this.requestReported = false;
                this.currentMethod = null; // not the previous request's, should this one be refused early
                int bytesRead = clientIn.readHeaders(requestHeaders, HTTP.MAX_HEADER_LENGTH, MAX_LEADING_EMPTY_LINES);

                if (bytesRead == -1) {
                    // How every connection normally ends: the client closed it between requests.
                    logger.debug("{}, No headers received from client"
                            , rid
                    );
                    return;
                }

                if (this.upstream.getAndUpdate(u -> u == Upstream.ENDED ? u : Upstream.PREPARING) == Upstream.ENDED) return;

                // client hints for the embedding application's error-page renderer (e.g. locale)
                String acceptLanguage = requestHeaders.getHeaderValueAsString(HTTP.HEADER.ACCEPT_LANGUAGE);
                String cookieHeader = requestHeaders.getHeaderValueAsString(HTTP.HEADER.COOKIE);
                this.clientHints = new ClientHints(cookieHeader, acceptLanguage);

                // No header name set (see ReverseProxyServer.setIdentifierHeaderName): no identifier header is read.
                String identifierHeaderName = ReverseProxyServer.getIdentifierHeaderName();
                this.identifierHeader = identifierHeaderName == null ? null : requestHeaders.getHeaderValueAsString(
                        identifierHeaderName.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                // An explicit header (e.g. the oeOID extension) still wins - the self-loop
                // registration only fills in for the common case where forward-proxied HTTPS
                // traffic carries no header at all (see SelfLoopOwnerRegistry and the field
                // comment on selfLoopIdentifierHeader for why this is looked up here, not at accept time).
                if ((this.identifierHeader == null || this.identifierHeader.isBlank()) && !this.selfLoopChecked) {
                    this.selfLoopChecked = true;
                    // this.clientId (the accepted socket's peer IP) must match the IP the
                    // forward-proxy's own self-loop connection actually used - see
                    // SelfLoopOwnerRegistry's javadoc for why a bare port match isn't safe on its
                    // own (both proxy ports are reachable from the LAN, not just loopback).
                    Long selfLoopUserNo = SelfLoopOwnerRegistry.take(this.clientId, this.clientSocket.getPort());
                    this.selfLoopIdentifierHeader = selfLoopUserNo != null ? ReverseProxyServer.getIdentifierCodec().encode(selfLoopUserNo) : null;
                    logger.debug("{}, self-loop registry lookup: ip={}, port={}, userNo={}", rid, this.clientId, this.clientSocket.getPort(), selfLoopUserNo);
                }
                if ((this.identifierHeader == null || this.identifierHeader.isBlank()) && this.selfLoopIdentifierHeader != null) {
                    this.identifierHeader = this.selfLoopIdentifierHeader;
                }
                // Before the routes are looked up, so that a request without any can be monitored too.
                this.ownerIdentifier = ReverseProxyServer.resolveIdentifier(this.clientId, this.identifierHeader);

                // Whether any monitor tab is watching this owner — events are tagged by resolved
                // owner identifier, not raw client IP, so two accounts sharing an egress IP can't
                // see each other's live traffic in the monitor (see
                // ReverseProxyServer.resolveIdentifier()).
                this.monitored = HttpEventManager.getInstance().hasSubscriber(this.ownerIdentifier);

                try {
                    this.virtualHosts = ReverseProxyServer.getVirtualHosts(this.clientId, this.identifierHeader);
                } catch (NotFoundProxyVirtualHostsException e) {
                    if (!e.isNoneConfigured() || !DefaultRouting.isAvailable(this.clientSocket)) throw e;
                    this.virtualHosts = new VirtualHosts();
                }

                // Parse HTTP request
                HttpRequest httpRequest = requestHeaders.parseHttpRequest();

                // Enqueue REQ header HttpEvent after parsing so it can carry the body stream type.
                // It holds a snapshot copy of the headers as received, since the live object is
                // changed by the rewrite rules below and shared with this proxy thread.
                // Skipped entirely when no monitor tab is watching, same as the body relay classes.
                reportRequest(httpRequest.getHttpStream());
                // It is for this proxy only: a backend that sees it could act as this owner.
                if (identifierHeaderName != null) requestHeaders.removeHeadersNamed(identifierHeaderName);
                this.currentHost = httpRequest.getHost();
                this.currentMethod = httpRequest.getMethod();
                this.webSocketRequest = HttpStream.WEBSOCKET == httpRequest.getHttpStream();

                // A backend may take the other one (RFC 9112 3.2 wants a 400 too). Not a part of the
                // parsing, whose failure leaves no way to read the body before the connection ends.
                if (requestHeaders.countHeaders(HTTP.HEADER.HOST) > 1) throw new IllegalArgumentException("More than one Host header");

                if (logger.isDebugEnabled()) {
                    logger.debug("{}, {}, Request Headers\n{}"
                            , rid
                            , HttpStream.Flow.REQ
                            , requestHeaders
                    );
                    logger.debug("{}, {}, Request: {} {} {} (Host: {}, Body: {}, Connection: {}, ContentLength: {})"
                            , rid
                            , HttpStream.Flow.REQ
                            , httpRequest.getMethod()
                            , httpRequest.getPath()
                            , httpRequest.getVersion()
                            , httpRequest.getHost()
                            , httpRequest.getHttpStream()
                            , httpRequest.getConnection()
                            , httpRequest.getContentLength()
                    );
                }

                // Rewrite rules: the plan is decided once per request, here, before routing, so that
                // a mock answers even a name with no upstream at all.
                RewritePlan plan = Rewriting.plan(httpRequest);
                if (plan != null && plan.mocks() && !this.webSocketRequest) {
                    // No response is in flight: the previous one ended before this request was read.
                    // An upstream that closes its idle connection meanwhile would end the client's too,
                    // so one that may have to wait long is given up first.
                    if (serverSocket != null && (plan.delayMs() > 0 || httpRequest.hasBody())) {
                        socketGeneration.incrementAndGet(); // first, so its response thread leaves the client alone
                        forceCloseServerSocket();
                    }
                    Rewriting.askForBody(requestHeaders, httpRequest, clientOut);
                    if (Rewriting.mock(plan, httpRequest, clientIn, clientOut, this.ownerIdentifier, rid, this.monitored)) break;
                    if (!this.upstream.compareAndSet(Upstream.PREPARING, Upstream.IDLE)) {
                        // It ended meanwhile; the next request makes a new one.
                        socketGeneration.incrementAndGet();
                        forceCloseServerSocket();
                        this.upstream.set(Upstream.IDLE);
                    }
                    continue;
                }
                // Also before routing: a vhost's locations see the changed path.
                httpRequest = Rewriting.url(plan, requestHeaders, httpRequest, clientIn, clientOut, this.ownerIdentifier, rid, this.monitored);

                String vhostKey = HostNames.vhostKey(this.virtualHosts, httpRequest.getHost());
                VirtualPath virtualPath;
                DefaultRoute defaultRoute = null;
                if (vhostKey != null) {
                    virtualPath = getVirtualPath(rid, vhostKey, httpRequest.getPath());
                } else {
                    defaultRoute = DefaultRouting.resolve(this.clientSocket, httpRequest);
                    if (defaultRoute == null) {
                        throw new NotFoundVhostException(httpRequest.getHost(), httpRequest.getPath(), "Undefined vhost - " + httpRequest.getHost());
                    }
                    virtualPath = DefaultRouting.toVirtualPath(defaultRoute);
                }

                //browser > keep-alive > route > target server
                // A socket never moves between a vhost and the default route, even for one URL:
                // the two verify the upstream certificate differently.
                boolean targetChanged = preVirtualPath == null
                        || !preVirtualPath.getTarget().toString().equals(virtualPath.getTarget().toString())
                        || !Objects.equals(preDefaultRoute, defaultRoute);
                if (defaultRoute != null) {
                    // Nor between two names: the certificate was verified for one of them.
                    String name = HostNames.canonical(httpRequest.getHost());
                    targetChanged |= !name.equals(preDefaultRouteName);
                    preDefaultRouteName = name;
                } else if ("https".equals(virtualPath.getTarget().getProtocol())) {
                    // The same for two vhosts with one backend, which may tell its sites apart by SNI.
                    String name = HostNames.serverName(httpRequest.getHost());
                    targetChanged |= !Objects.equals(name, preServerName);
                    preServerName = name;
                }
                // Nor between a direct connection and a proxy's.
                InetSocketAddress proxy = defaultRoute != null ? defaultRoute.proxy() : proxyFor(rid, httpRequest.getHost(), virtualPath);
                targetChanged |= !Objects.equals(preProxy, proxy);
                preProxy = proxy;
                // An upload to edit is collected before anything is sent: a kept connection could reach
                // the upstream's idle limit meanwhile, a new one has only begun.
                targetChanged |= plan != null && plan.changesRequestBody() && httpRequest.hasBody();
                preVirtualPath = virtualPath;
                preDefaultRoute = defaultRoute;

                if (logger.isDebugEnabled()) {
                    logger.debug("{}, {}, targetChanged={}, targetServerSocket={}"
                            , rid
                            , HttpStream.Flow.REQ
                            , targetChanged
                            , serverSocket
                    );
                }

                //create socket - url matched
                boolean resendable = !httpRequest.hasBody() && !this.webSocketRequest
                        && !(plan != null && plan.changesRequestBody())
                        && ("GET".equals(httpRequest.getMethod()) || "HEAD".equals(httpRequest.getMethod()));
                // The response thread reads the plan for the response to this same request (set
                // before the request goes upstream, so before any response to it can arrive).
                this.rewritePlan = plan;
                // While no response thread may write to the client: the current one has no request.
                if (plan != null && plan.changesRequestBody() && !this.webSocketRequest) {
                    Rewriting.askForBody(requestHeaders, httpRequest, clientOut);
                }
                setAwaitingResponse(true);
                if (serverSocket == null || targetChanged
                        || !this.upstream.compareAndSet(Upstream.PREPARING, resendable ? Upstream.RESENDABLE : Upstream.IN_FLIGHT)) {
                    connect(rid, httpRequest, virtualPath, defaultRoute, proxy);
                }

                // A changed request writes its own headers and body; an upgrade's frames are relayed as they are.
                HttpStream.Connection rewritten = null;
                boolean unconditional = plan != null && Rewriting.dropConditions(plan, requestHeaders, httpRequest);
                try {
                    if (plan != null && (plan.changesRequest() || unconditional) && !this.webSocketRequest) {
                        rewritten = Rewriting.request(this.rewritePlan, requestHeaders, httpRequest, clientIn, serverOut, this.ownerIdentifier, rid, this.monitored);
                    } else {
                        Rewriting.applyToRequest(this.rewritePlan, requestHeaders, this.ownerIdentifier, rid, this.monitored);
                        //write-req-header
                        serverOut.writeHeaders(requestHeaders);
                    }
                } catch (IOException e) {
                    if (!replacesUpstream(true)) {
                        lingerAfterFailedUpload(httpRequest, e); // the answer comes meanwhile
                        if (!httpRequest.hasBody() || this.webSocketRequest) awaitAnswerAfterFailedSend(e);
                        throw e;
                    }
                }

                if (this.webSocketRequest) {
                    while (this.awaitingResponse && !this.stop) {
                        LockSupport.park();
                    }
                    if (!this.upgraded) {
                        // Refused: what follows on this connection is an ordinary request.
                        if (this.stop) break;
                        continue;
                    }
                }

                // Relay request body to server if exists (for an upgraded connection: its frames)
                HttpStream.Connection connection;
                try {
                    connection = rewritten != null ? rewritten
                            : RelayBody.relayRequestBody(this.ownerIdentifier, rid, HttpStream.Flow.REQ, httpRequest, clientIn, serverOut, this.monitored);
                } catch (IOException e) {
                    lingerAfterFailedUpload(httpRequest, e);
                    throw e;
                }
                if (connection == HttpStream.Connection.CLOSE) {
                    this.stop = true;
                }

                if (logger.isDebugEnabled()) {
                    logger.debug("{}, {}, stop={} or park"
                            , rid
                            , HttpStream.Flow.REQ
                            , this.stop
                    );
                }

                if (this.stop) {
                    if (this.upgraded) awaitUpstreamEnd();
                    break;
                }

                while (this.awaitingResponse && !this.stop) {
                    if (this.upstream.get() == Upstream.TO_REPLACE) {
                        logger.debug("{}, the kept upstream connection had ended; sending the request again on a new one", rid);
                        connect(rid, httpRequest, virtualPath, defaultRoute, proxy);
                        try {
                            serverOut.writeHeaders(requestHeaders); // as the rules left them
                        } catch (IOException e) {
                            awaitAnswerAfterFailedSend(e);
                            throw e;
                        }
                    } else {
                        LockSupport.park();
                    }
                }

                // PassResponseExecutor may have set stop=true (e.g. upstream read timeout) while
                // this thread was parked; honor it now instead of blocking on the next client read
                // with no one left to relay a response for the request already sent upstream.
                if (this.stop) {
                    break;
                }
            }
        } catch (BadGatewayException e) {
            logger.error("{}, {}, Upstream connection failed: {}"
                    , e.getRid()
                    , HttpStream.Flow.REQ
                    , e.getMessage()
                    , e
            );
            try {
                if (clientOut != null && claimErrorResponse()) {
                    answer(HtmlUtil.badGateway(e, this.clientHints), clientOut, false);
                    dropRequestBody();
                }
            } catch (IOException io) {
                logger.error("{}, Failed to write 502 response: {}", uid, io.getMessage(), io);
            }
        } catch (RewriteFailedException e) {
            // Before anything of this request went upstream.
            logger.warn("{}, {}", rid, e.getMessage());
            try {
                if (clientOut != null && claimErrorResponse()) {
                    Rewriting.fail(e, true, "HEAD".equalsIgnoreCase(this.currentMethod), clientOut, this.clientHints, this.ownerIdentifier, rid, this.monitored);
                }
            } catch (IOException io) {
                logger.error("{}, Failed to write 502 response: {}", uid, io.getMessage());
            }
        } catch (SocketTimeoutException e){
            if (awaitingResponse) logger.error( uid + ", " + e.getMessage());
            else logger.debug("{}, idle connection timed out: {}", uid, e.getMessage());
        } catch (SocketException e){
            if (!awaitingResponse || stop) {
                // Nothing in flight, or the connection was already being ended.
                logger.debug("{}, connection closed: {}", uid, e.getMessage());
            } else if( "Connection reset".equals(e.getMessage())
                    || "Socket closed".equals(e.getMessage())
            ) {
                logger.error( uid + ", " + e.getMessage());
            } else {
                logger.error( uid + ", " + e.getMessage(), e);
            }
        } catch (NotFoundVhostException e) {
            logger.warn("{}, {}", uid, e.getMessage());
            try {
                if (clientOut != null && claimErrorResponse()) {
                    answer(HtmlUtil.notFoundVhost(e.getRequestHost(), e.getRequestPath(), this.clientHints), clientOut, false);
                    dropRequestBody();
                }
            } catch (IOException io) {
                logger.error("{}, Failed to write not-found-vhost response: {}", uid, io.getMessage(), io);
            }
        } catch (MisdirectedRequestException e) {
            logger.warn("{}, {}", uid, e.getMessage());
            try {
                if (clientOut != null && claimErrorResponse()) {
                    answer(HtmlUtil.misdirectedRequest(e.getMessage()), clientOut, false);
                    dropRequestBody();
                }
            } catch (IOException io) {
                logger.error("{}, Failed to write 421 response: {}", uid, io.getMessage(), io);
            }
        } catch (SSLHandshakeException e) {
            // Only the client's handshake gets here (the upstream's is a BadGatewayException): a
            // connection the browser gave up, or a client that does not trust the CA. Not a fault here.
            logger.warn("{}, TLS handshake with the client failed: {}", uid, e.getMessage());
        } catch (IOException e) {
            if (stop) logger.debug("{}, connection closed: {}", uid, e.getMessage());
            else logger.error(uid + ", " + e.getMessage(), e);
        } catch (NotFoundProxyVirtualHostsException e) {
            logger.warn("{}, {}", uid, e.getMessage());
            try {
                if (clientOut != null && claimErrorResponse()) {
                    answer(HtmlUtil.noVhosts(this.clientId, this.identifierHeader, this.clientHints), clientOut, false);
                    dropRequestBody();
                }
            } catch (IOException io) {
                logger.error("{}, Failed to write no-vhosts response: {}", uid, io.getMessage(), io);
            }
        } catch (IllegalArgumentException e) {
            // Malformed request line, or ambiguous Content-Length/Transfer-Encoding framing
            // rejected by HeaderLines.validateFraming() to prevent request smuggling.
            logger.warn("{}, Rejected malformed/ambiguous request: {}", uid, e.getMessage());
            try {
                if (clientOut != null && claimErrorResponse()) {
                    answer(HtmlUtil.badRequest(e.getMessage()), clientOut, false);
                    dropRequestBody();
                }
            } catch (IOException io) {
                logger.error("{}, Failed to write 400 response: {}", uid, io.getMessage(), io);
            }
        } finally {
            VThreadExecutor.removeVirtualThread(Thread.currentThread());
            this.stop = true;
            closeAll();
        }


    }

    private void reportRequest(HttpStream httpStream) {
        if (!this.monitored || this.requestReported) return;
        this.requestReported = true;
        HttpEvent event = new HttpEvent(this.ownerIdentifier, this.rid, HttpEventType.REQ_HEADER);
        event.setHeaders(this.requestHeaders.copy());
        event.setHttpStream(httpStream);
        HttpEventManager.getInstance().enqueue(event);
    }

    /**
     * Sends a response the proxy made itself, for a caller that won {@link #claimErrorResponse()},
     * with the events an upstream's would have.
     *
     * @param responseReported a RES_HEADER already told of the upstream's response, which a rewrite
     *                         rule was still working on: this one is told of as what was sent instead
     */
    void answer(HtmlUtil.Page page, HttpStreamWriter out, boolean responseReported) throws IOException {
        boolean head = isHead();
        if (this.monitored) {
            // Not parsed again once reported: this may be the response thread, and the request's may
            // be changing the headers.
            HttpRequest request = this.requestReported ? null : receivedRequest();
            reportRequest(request == null ? HttpStream.NONE : request.getHttpStream());
            HttpEvent event = new HttpEvent(this.ownerIdentifier, this.rid,
                    responseReported ? HttpEventType.RES_REWRITE : HttpEventType.RES_HEADER);
            event.setHeaders(page.headers().copy());
            event.setHttpStream(HttpStream.CONTENT_LENGTH);
            RewritePlan plan = this.rewritePlan;
            if (responseReported && plan != null) event.setRules(plan.rules());
            HttpEventManager.getInstance().enqueue(event);
            if (!head) Rewriting.sentBody(this.ownerIdentifier, this.rid, HttpStream.Flow.RES, HttpEventType.RES_BODY, page.body());
        }
        page.writeTo(out, head);
    }

    /** Also for a request refused before it was parsed, which only the request thread's answers are for. */
    private boolean isHead() {
        String method = this.currentMethod;
        if (method != null) return "HEAD".equals(method);
        return this.requestHeaders.size() > 0 && this.requestHeaders.get(0).toString().startsWith("HEAD ");
    }

    /** The current request as its headers describe it, or null when they cannot be parsed. */
    private HttpRequest receivedRequest() {
        try {
            return this.requestHeaders.parseHttpRequest();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * Reads the body of a request that was answered without it: closing the connection with unread
     * data in it resets it, which can cost the client the answer. Given up when the client pauses or
     * takes too long; the answer is out already.
     */
    private void dropRequestBody() {
        HttpRequest request = receivedRequest();
        if (request == null || !request.hasBody() || this.webSocketRequest) return;
        long deadline = System.nanoTime() + DROP_BODY_MAX_MS * 1_000_000;
        OutputStream nowhere = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                write(null, 0, 1);
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                if (System.nanoTime() - deadline > 0) throw new IOException("the request body takes too long");
            }
        };
        try {
            clientSocket.setSoTimeout(DROP_BODY_IDLE_MS);
            RelayBody.relayRequestBody(this.ownerIdentifier, this.rid, HttpStream.Flow.REQ, request, clientIn, new HttpStreamWriter(nowhere), this.monitored);
        } catch (IOException | RuntimeException e) {
            logger.debug("{}, request body not read to its end: {}", rid, e.getMessage());
        }
    }

    /**
     * For a request whose body could not be sent on to its end, because the upstream ended the
     * connection: reads what the client still sends, so that the response thread's answer (the
     * upstream's own, or a 502) is not lost to a reset. How much is left is not known here, so it
     * ends with the client closing the connection or a pause.
     */
    private void lingerAfterFailedUpload(HttpRequest request, IOException failure) {
        if (!request.hasBody() || this.webSocketRequest
                || failure instanceof RewriteFailedException || failure instanceof SocketTimeoutException) return;
        long deadline = System.nanoTime() + DROP_BODY_MAX_MS * 1_000_000;
        byte[] buffer = new byte[HTTP.BODY_BUFFER_SIZE];
        try {
            do {
                clientSocket.setSoTimeout(DROP_BODY_IDLE_MS); // each time: a response sets it back
            } while (clientIn.read(buffer) != -1 && System.nanoTime() - deadline < 0);
        } catch (IOException | RuntimeException e) {
            logger.debug("{}, rest of the request body not read: {}", rid, e.getMessage());
        }
    }

    /**
     * For a request that could not be sent to the upstream: lets the response thread, which meets the
     * same broken connection, write its answer before this thread closes the client's.
     */
    private void awaitAnswerAfterFailedSend(IOException failure) {
        // Neither of these is the upstream's doing, so the response thread has nothing to tell.
        if (failure instanceof RewriteFailedException || failure instanceof SocketTimeoutException) return;
        long deadline = System.nanoTime() + FAILED_SEND_ANSWER_MS * 1_000_000;
        for (long left; this.awaitingResponse && !this.stop && (left = deadline - System.nanoTime()) > 0; ) {
            LockSupport.parkNanos(left);
        }
    }

    private void closeAll(){

        if( logger.isDebugEnabled() ){
            logger.debug( "{}, vtEnd & closeSocket, vtRes={}", this.uid, child != null ? child.getName() : "none" );
        }

        closeQuietly(serverIn, "serverIn");
        closeQuietly(serverOut, "serverOut");
        closeQuietly(serverSocket, "serverSocket");

        // As long as the client may be silent: it may still be taking the end of a long response.
        closeClient(this.readTimeout, clientIn, clientOut, clientSocket);

        serverIn = null;
        serverOut = null;
        serverSocket = null;

        clientIn = null;
        clientOut = null;
        clientSocket = null;
    }

    /**
     * Closes the client's connection properly, or without its TLS end when that takes longer than
     * {@code millis}: closing waits for a write in progress, and that for a client that may never read.
     */
    private void closeClient(long millis, Closeable... resources) {
        Thread closing = Thread.ofVirtual().start(() -> {
            for (Closeable resource : resources) closeQuietly(resource, "client");
        });
        try {
            closing.join(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        closeQuietly(this.clientConnection, "clientConnection"); // ends a write in progress
    }

    /**
     * Closes the upstream connection without waiting, which also ends a request still being sent to
     * it. Closing a TLS socket properly waits for a write in progress, and that for a peer that may
     * never read; with a linger time of 0 it does not.
     */
    void abortUpstream() {
        Socket server = this.serverSocket;
        if (server == null) return;
        try {
            server.setSoLinger(true, 0);
        } catch (SocketException e) {
            logger.debug("{}, {}", uid, e.getMessage()); // closed already
        }
        closeQuietly(server, "serverSocket");
    }

    /** Connects to the target of {@code httpRequest}, in place of the current upstream connection if any. */
    private void connect(String rid, HttpRequest httpRequest, VirtualPath virtualPath, DefaultRoute defaultRoute, InetSocketAddress proxy) throws IOException, BadGatewayException {

        // Bump the generation *before* tearing down the old socket, so a stale child
        // woken by forceCloseServerSocket() below immediately observes itself as
        // superseded via isCurrentGeneration() instead of racing the new socket's
        // (possibly slow, up to connectTimeout) setup.
        long myGeneration = socketGeneration.incrementAndGet();
        this.upstream.set(Upstream.IN_FLIGHT); // after the generation: the old child looks at both

        if (serverSocket != null) forceCloseServerSocket();

        if (defaultRoute != null) {
            this.serverReadTimeout = defaultRoute.readTimeoutMs() > 0 ? defaultRoute.readTimeoutMs() : this.readTimeout;
            serverSocket = createDefaultRouteSocket(rid, httpRequest, virtualPath, defaultRoute);
        } else {
            this.serverReadTimeout = this.readTimeout;
            serverSocket = createServerSocket(rid, httpRequest.getHost(), virtualPath, proxy);
        }
        // Before the response thread starts: whatever it meets from here on answers this request.
        setAwaitingResponse(true);
        serverIn = new HttpStreamReader(serverSocket.getInputStream(), HTTP.BODY_BUFFER_SIZE);
        serverOut = new HttpStreamWriter(serverSocket.getOutputStream());

        String tName = Thread.currentThread().getName();
        if( tName.endsWith("x0") ) tName = tName.substring(0, tName.length()-1) + reqCounter;

        // The number tells the threads of one request apart, which the registry needs.
        child = VThreadExecutor.run(new PassResponseExecutor(this, serverIn, clientOut, myGeneration), tName + "g" + myGeneration);
    }

    private void forceCloseServerSocket(){

        closeQuietly(serverIn, "previous serverIn");
        closeQuietly(serverOut, "previous serverOut");
        closeQuietly(serverSocket, "previous serverSocket");

        serverIn = null;
        serverOut = null;
        serverSocket = null;
    }

    private void closeQuietly(Closeable resource, String label) {
        if (resource == null) return;
        try {
            resource.close();
        } catch (Exception e) {
            logger.debug("Error closing {}: {}", label, e.getMessage());
        }
    }

    private VirtualPath getVirtualPath(String rid, String vhost, String uri) throws IOException {

        if( logger.isDebugEnabled() ){
            logger.debug( "{}, {}, Find virtual path, vhost={}, uri={}"
                    , rid
                    , HttpStream.Flow.REQ
                    , vhost
                    , uri
            );
        }

        List<VirtualPath> urls = virtualHosts.get(vhost);

        if( urls==null || urls.isEmpty()) throw new NotFoundVhostException(vhost, uri, "Undefined vhost - " + vhost);

        VirtualPath virtualPath = null;

        // A location names a path; the query has no part in choosing one.
        int query = uri.indexOf('?');
        String path = query < 0 ? uri : uri.substring(0, query);

        for (VirtualPath vu : urls) {
            boolean matched = PathMatcher.matches(vu.getPath(), path);

            if (matched) {
                virtualPath = vu;
                if (logger.isDebugEnabled()) {
                    logger.debug("{}, {}, Reserved path - {}, {}, {}, {}"
                            , rid
                            , HttpStream.Flow.REQ
                            , vhost
                            , vu.getPath()
                            , vu.getTarget()
                            , uri
                    );
                }
                break;
            }
        }

        if( virtualPath == null ) throw new NotFoundVhostException(vhost, uri, "Not found path - " + uri + " -- " + vhost);

        return virtualPath;
    }

    /** The proxy the application wants a virtual host's backend reached through, or null for none. */
    private static InetSocketAddress proxyFor(String rid, String vhost, VirtualPath virtualPath) throws BadGatewayException {
        UpstreamProxyResolver resolver = ReverseProxyServer.getUpstreamProxyResolver();
        if (resolver == null) return null;
        URL target = virtualPath.getTarget();
        try {
            return resolver.resolve(target.getHost(), portOf(target));
        } catch (RuntimeException e) {
            // Not connected to directly instead: the application may have wanted to prevent just that.
            throw new BadGatewayException(rid, vhost, target, virtualPath.getPath(), new IOException("UpstreamProxyResolver failed: " + e, e));
        }
    }

    private static int portOf(URL target) {
        return target.getPort() > 0 ? target.getPort() : "https".equals(target.getProtocol()) ? 443 : 80;
    }

    private Socket createDefaultRouteSocket(String rid, HttpRequest request, VirtualPath virtualPath, DefaultRoute route) throws IOException, BadGatewayException {

        String name = HostNames.canonical(request.getHost());
        if (route.proxy() != null) {
            try {
                Socket socket = SocketUtils.createHttps(name, route.connectHost(), route.port(),
                        this.connectTimeout, this.readTimeout, false, ReverseProxyServer.isInternalOnlyUpstream(), route.proxy());
                socket.setSoTimeout(this.serverReadTimeout);
                return socket;
            } catch (IOException e) {
                throw new BadGatewayException(rid, request.getHost(), virtualPath.getTarget(), virtualPath.getPath(), e);
            }
        }
        InetSocketAddress destination = new InetSocketAddress(route.connectHost(), route.port());
        if (DefaultRouting.isThisProxy(destination)) {
            throw new NotFoundVhostException(request.getHost(), request.getPath(), "Default route leads back to this proxy - " + request.getHost());
        }

        try {
            if (destination.isUnresolved()) throw new UnknownHostException(route.connectHost());
            // The address just checked, not the name: a second lookup could lead back here.
            Socket socket = SocketUtils.createHttps(name, destination.getAddress().getHostAddress(), route.port(),
                    this.connectTimeout, this.readTimeout, false, ReverseProxyServer.isInternalOnlyUpstream());
            socket.setSoTimeout(this.serverReadTimeout);
            return socket;
        } catch (IOException e) {
            throw new BadGatewayException(rid, request.getHost(), virtualPath.getTarget(), virtualPath.getPath(), e);
        }
    }

    /** Whether any address of {@code host} is this proxy: the connection may be made to each of them. */
    private static boolean leadsBackHere(String host, int port) {
        try {
            for (InetAddress address : InetAddress.getAllByName(host)) {
                if (DefaultRouting.isThisProxy(new InetSocketAddress(address, port))) return true;
            }
            return false;
        } catch (UnknownHostException e) {
            return false; // connecting reports it
        }
    }

    private Socket createServerSocket(String rid, String vhost, VirtualPath virtualPath, InetSocketAddress proxy) throws BadGatewayException {

        if( logger.isDebugEnabled() ){
            logger.debug( "{}, {}, Create socket, vhost={}, uri={}"
                    , rid
                    , HttpStream.Flow.REQ
                    , vhost
                    , virtualPath.getTarget()
            );
        }

        URL target = virtualPath.getTarget();

        // The request would come back with the same Host, match the same location and connect here
        // again, without end. Behind a proxy the address is not known (nor looked up) here.
        if (proxy == null && leadsBackHere(target.getHost(), portOf(target))) {
            throw new BadGatewayException(rid, vhost, target, virtualPath.getPath(),
                    new IOException("Backend " + target.getHost() + ":" + portOf(target) + " leads back to this proxy"));
        }

        try {
            if( "https".equals(target.getProtocol()) ){
                int port = portOf(target);
                if( logger.isDebugEnabled() ){
                    logger.debug("{}, {}, Create HTTPS {}:{} / {}"
                            , rid
                            , HttpStream.Flow.REQ
                            , target.getHost()
                            , port
                            , vhost
                    );
                }
                return SocketUtils.createHttps(HostNames.serverName(vhost), target.getHost(), port, this.connectTimeout, this.readTimeout, ReverseProxyServer.isTrustInternalCertEnabled(), ReverseProxyServer.isInternalOnlyUpstream(), proxy);
            } else {
                int port = portOf(target);
                if( logger.isDebugEnabled() ) logger.debug("{}, {}, Create HTTP {}:{} / {}"
                        , rid
                        , HttpStream.Flow.REQ
                        , target.getHost()
                        , port
                        , vhost
                );
                return SocketUtils.createHttp(target.getHost(), port, this.connectTimeout, this.readTimeout, ReverseProxyServer.isInternalOnlyUpstream(), proxy);
            }
        } catch (IOException e) {
            throw new BadGatewayException(rid, vhost, target, virtualPath.getPath(), e);
        }
    }

    /** Called by another thread: the sockets only, whose end this one's own closeAll() follows. */
    @Override
    public void stop() {
        this.stop = true;
        LockSupport.unpark(this.thisThread);
        abortUpstream();
        Socket client = this.clientSocket;
        Thread.ofVirtual().start(() -> closeClient(STOP_CLOSE_MS, client));
    }

    @Override
    public String getName() {
        if( this.thisThread==null ) return null;
        return thisThread.getName();
    }
}
