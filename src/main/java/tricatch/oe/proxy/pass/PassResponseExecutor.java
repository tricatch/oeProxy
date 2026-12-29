package tricatch.oe.proxy.pass;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tricatch.oe.proxy.exception.BadGatewayException;
import tricatch.oe.proxy.exception.GatewayTimeoutException;
import tricatch.oe.proxy.exception.RewriteFailedException;
import tricatch.oe.proxy.http.HTTP;
import tricatch.oe.proxy.http.io.*;
import tricatch.oe.proxy.event.HttpEvent;
import tricatch.oe.proxy.rewrite.RewritePlan;
import tricatch.oe.proxy.event.HttpEventManager;
import tricatch.oe.proxy.event.HttpEventType;
import tricatch.oe.proxy.server.VThreadExecutor;
import tricatch.oe.proxy.server.VirtualPath;
import tricatch.oe.proxy.spi.ClientHints;
import tricatch.oe.proxy.util.HtmlUtil;

import java.io.IOException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.concurrent.locks.LockSupport;

public class PassResponseExecutor implements Stopable {

    private static final Logger logger = LoggerFactory.getLogger(PassResponseExecutor.class);

    private PassRequestExecutor passRequestExecutor;
    private Thread thisThread = null;

    private HttpStreamWriter clientOut = null;
    private HttpStreamReader serverIn = null;

    // The generation this executor was spawned for (see PassRequestExecutor.socketGeneration).
    // If a target change starts a newer generation while this one is still blocked/running, it
    // must not write anything (error or otherwise) to the shared clientOut anymore.
    private final long socketGeneration;

    private String rid;
    // Whether a RES_HEADER event told of the current response.
    private boolean responseReported = false;
    // The request thread goes on without this one, on a new upstream connection.
    private boolean replaced = false;

    public PassResponseExecutor(PassRequestExecutor passRequestExecutor, HttpStreamReader serverIn, HttpStreamWriter clientOut, long socketGeneration){
        this.passRequestExecutor = passRequestExecutor;
        this.serverIn = serverIn;
        this.clientOut = clientOut;
        this.socketGeneration = socketGeneration;
        this.rid = passRequestExecutor.getUid();
    }

    private boolean isCurrentGeneration() {
        return passRequestExecutor.getSocketGeneration() == this.socketGeneration;
    }

    @Override
    public void run() {

        int bytesRead;
        boolean responseHeaderSent = false;
        boolean untilClose = false;
        boolean failed = false;

        try {

            this.thisThread = Thread.currentThread();

            if( logger.isDebugEnabled() ){
                logger.debug( "{}, vtStart", this.passRequestExecutor.getUid() );
            }

            while(true) {

                responseHeaderSent = false;
                responseReported = false;

                // Fresh buffer per response: queued HttpEvent serializes async; reusing one HeaderLines lets the next readHeaders(clear) wipe it first.
                HeaderLines responseHeaders = new HeaderLines(HTTP.INIT_HEADER_LINES);

                // Without an answer's first byte, a kept connection's end need not be an error.
                boolean data = awaitResponseStart();
                if (!(data && isCurrentGeneration() && passRequestExecutor.responseStarts())
                        && (endIfNoRequestIsWaiting() || leavesToReplace(true))) return;

                //read-res-header
                bytesRead = serverIn.readHeaders(responseHeaders, HTTP.MAX_HEADER_LENGTH);

                this.rid = this.passRequestExecutor.getRid();

                // Nobody to answer: a replaced target. Bytes written now would be taken for the
                // answer to the client's next request.
                if (endIfNoRequestIsWaiting()) return;

                if (bytesRead == -1) {
                    logger.warn("{}, No headers received from server"
                            , rid
                    );
                    writeBadGatewayIfPossible(null);
                    return;
                }

                //parse-res-header
                boolean isHeadRequest = "HEAD".equalsIgnoreCase(passRequestExecutor.getCurrentMethod());
                HttpResponse response = responseHeaders.parseHttpResponse(isHeadRequest);
                if (logger.isDebugEnabled()) {
                    logger.debug("{}, {}, Response Headers\n{}"
                            , rid
                            , HttpStream.Flow.RES
                            , responseHeaders
                    );
                    logger.debug("{}, {}, Response: {} {} {} (Body: {}, Connection: {}, ContentLength: {})"
                            , rid
                            , HttpStream.Flow.RES
                            , response.getVersion()
                            , response.getStatusCode()
                            , response.getStatusMessage()
                            , response.getBodyStream()
                            , response.getConnection()
                            , response.getContentLength()
                    );
                }

                // An interim response (100, 103, ...) is only passed on: it neither answers the request
                // nor releases the request thread. 101 is final for HTTP and handled below.
                int status = response.getStatusCode();
                if (status >= 100 && status < 200 && status != 101) {
                    clientOut.writeHeaders(responseHeaders);
                    continue;
                }

                // Only a WebSocket that was asked for may switch protocols. After any other 101 the
                // two sides would disagree on whether this connection still carries HTTP.
                boolean upgrade = status == 101;
                if (upgrade && !(passRequestExecutor.isWebSocketRequest() && response.getBodyStream() == HttpStream.WEBSOCKET)) {
                    logger.warn("{}, upstream switched protocols without a matching WebSocket request", rid);
                    writeBadGatewayIfPossible(null);
                    return;
                }

                // Enqueue RES header HttpEvent — tagged by resolved owner identifier, not raw
                // client IP, so two accounts sharing an egress IP can't see each other's live
                // traffic in the monitor (see ReverseProxyServer.resolveIdentifier()). Skipped
                // entirely when no monitor tab is watching this owner, same as the body relay
                // classes.
                String ownerIdentifier = this.passRequestExecutor.getOwnerIdentifier();
                boolean monitored = this.passRequestExecutor.isMonitored();
                if (monitored) {
                    HttpEvent resHeaderEvent = new HttpEvent(ownerIdentifier, this.rid, HttpEventType.RES_HEADER);
                    // Snapshot copy: this thread keeps using the live headers (writeHeaders below).
                    resHeaderEvent.setHeaders(responseHeaders.copy());
                    resHeaderEvent.setHttpStream(response.getBodyStream());
                    HttpEventManager.getInstance().enqueue(resHeaderEvent);
                    responseReported = true;
                }

                //write-res-header
                if (!isCurrentGeneration()) {
                    // A target change already spawned a newer PassResponseExecutor for this
                    // connection; writing this (now-orphaned) response would race that one's
                    // writes on the shared clientOut. Abandon quietly instead.
                    if (logger.isDebugEnabled()) {
                        logger.debug("{}, superseded by a newer target change; discarding response", rid);
                    }
                    return;
                }

                if (!upgrade) {
                    passRequestExecutor.restoreConfiguredSoTimeout();
                }
                untilClose = response.getBodyStream() == HttpStream.UNTIL_CLOSE;

                // Rewrite rules for this request's response (never a WebSocket upgrade's 101).
                RewritePlan rewritePlan = upgrade ? null : passRequestExecutor.getRewritePlan();
                HttpStream.Connection connection;
                if (rewritePlan != null && rewritePlan.changesResponse()) {
                    // A body to edit is read first: until something was written, a failure is answered.
                    long before = clientOut.getWrittenBytes();
                    try {
                        connection = Rewriting.respond(rewritePlan, responseHeaders, response, isHeadRequest, serverIn, clientOut,
                                responseTimeouts(),
                                ownerIdentifier, rid, monitored);
                    } finally {
                        responseHeaderSent = clientOut.getWrittenBytes() != before;
                    }
                } else {
                    clientOut.writeHeaders(responseHeaders);
                    responseHeaderSent = true;

                    if (upgrade) {
                        passRequestExecutor.startWebSocket();
                        RelayBody.relayResponseBody(ownerIdentifier, rid, HttpStream.Flow.RES, response, serverIn, clientOut, monitored);
                        passRequestExecutor.endWebSocketFromUpstream();
                        return;
                    }

                    // Relay response body to client
                    passRequestExecutor.responseBodyBegins();
                    connection = RelayBody.relayResponseBody(ownerIdentifier, rid, HttpStream.Flow.RES, response, serverIn, clientOut, monitored);
                }
                if (connection == HttpStream.Connection.CLOSE) {
                    passRequestExecutor.setStop(true);
                }

                boolean closing = passRequestExecutor.isStop() || response.shouldCloseConnection();
                // stop first: the request thread may read both as soon as awaitingResponse turns false.
                if (closing) passRequestExecutor.setStop(true);
                // Before the end is told: the request thread may put another connection in place then.
                else passRequestExecutor.setServerSoTimeout(passRequestExecutor.getServerReadTimeout());
                passRequestExecutor.responseEnded();
                if (closing) {
                    if (untilClose) passRequestExecutor.endClientOutput();
                    break;
                }

                LockSupport.unpark(this.passRequestExecutor.getThread());
            }

        } catch (RewriteFailedException e) {
            failed = true;
            // Before anything of the response went to the client; the connections end here.
            logger.warn("{}, {}", this.rid, e.getMessage());
            if (!isCurrentGeneration() || !passRequestExecutor.claimErrorResponse()) return;
            try {
                Rewriting.fail(e, false, false, clientOut, passRequestExecutor.getClientHints(),
                        passRequestExecutor.getOwnerIdentifier(), this.rid, passRequestExecutor.isMonitored());
            } catch (IOException io) {
                logger.error("{}, Failed to write 502 response: {}", this.rid, io.getMessage());
            }
        } catch (SocketTimeoutException e) {
            // Not sent again when it was sent: the upstream may be working on it.
            if (endIfNoRequestIsWaiting() || leavesToReplace(false)) return;
            failed = true;
            logger.error(this.passRequestExecutor.getUid() + ", " + e.getMessage());
            if (!responseHeaderSent) writeGatewayTimeoutIfPossible();
            else if (untilClose) passRequestExecutor.abortClient();
        } catch (SocketException e){
            if (endIfNoRequestIsWaiting() || leavesToReplace(true) || isBeingStopped(e)) return;
            failed = true;
            if (responseHeaderSent) {
                // Usually the client left in the middle of the body.
                logger.debug("{}, relay ended: {}", this.passRequestExecutor.getUid(), e.getMessage());
            } else if( "Connection reset".equals(e.getMessage())
                || "Socket closed".equals(e.getMessage())
            ) {
                logger.error(this.passRequestExecutor.getUid() + ", " + e.getMessage());
            } else {
                logger.error( this.passRequestExecutor.getUid() + ", " + e.getMessage(), e);
            }
            if (!responseHeaderSent) writeBadGatewayIfPossible(e);
            else if (untilClose) passRequestExecutor.abortClient();
        } catch (IOException e) {
            if (endIfNoRequestIsWaiting() || leavesToReplace(true) || isBeingStopped(e)) return;
            failed = true;
            logger.error( this.passRequestExecutor.getUid() + ", " + e.getMessage(), e);
            if (!responseHeaderSent) writeBadGatewayIfPossible(e);
            else if (untilClose) passRequestExecutor.abortClient();
        } catch (IllegalArgumentException e) {
            failed = true;
            // Malformed response line, or ambiguous Content-Length/Transfer-Encoding framing
            // rejected by HeaderLines.validateFraming() to prevent response smuggling.
            logger.warn("{}, Rejected malformed/ambiguous response: {}", this.passRequestExecutor.getUid(), e.getMessage());
            if (!responseHeaderSent) writeBadGatewayIfPossible(new IOException("The backend's response cannot be relayed: " + e.getMessage(), e));
        } finally {

            VThreadExecutor.removeVirtualThread(Thread.currentThread());

            if( logger.isDebugEnabled() ){
                logger.debug( "{}, vtEnd", this.passRequestExecutor.getUid() );
            }
            // By generation, not by getChildThread(): that still names this thread while its
            // replacement is connecting, and not yet while this one is only just being started.
            if (!replaced && isCurrentGeneration()) {
                passRequestExecutor.setStop(true);
                LockSupport.unpark(this.passRequestExecutor.getThread());
                // The request may still be being sent, to an upstream that has stopped reading it.
                if (failed) passRequestExecutor.abortUpstream();
            }
        }

    }

    /**
     * Waits for the first byte of the next response, with the read timeout counted from when the
     * request was last being sent - see PassRequestExecutor.remainingResponseWait().
     *
     * @return false when the connection ended instead
     */
    private boolean awaitResponseStart() throws IOException {
        boolean shortened = false;
        boolean data;
        while (true) {
            try {
                data = serverIn.awaitData();
                break;
            } catch (SocketTimeoutException e) {
                int left = isCurrentGeneration() ? passRequestExecutor.remainingResponseWait() : 0;
                if (left == 0) throw e;
                passRequestExecutor.setServerSoTimeout(left);
                shortened = true;
            }
        }
        if (shortened && data) passRequestExecutor.setServerSoTimeout(passRequestExecutor.getServerReadTimeout());
        return data;
    }

    /** The connection is ended from this side already, so its error is no news. */
    private boolean isBeingStopped(IOException e) {
        if (!passRequestExecutor.isStop()) return false;
        logger.debug("{}, connection closed: {}", this.rid, e.getMessage());
        return true;
    }

    private Rewriting.Timeouts responseTimeouts() {
        return new Rewriting.Timeouts() {
            @Override
            public void bodyBegins() throws IOException {
                passRequestExecutor.responseBodyBegins();
            }

            @Override
            public void set(int millis) throws IOException {
                passRequestExecutor.setServerSoTimeout(millis);
            }
        };
    }

    /** Whether the request thread goes on with a new connection, now that this one ended. */
    private boolean leavesToReplace(boolean sent) {
        replaced = isCurrentGeneration() && passRequestExecutor.replacesUpstream(sent);
        return replaced;
    }

    /**
     * Ends this thread's part when no request is waiting on its upstream connection.
     * @return true when there is nothing left to relay or report
     */
    private boolean endIfNoRequestIsWaiting() {
        if (!isCurrentGeneration()) return true; // superseded: the client belongs to the newer generation
        // An idle connection's end: a close, a timeout, or an unsolicited 408.
        if (!passRequestExecutor.endsIdle()) return false;
        logger.debug("{}, upstream ended an idle connection", this.rid);
        passRequestExecutor.closeIdleClient();
        return true;
    }

    // Called when the upstream connection fails/times out before any response headers were
    // forwarded to the client for the in-flight request, so the client would otherwise be left
    // waiting forever (see PassRequestExecutor's park loop, which only reads the client's next
    // request after this thread has already given up reading further responses).
    private void writeGatewayTimeoutIfPossible() {
        if (!isCurrentGeneration()) return;
        VirtualPath vp = passRequestExecutor.getCurrentVirtualPath();
        if (clientOut == null || vp == null || !passRequestExecutor.claimErrorResponse()) return;
        try {
            GatewayTimeoutException ex = new GatewayTimeoutException(
                    this.rid, passRequestExecutor.getCurrentHost(), vp.getTarget(), vp.getPath());
            passRequestExecutor.answer(HtmlUtil.gatewayTimeout(ex, passRequestExecutor.getClientHints()), clientOut, responseReported);
        } catch (IOException io) {
            // Best-effort courtesy write to a client that may already be gone (e.g. it gave up
            // and disconnected around the same time the upstream timed out) - the stack trace
            // adds nothing since there's no one left to receive the response either way.
            logger.error("{}, Failed to write 504 response: {}", this.rid, io.getMessage());
        }
    }

    private void writeBadGatewayIfPossible(Exception cause) {
        if (!isCurrentGeneration()) return;
        VirtualPath vp = passRequestExecutor.getCurrentVirtualPath();
        if (clientOut == null || vp == null || !passRequestExecutor.claimErrorResponse()) return;
        try {
            IOException ioCause = cause instanceof IOException ? (IOException) cause : null;
            BadGatewayException ex = new BadGatewayException(
                    this.rid, passRequestExecutor.getCurrentHost(), vp.getTarget(), vp.getPath(), ioCause);
            passRequestExecutor.answer(HtmlUtil.badGateway(ex, passRequestExecutor.getClientHints()), clientOut, responseReported);
        } catch (IOException io) {
            // Same best-effort rationale as writeGatewayTimeoutIfPossible() above.
            logger.error("{}, Failed to write 502 response: {}", this.rid, io.getMessage());
        }
    }

    @Override
    public void stop() {

    }

    @Override
    public String getName() {
        if( this.thisThread==null ) return null;
        return thisThread.getName();
    }
}
