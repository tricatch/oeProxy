package tricatch.oe.proxy.pass;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import tricatch.oe.proxy.util.HtmlUtil;
import tricatch.oe.proxy.spi.ClientHints;
import tricatch.oe.proxy.exception.RewriteFailedException;
import tricatch.oe.proxy.ReverseProxyServer;
import tricatch.oe.proxy.event.HttpEvent;
import tricatch.oe.proxy.event.HttpEventManager;
import tricatch.oe.proxy.event.HttpEventType;
import tricatch.oe.proxy.http.HTTP;
import tricatch.oe.proxy.http.io.ByteBuffer;
import tricatch.oe.proxy.http.io.HeaderLines;
import tricatch.oe.proxy.http.io.HttpRequest;
import tricatch.oe.proxy.http.io.HttpResponse;
import tricatch.oe.proxy.http.io.HttpStream;
import tricatch.oe.proxy.http.io.HttpStreamReader;
import tricatch.oe.proxy.http.io.HttpStreamWriter;
import tricatch.oe.proxy.rewrite.HeaderOp;
import tricatch.oe.proxy.rewrite.RewritePlan;
import tricatch.oe.proxy.rewrite.RewriteRule;
import tricatch.oe.proxy.rewrite.RewriteRules;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

/**
 * Applies the rewrite rules ({@link RewriteRules}) to a relayed exchange: the request in
 * {@link PassRequestExecutor}, the response in {@link PassResponseExecutor}.
 *
 * <p>A changed body is sent with its own {@code Content-Length}. A body to edit is first read
 * whole (its framing as received, up to about {@link RewriteRules#MAX_BODY}); one that turns out
 * larger is sent on as received from where the reading stopped, with the headers as they were
 * going to be. When the whole body is replaced, the original one is still read to its end (and
 * dropped), so the keep-alive connection stays in step.
 */
final class Rewriting {

    private static final Logger logger = LoggerFactory.getLogger(Rewriting.class);

    private static final Map<Integer, String> REASONS = Map.ofEntries(
            Map.entry(200, "OK"), Map.entry(201, "Created"), Map.entry(202, "Accepted"), Map.entry(204, "No Content"),
            Map.entry(301, "Moved Permanently"), Map.entry(302, "Found"), Map.entry(303, "See Other"),
            Map.entry(304, "Not Modified"), Map.entry(307, "Temporary Redirect"), Map.entry(308, "Permanent Redirect"),
            Map.entry(400, "Bad Request"), Map.entry(401, "Unauthorized"), Map.entry(403, "Forbidden"),
            Map.entry(404, "Not Found"), Map.entry(405, "Method Not Allowed"), Map.entry(409, "Conflict"),
            Map.entry(410, "Gone"), Map.entry(415, "Unsupported Media Type"), Map.entry(422, "Unprocessable Content"),
            Map.entry(429, "Too Many Requests"), Map.entry(500, "Internal Server Error"), Map.entry(501, "Not Implemented"),
            Map.entry(502, "Bad Gateway"), Map.entry(503, "Service Unavailable"), Map.entry(504, "Gateway Timeout"));

    /** The raw (framed) bytes read at most before giving up editing: the body plus room for chunk lines. */
    private static final long MAX_RAW = RewriteRules.MAX_BODY + RewriteRules.MAX_BODY / 4;

    /** What a proxy that edits a response body asks for: the encodings it can undo. */
    private static final String ACCEPT_ENCODING = "Accept-Encoding: gzip, deflate";

    /** How long the rest of a response body that is not sent on is read, before its connection is given up. */
    private static final int DROP_RESPONSE_MS = 2000;

    private static final byte[] CONTINUE = "HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.US_ASCII);

    /** The headers a 304 answers. */
    private static final List<String> CONDITIONS = List.of("If-None-Match", "If-Modified-Since");

    /** The headers a 206 answers. */
    private static final List<String> RANGES = List.of("Range", "If-Range");

    private Rewriting() {}

    /** What the rules in force change for this request, or null. */
    static RewritePlan plan(HttpRequest request) {
        RewriteRules rules = ReverseProxyServer.getRewriteRules();
        if (rules.isEmpty()) return null;
        return rules.plan(HostNames.serverName(request.getHost()), request.getMethod(), request.getPath());
    }

    /**
     * Changes the request's path and query as {@code plan} says, in {@code headers}' request line and
     * in the returned request, which is the one to route. A target that is not a path ({@code *}) stays.
     *
     * @throws RewriteFailedException when a rule makes no usable URL; the request's body is read by then
     */
    static HttpRequest url(RewritePlan plan, HeaderLines headers, HttpRequest request, HttpStreamReader in, HttpStreamWriter clientOut,
                           String owner, String rid, boolean monitored) throws IOException {
        if (plan == null || !plan.changesUrl() || !request.getPath().startsWith("/")) return request;
        String from = lossless(request.getPath(), headers.get(0));
        String to;
        try {
            to = plan.applyUrl(from);
        } catch (RuntimeException | StackOverflowError e) {
            to = "";
        }
        if (to.equals(from)) return request;
        if (!to.startsWith("/")) {
            // Read to its end, or closing the connection could cost the client the answer.
            if (request.getHttpStream() != HttpStream.WEBSOCKET) {
                askForBody(headers, request, clientOut);
                RelayBody.relayRequestBody(owner, rid, HttpStream.Flow.REQ, request, in,
                        new HttpStreamWriter(OutputStream.nullOutputStream()), monitored);
            }
            throw new RewriteFailedException(RewriteRules.N_URL_FAILED, plan.rules());
        }
        headers.set(0, new ByteBuffer((request.getMethod() + " " + to + " " + request.getVersion()).getBytes(StandardCharsets.US_ASCII)));
        return request.withPath(to);
    }

    /** The target as text a rule can change: with bytes that are not UTF-8, which the path lost, percent-encoded. */
    private static String lossless(String path, ByteBuffer requestLine) {
        if (path.indexOf('\uFFFD') < 0) return path;
        String line = new String(requestLine.getBuffer(), 0, requestLine.getLength(), StandardCharsets.ISO_8859_1);
        StringBuilder target = new StringBuilder();
        for (char c : line.substring(line.indexOf(' ') + 1, line.lastIndexOf(' ')).toCharArray()) {
            if (c < 0x80) target.append(c);
            else target.append(String.format("%%%02X", (int) c));
        }
        return target.toString();
    }

    /**
     * Tells a client that waits for "100 Continue" to send its body, before the proxy reads it with
     * no upstream to say so. The request no longer asks for one afterwards.
     */
    static void askForBody(HeaderLines headers, HttpRequest request, HttpStreamWriter clientOut) throws IOException {
        String expect = headers.getHeaderValueAsString("Expect".getBytes(StandardCharsets.US_ASCII));
        if (expect == null || !request.hasBody()) return;
        headers.removeHeadersNamed("Expect");
        if (!expect.trim().equalsIgnoreCase("100-continue") || !"HTTP/1.1".equals(request.getVersion())) return;
        clientOut.write(CONTINUE);
        clientOut.flush();
    }

    /**
     * Answers with the 502 for a rule that cannot work; the client connection has to end after it.
     *
     * @param mocked the request never went upstream
     */
    static void fail(RewriteFailedException e, boolean mocked, boolean head, HttpStreamWriter out, ClientHints hints,
                     String owner, String rid, boolean monitored) throws IOException {
        byte[] body = HtmlUtil.rewriteFailedPage(e, hints).getBytes(StandardCharsets.UTF_8);
        HeaderLines headers = new HeaderLines(4);
        headers.add(new ByteBuffer(("HTTP/1.1 502 " + REASONS.get(502)).getBytes(StandardCharsets.US_ASCII)));
        headers.setHeaderLine("Content-Type: text/html; charset=utf-8");
        headers.setHeaderLine("Connection: close");
        headers.setHeaderLine("Content-Length: " + body.length);
        if (monitored) {
            HttpEvent event = new HttpEvent(owner, rid, HttpEventType.RES_REWRITE);
            event.setHeaders(headers.copy());
            event.setRules(e.getRules());
            event.setNote(e.getCode());
            event.setMocked(mocked);
            HttpEventManager.getInstance().enqueue(event);
        }
        out.writeHeaders(headers);
        if (!head) out.write(body, 0, body.length);
        out.flush();
        if (!head && monitored) sentBody(owner, rid, HttpStream.Flow.RES, HttpEventType.RES_BODY, body);
    }

    static void sentBody(String owner, String rid, HttpStream.Flow flow, HttpEventType type, byte[] body) {
        MonitorBodyCollector collector = new MonitorBodyCollector();
        collector.add(body, 0, body.length);
        sentBody(owner, rid, flow, type, collector);
    }

    private static void sentBody(String owner, String rid, HttpStream.Flow flow, HttpEventType type, MonitorBodyCollector collector) {
        HttpEvent event = new HttpEvent(owner, rid, type);
        event.setBody(collector.toEventBody(flow));
        event.setHttpStream(HttpStream.CONTENT_LENGTH);
        HttpEventManager.getInstance().enqueue(event);
    }

    /**
     * Changes the request headers as {@code plan} says, for a request whose body is relayed as it
     * is (a WebSocket upgrade). {@link #request} does the rest.
     */
    static void applyToRequest(RewritePlan plan, HeaderLines headers, String owner, String rid, boolean monitored) {
        if (plan == null || !plan.changesRequest()) return;
        requestHeaders(plan, headers);
        if (monitored) rewriteEvent(owner, rid, HttpEventType.REQ_REWRITE, headers, plan, null);
    }

    /**
     * Makes a conditional GET or HEAD unconditional when {@code plan} changes the response: a 304
     * would have the browser show its cached copy, which the rules did not change. Other methods
     * keep their conditions, which guard a change there. When the body is replaced, a part of it is
     * not asked for either: its Content-Range would not fit the rule's body. When it is edited, the
     * range stays, for a video or a download under the rule's path; such a part is not edited.
     *
     * @return whether a header was removed
     */
    static boolean dropConditions(RewritePlan plan, HeaderLines headers, HttpRequest request) {
        if (request.getHttpStream() == HttpStream.WEBSOCKET || !("GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod()))) return false;
        if (plan.status() == null && plan.responseHeaders().isEmpty() && !plan.changesResponseBody()) return false;
        boolean dropped = drop(headers, CONDITIONS);
        if (plan.responseWhole() != null) dropped |= drop(headers, RANGES);
        return dropped;
    }

    private static boolean drop(HeaderLines headers, List<String> names) {
        boolean dropped = false;
        for (String name : names) {
            if (!headers.hasHeader(name.getBytes(StandardCharsets.US_ASCII))) continue;
            headers.removeHeadersNamed(name);
            dropped = true;
        }
        return dropped;
    }

    /**
     * Keeps a changed response out of caches: the browser would go on using it once the rule is off.
     * Before the rules' own headers, so that a rule can still set these. The upstream's validators
     * stay, for a download that goes on later or an application that reads them, unless the body is
     * changed; see {@link #dropValidators}.
     */
    private static void preventCaching(HeaderLines headers) {
        headers.removeHeadersNamed("Expires");
        headers.setHeaderLine("Cache-Control: no-store");
    }

    /** Removes the upstream's validators, which do not describe a changed body; those a rule sets stay. */
    private static void dropValidators(HeaderLines headers, List<HeaderOp> ops) {
        for (String name : List.of("ETag", "Last-Modified")) {
            if (!setsHeader(ops, name)) headers.removeHeadersNamed(name);
        }
    }

    private static String encoding(HeaderLines headers) {
        return headers.getHeaderValueAsString("Content-Encoding".getBytes(StandardCharsets.US_ASCII));
    }

    /** For a body sent as received although a rule was to edit it: names its encoding again if the rule removed that. */
    private static void keepEncoding(HeaderLines headers, String encoding) {
        if (encoding != null && encoding(headers) == null) headers.setHeaderLine("Content-Encoding: " + encoding);
    }

    private static String contentType(HeaderLines headers) {
        return headers.getHeaderValueAsString(HTTP.HEADER.CONTENT_TYPE);
    }

    private static void requestHeaders(RewritePlan plan, HeaderLines headers) {
        // Asked before the rule's own headers, so that a rule can still set it.
        if (plan.editsResponseBody() && headers.hasHeader("Accept-Encoding".getBytes(StandardCharsets.US_ASCII))) {
            headers.setHeaderLine(ACCEPT_ENCODING);
        }
        plan.applyRequestHeaders(headers);
    }

    /**
     * Sends the request headers and body upstream with {@code plan}'s changes, in place of writing
     * {@code headers} and relaying the body as they are.
     *
     * @return how the client connection continues
     */
    static HttpStream.Connection request(RewritePlan plan, HeaderLines headers, HttpRequest request,
                                         HttpStreamReader in, HttpStreamWriter out,
                                         String owner, String rid, boolean monitored) throws IOException {
        // How the body comes, whatever a rule says about it.
        String encoding = encoding(headers), type = contentType(headers);
        requestHeaders(plan, headers);
        Relay relay = (sink, shown) -> RelayBody.relayRequestBody(owner, rid, HttpStream.Flow.REQ, request, in, sink, shown);
        if (!plan.changesRequestBody()) {
            if (monitored) rewriteEvent(owner, rid, HttpEventType.REQ_REWRITE, headers, plan, null);
            out.writeHeaders(headers);
            return RelayBody.relayRequestBody(owner, rid, HttpStream.Flow.REQ, request, in, out, monitored);
        }
        Message message = new Message(HttpStream.Flow.REQ, headers, request.hasBody() ? request.getHttpStream() : HttpStream.NONE,
                request.getContentLength(), encoding, type, plan.requestWhole(), plan.requestReplace(), plan.requestHeaders(),
                owner, rid, plan, monitored, HttpEventType.REQ_REWRITE, HttpEventType.REQ_BODY);
        // The body is read before the headers go out; see askForBody.
        if (message.hasBody) headers.removeHeadersNamed("Expect");
        // Read to its end, however long the upload takes, so the client's connection stays in step.
        return message.send(out, relay, () -> relay.relay(new HttpStreamWriter(OutputStream.nullOutputStream()), false));
    }

    /**
     * Writes the response with {@code plan}'s changes in place of writing {@code headers} and
     * relaying the body as they are.
     *
     * @param upstreamTimeouts how long the upstream may pause while its body is read
     * @return how the upstream connection continues
     */
    static HttpStream.Connection respond(RewritePlan plan, HeaderLines headers, HttpResponse response, boolean head,
                                         HttpStreamReader in, HttpStreamWriter out, Timeouts upstreamTimeouts,
                                         String owner, String rid, boolean monitored) throws IOException {
        // The upstream's own type and encoding, before the rules change them.
        boolean events = isEventStream(headers);
        String encoding = encoding(headers), type = contentType(headers);
        pause(plan);
        int status = response.getStatusCode();
        if (plan.status() != null && plan.status() != status) {
            status = plan.status();
            setStatus(headers, response.getVersion(), status);
        }
        boolean partial = response.getStatusCode() == 206 && plan.editsResponseBody();
        // Not for a delay alone, which leaves the response as it is.
        if (plan.status() != null || !plan.responseHeaders().isEmpty() || plan.changesResponseBody()) preventCaching(headers);
        plan.applyResponseHeaders(headers);

        boolean bodyAllowed = !head && status != 204 && status != 304;
        HttpStream stream = response.getBodyStream();
        boolean upstreamBody = stream != HttpStream.NONE && stream != HttpStream.NULL;
        Relay relay = (sink, shown) -> RelayBody.relayResponseBody(owner, rid, HttpStream.Flow.RES, response, in, sink, shown);
        // An event stream may never end, and an edit needs its end; a body replaced as a whole does not.
        String note = !bodyAllowed || !upstreamBody ? null
                : partial ? RewriteRules.N_BODY_PARTIAL
                : events && plan.editsResponseBody() ? RewriteRules.N_BODY_STREAM : null;

        if (bodyAllowed && !upstreamBody) {
            // A status changed from 204/304 to one with a body: say that it is empty, or the client
            // would read until the connection closes, or wait for what the headers still promise.
            headers.removeHeadersNamed("Transfer-Encoding");
            headers.setHeaderLine("Content-Length: 0");
        } else if (head && plan.changesResponseBody() && !(plan.editsResponseBody() && isSentAsReceived(response, events, encoding))) {
            // A GET would get the changed body, whose length is not known here.
            dropValidators(headers, plan.responseHeaders());
            headers.removeHeadersNamed("Content-Length");
            if (!setsHeader(plan.responseHeaders(), "Content-Encoding")) headers.removeHeadersNamed("Content-Encoding");
        }

        // A status changed to one without a body drops the upstream's, as a whole body does.
        boolean dropUpstream = upstreamBody && (!bodyAllowed || plan.responseWhole() != null);
        // One without an end in sight is not read at all; its connection cannot be used again.
        boolean endless = events || stream == HttpStream.UNTIL_CLOSE;
        if (dropUpstream && endless) headers.setHeaderLine("Connection: close");
        Drop drop = () -> endless ? HttpStream.Connection.CLOSE : dropResponse(relay, upstreamTimeouts, rid);

        if (bodyAllowed && plan.changesResponseBody() && note == null) {
            Message message = new Message(HttpStream.Flow.RES, headers, upstreamBody ? stream : HttpStream.NONE,
                    response.getContentLength(), encoding, type, plan.responseWhole(), plan.responseReplace(), plan.responseHeaders(),
                    owner, rid, plan, monitored, HttpEventType.RES_REWRITE, HttpEventType.RES_BODY);
            message.timeouts = upstreamTimeouts;
            return message.send(out, relay, drop);
        }

        if (dropUpstream) {
            headers.removeHeadersNamed("Content-Length");
            headers.removeHeadersNamed("Transfer-Encoding");
        }
        if (note != null) keepEncoding(headers, encoding);
        if (monitored) rewriteEvent(owner, rid, HttpEventType.RES_REWRITE, headers, plan, note);
        out.writeHeaders(headers);
        // The upstream's headers promised a body, which the monitor would wait for.
        if (dropUpstream && monitored) sentBody(owner, rid, HttpStream.Flow.RES, HttpEventType.RES_BODY, new byte[0]);
        if (!dropUpstream) {
            upstreamTimeouts.bodyBegins();
            return RelayBody.relayResponseBody(owner, rid, HttpStream.Flow.RES, response, in, out, monitored);
        }
        return drop.drop();
    }

    /** Whether the headers alone tell that a body to edit would be sent as it is. */
    private static boolean isSentAsReceived(HttpResponse response, boolean events, String encoding) {
        return events || response.getStatusCode() == 206 || !decodable(encoding)
                || (response.getContentLength() != null && response.getContentLength() > RewriteRules.MAX_BODY);
    }

    private static boolean isEventStream(HeaderLines headers) {
        String type = contentType(headers);
        return type != null && type.split(";", 2)[0].trim().equalsIgnoreCase("text/event-stream");
    }

    /**
     * Reads a response body that is not sent on to its end, so the keep-alive connection stays in
     * step. The client has its whole response by then, but its next request waits for this: a body
     * that takes too long costs the connection instead.
     */
    private static HttpStream.Connection dropResponse(Relay relay, Timeouts timeouts, String rid) {
        long deadline = System.nanoTime() + DROP_RESPONSE_MS * 1_000_000L;
        OutputStream nowhere = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                write(null, 0, 1);
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                if (System.nanoTime() - deadline > 0) throw new IOException("it takes too long");
            }
        };
        try {
            timeouts.set(DROP_RESPONSE_MS);
            return relay.relay(new HttpStreamWriter(nowhere), false);
        } catch (IOException e) {
            logger.debug("{}, replaced response body not read to its end: {}", rid, e.getMessage());
            return HttpStream.Connection.CLOSE;
        }
    }

    /**
     * Answers the request from {@code plan} alone ({@link RewritePlan#mocks()}): reads the request
     * body to its end (and drops it), then writes the status (200 by default), the rule's response
     * headers and its body (empty without one) with a {@code Content-Length}.
     *
     * @return whether the client connection must end after this response
     */
    static boolean mock(RewritePlan plan, HttpRequest request, HttpStreamReader in, HttpStreamWriter out,
                        String owner, String rid, boolean monitored) throws IOException {
        HttpStream.Connection connection = RelayBody.relayRequestBody(owner, rid, HttpStream.Flow.REQ, request, in,
                new HttpStreamWriter(OutputStream.nullOutputStream()), monitored);

        pause(plan);
        int status = plan.status() == null ? 200 : plan.status();
        HeaderLines headers = new HeaderLines(8);
        headers.add(new ByteBuffer(("HTTP/1.1 " + status + " " + REASONS.getOrDefault(status, "Status")).getBytes(StandardCharsets.US_ASCII)));
        headers.setHeaderLine("Cache-Control: no-store"); // see preventCaching
        plan.applyResponseHeaders(headers);

        String note = null;
        byte[] body = new byte[0];
        if (plan.responseWhole() != null) {
            try {
                body = load(plan.responseWhole(), headers);
            } catch (NoteException e) {
                throw new RewriteFailedException(e.getMessage(), plan.rules());
            }
        }
        if (!plan.responseReplace().isEmpty() && body.length > 0) {
            try {
                body = edit(body, null, contentType(headers), plan.responseReplace());
            } catch (NoteException e) {
                note = noteOrFail(e, plan);
            }
        }
        boolean head = "HEAD".equals(request.getMethod());
        boolean bodyless = status == 204 || status == 304;
        if (!bodyless) headers.setHeaderLine("Content-Length: " + body.length);

        String version = request.getVersion();
        String requested = request.getConnection();
        boolean close = connection == HttpStream.Connection.CLOSE
                || (requested != null && requested.toLowerCase(Locale.ROOT).contains("close"))
                || ("HTTP/1.0".equals(version) && (requested == null || !requested.toLowerCase(Locale.ROOT).contains("keep-alive")));
        if (close) headers.setHeaderLine("Connection: close");

        if (monitored) {
            HttpEvent event = new HttpEvent(owner, rid, HttpEventType.RES_REWRITE);
            event.setHeaders(headers.copy());
            event.setRules(plan.rules());
            event.setNote(note);
            event.setMocked(true);
            HttpEventManager.getInstance().enqueue(event);
        }
        out.writeHeaders(headers);
        if (!head && !bodyless) {
            out.write(body, 0, body.length);
            out.flush();
            if (monitored) sentBody(owner, rid, HttpStream.Flow.RES, HttpEventType.RES_BODY, body);
        }
        return close;
    }

    /** Relays a message's body, as received, into {@code sink}, and to the monitor if {@code shown}. */
    @FunctionalInterface
    private interface Relay {
        HttpStream.Connection relay(HttpStreamWriter sink, boolean shown) throws IOException;
    }

    /** Gets rid of a message's own body, which is not sent on. */
    @FunctionalInterface
    private interface Drop {
        HttpStream.Connection drop() throws IOException;
    }

    /** Read timeouts of an upstream connection, for one response. */
    interface Timeouts {
        /** The client gets the body as it comes from here on: it may pause for longer. */
        void bodyBegins() throws IOException;

        void set(int millis) throws IOException;
    }

    /** One message (request or response) whose body the plan changes. */
    private static final class Message {
        final HttpStream.Flow flow;
        final HeaderLines headers;
        final HttpStream stream;
        final Long contentLength;
        /** The Content-Encoding the body comes in, or null. */
        final String encoding;
        /** The Content-Type the body comes with, or null. */
        final String type;
        final RewriteRule.Body whole;
        final List<RewriteRule.Replace> replace;
        /** The rules' header changes, made already. */
        final List<HeaderOp> ops;
        final boolean ruleSetsEncoding;
        final String owner, rid;
        final RewritePlan plan;
        final boolean monitored;
        final HttpEventType rewriteType, bodyType;
        final boolean hasBody;
        /** Of the upstream; null for a request. */
        Timeouts timeouts;
        String note;

        Message(HttpStream.Flow flow, HeaderLines headers, HttpStream stream, Long contentLength, String encoding, String type,
                RewriteRule.Body whole, List<RewriteRule.Replace> replace, List<HeaderOp> ops,
                String owner, String rid, RewritePlan plan, boolean monitored, HttpEventType rewriteType, HttpEventType bodyType) {
            this.flow = flow;
            this.headers = headers;
            this.stream = stream;
            this.contentLength = contentLength;
            this.encoding = encoding;
            this.type = type;
            this.whole = whole;
            this.replace = replace;
            this.ops = ops;
            this.ruleSetsEncoding = setsHeader(ops, "Content-Encoding");
            this.owner = owner;
            this.rid = rid;
            this.plan = plan;
            this.monitored = monitored;
            this.rewriteType = rewriteType;
            this.bodyType = bodyType;
            this.hasBody = stream != HttpStream.NONE && stream != HttpStream.NULL
                    && !(stream == HttpStream.CONTENT_LENGTH && contentLength != null && contentLength == 0);
        }

        HttpStream.Connection send(HttpStreamWriter out, Relay relay, Drop drop) throws IOException {
            if (whole != null) {
                byte[] body;
                try {
                    body = load(whole, headers);
                } catch (NoteException e) {
                    // Read to its end, or closing the connection could cost the client the answer.
                    if (flow == HttpStream.Flow.REQ && hasBody) drop.drop();
                    throw new RewriteFailedException(e.getMessage(), plan.rules());
                }
                // A whole body is not encoded, unless the rule says it is.
                if (!replace.isEmpty() && !ruleSetsEncoding) {
                    try {
                        body = edit(body, null, contentType(headers), replace);
                    } catch (NoteException e) {
                        note = noteOrFail(e, plan);
                    }
                }
                if (!ruleSetsEncoding) headers.removeHeadersNamed("Content-Encoding");
                writeBody(out, body);
                return hasBody ? drop.drop() : HttpStream.Connection.KEEP_ALIVE;
            }
            // Edit the message's own body.
            if (!hasBody) return asIs(out, relay);
            if (stream == HttpStream.CONTENT_LENGTH && contentLength != null && contentLength > RewriteRules.MAX_BODY) {
                note = RewriteRules.N_BODY_SIZE;
                return asIs(out, relay);
            }
            if (!decodable(encoding)) {
                note = RewriteRules.N_BODY_ENCODING;
                return asIs(out, relay);
            }
            Capture capture = new Capture(MAX_RAW, () -> {
                note = RewriteRules.N_BODY_SIZE;
                keepEncoding(headers, encoding);
                writeHeaders(out);
                if (timeouts != null) timeouts.bodyBegins();
                return new WriterStream(out);
            });
            HttpStreamWriter sink = new HttpStreamWriter(capture);
            HttpStream.Connection connection = relay.relay(sink, false);
            sink.flush();
            if (capture.spilled()) {
                out.flush();
                if (monitored) {
                    MonitorBodyCollector collector = new MonitorBodyCollector();
                    collector.exceed();
                    sentBody(owner, rid, flow, bodyType, collector);
                }
                return connection;
            }
            byte[] raw = capture.bytes();
            // Cut short (only a body delimited by the close itself ends that way): with a
            // Content-Length of its own, the part that came would pass for the whole message.
            if (connection == HttpStream.Connection.CLOSE && stream != HttpStream.UNTIL_CLOSE) {
                note = RewriteRules.N_BODY_READ;
                keepEncoding(headers, encoding);
                writeHeaders(out);
                out.write(raw, 0, raw.length);
                out.flush();
                bodyEvent(stream == HttpStream.CHUNKED ? dechunk(raw, false) : raw);
                return connection;
            }
            byte[] body = stream == HttpStream.CHUNKED ? dechunk(raw, false) : raw;
            try {
                if (stream == HttpStream.CHUNKED) body = dechunk(raw);
                byte[] edited = edit(body, encoding, type, contentType(headers), replace);
                headers.removeHeadersNamed("Content-Encoding");
                writeBody(out, edited);
            } catch (NoteException e) {
                if (flow == HttpStream.Flow.REQ && RULE_ERRORS.contains(e.getMessage())) bodyEvent(body);
                note = noteOrFail(e, plan);
                // Sent as it was received: framing, encoding and all.
                keepEncoding(headers, encoding);
                writeHeaders(out);
                out.write(raw, 0, raw.length);
                out.flush();
                bodyEvent(body);
            }
            return connection;
        }

        /** Headers (as changed) and body as received. */
        private HttpStream.Connection asIs(HttpStreamWriter out, Relay relay) throws IOException {
            if (hasBody) keepEncoding(headers, encoding);
            writeHeaders(out);
            if (!hasBody) return HttpStream.Connection.KEEP_ALIVE;
            if (timeouts != null) timeouts.bodyBegins();
            HttpStream.Connection connection = relay.relay(out, monitored);
            out.flush();
            return connection;
        }

        private void writeBody(HttpStreamWriter out, byte[] body) throws IOException {
            if (flow == HttpStream.Flow.RES) dropValidators(headers, ops);
            headers.removeHeadersNamed("Content-Length");
            headers.removeHeadersNamed("Transfer-Encoding");
            headers.setHeaderLine("Content-Length: " + body.length);
            writeHeaders(out);
            out.write(body, 0, body.length);
            out.flush();
            bodyEvent(body);
        }

        private void writeHeaders(HttpStreamWriter out) throws IOException {
            if (monitored) rewriteEvent(owner, rid, rewriteType, headers, plan, note);
            out.writeHeaders(headers);
        }

        private void bodyEvent(byte[] body) {
            if (monitored) sentBody(owner, rid, flow, bodyType, body);
        }
    }

    // ---- body text ---------------------------------------------------------------------------

    private static boolean decodable(String encoding) {
        if (encoding == null) return true;
        String e = encoding.trim().toLowerCase(Locale.ROOT);
        return e.isEmpty() || e.equals("identity") || e.equals("gzip") || e.equals("x-gzip") || e.equals("deflate");
    }

    /**
     * {@code body} with the replacements made: undone from {@code encoding}, decoded with the
     * charset of {@code contentType} (UTF-8 by default), and encoded back in that charset.
     */
    static byte[] edit(byte[] body, String encoding, String contentType, List<RewriteRule.Replace> replace) throws NoteException {
        return edit(body, encoding, contentType, contentType, replace);
    }

    /**
     * As above, for a body that came as {@code received} and goes out as {@code sent}, in whose
     * charset it is written, or in the one it came in when {@code sent} names none. A rule may change
     * the charset or correct a wrong one, so either may be the body's: the one that takes the fewest
     * bodies is tried first, for it does not fit by chance.
     */
    static byte[] edit(byte[] body, String encoding, String received, String sent, List<RewriteRule.Replace> replace) throws NoteException {
        if (!decodable(encoding)) throw new NoteException(RewriteRules.N_BODY_ENCODING);
        byte[] plain = decode(body, encoding == null ? "" : encoding.trim().toLowerCase(Locale.ROOT));
        Charset came = charset(received);
        Charset charset = namesCharset(sent) || came == null ? charset(sent) : came;
        if (charset == null) throw new NoteException(RewriteRules.N_BODY_BINARY);
        if (!charset.canEncode()) throw new NoteException(RewriteRules.N_BODY_CHARSET); // Java only reads it (ISO-2022-CN)
        boolean cameFirst = came != null && strictness(came) > strictness(charset);
        String text = text(plain, cameFirst ? came : charset);
        if (text == null) text = text(plain, cameFirst ? charset : came);
        if (text == null) throw new NoteException(RewriteRules.N_BODY_BINARY);
        try {
            for (RewriteRule.Replace r : replace) text = r.apply(text);
        } catch (RuntimeException | StackOverflowError e) {
            // The overflow: java.util.regex recurses for a repeated group such as (.|\n)*.
            throw new NoteException(RewriteRules.N_REPLACE_FAILED);
        }
        byte[] bytes = bytes(text, charset);
        // A replacement put in a character the charset does not have.
        if (bytes == null) throw new NoteException(RewriteRules.N_BODY_CHARSET);
        return bytes;
    }

    /** How unlikely bytes of another charset are to pass for this one: a single-byte one takes nearly all, and so does UTF-16. */
    private static int strictness(Charset charset) {
        if (StandardCharsets.UTF_8.equals(charset)) return 2;
        if (charset.name().startsWith("UTF-") || !charset.canEncode()) return 0;
        return charset.newEncoder().maxBytesPerChar() > 1 ? 1 : 0;
    }

    /** The text of {@code bytes}, or null when they are none in {@code charset} (or that is null). */
    private static String text(byte[] bytes, Charset charset) {
        if (charset == null) return null;
        try {
            String text = charset.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(bytes)).toString();
            return text.indexOf('\0') >= 0 ? null : text;
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    /** {@code text} in {@code charset}, or null when that cannot hold it. */
    private static byte[] bytes(String text, Charset charset) {
        if (!charset.canEncode()) return null;
        try {
            java.nio.ByteBuffer out = charset.newEncoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .encode(CharBuffer.wrap(text));
            byte[] bytes = new byte[out.remaining()];
            out.get(bytes);
            return bytes;
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    private static byte[] decode(byte[] body, String encoding) throws NoteException {
        switch (encoding) {
            case "gzip", "x-gzip" -> {
                try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(body))) {
                    return readLimited(in);
                } catch (IOException e) {
                    throw new NoteException(RewriteRules.N_BODY_BINARY);
                }
            }
            case "deflate" -> {
                // "deflate" is meant to be zlib-wrapped, but some servers send it raw.
                try (InputStream in = new InflaterInputStream(new ByteArrayInputStream(body))) {
                    return readLimited(in);
                } catch (IOException e) {
                    try (InputStream in = new InflaterInputStream(new ByteArrayInputStream(body), new Inflater(true))) {
                        return readLimited(in);
                    } catch (IOException e2) {
                        throw new NoteException(RewriteRules.N_BODY_BINARY);
                    }
                }
            }
            default -> {
                return body;
            }
        }
    }

    private static byte[] readLimited(InputStream in) throws IOException, NoteException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        long total = 0;
        for (int n; (n = in.read(buf)) > 0; ) {
            total += n;
            if (total > RewriteRules.MAX_BODY) throw new NoteException(RewriteRules.N_BODY_SIZE);
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static boolean namesCharset(String contentType) {
        if (contentType == null) return false;
        for (String part : contentType.split(";")) {
            if (part.trim().regionMatches(true, 0, "charset=", 0, 8)) return true;
        }
        return false;
    }

    /** The charset a Content-Type names, UTF-8 when it names none, null when it is not one Java has. */
    static Charset charset(String contentType) {
        if (contentType != null) {
            for (String part : contentType.split(";")) {
                String p = part.trim();
                if (p.regionMatches(true, 0, "charset=", 0, 8)) {
                    String name = p.substring(8).trim();
                    if (name.length() >= 2 && name.startsWith("\"") && name.endsWith("\"")) name = name.substring(1, name.length() - 1);
                    try {
                        return Charset.forName(name);
                    } catch (RuntimeException e) {
                        return null;
                    }
                }
            }
        }
        return StandardCharsets.UTF_8;
    }

    /** The data of a chunked body as received (chunk lines, data, the last chunk and trailers). */
    static byte[] dechunk(byte[] raw) throws NoteException {
        byte[] data = dechunk(raw, true);
        if (data == null) throw new NoteException(RewriteRules.N_BODY_READ);
        return data;
    }

    /** As above; for a body that breaks off, what there is of it, or null when it has to be {@code whole}. */
    private static byte[] dechunk(byte[] raw, boolean whole) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(raw.length);
        int p = 0;
        try {
            while (true) {
                int eol = indexOfCrlf(raw, p);
                if (eol < 0) break;
                String line = new String(raw, p, eol - p, StandardCharsets.US_ASCII);
                int semi = line.indexOf(';');
                int size = Integer.parseInt((semi < 0 ? line : line.substring(0, semi)).trim(), 16);
                p = eol + 2;
                if (size == 0) return out.toByteArray();
                if (size < 0) break;
                if (size > raw.length - p - 2) {
                    out.write(raw, p, Math.min(size, raw.length - p));
                    break;
                }
                out.write(raw, p, size);
                p += size + 2;
            }
        } catch (NumberFormatException e) {
            // no chunk line
        }
        return whole ? null : out.toByteArray();
    }

    private static int indexOfCrlf(byte[] b, int from) {
        for (int i = from; i + 1 < b.length; i++) {
            if (b[i] == '\r' && b[i + 1] == '\n') return i;
        }
        return -1;
    }

    // ---- helpers -----------------------------------------------------------------------------

    /**
     * Waits as long as the rules delay the response. Only this exchange's (virtual) thread waits;
     * the upstream's response, already begun, stays in its socket meanwhile.
     */
    private static void pause(RewritePlan plan) throws IOException {
        if (plan.delayMs() == 0) return;
        try {
            Thread.sleep(plan.delayMs());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("interrupted while delaying a response");
        }
    }

    private static void rewriteEvent(String owner, String rid, HttpEventType type, HeaderLines headers, RewritePlan plan, String note) {
        HttpEvent event = new HttpEvent(owner, rid, type);
        event.setHeaders(headers.copy());
        event.setRules(plan.rules());
        event.setNote(note);
        HttpEventManager.getInstance().enqueue(event);
    }

    private static boolean setsHeader(List<HeaderOp> ops, String name) {
        for (HeaderOp op : ops) {
            if (!op.removes() && op.name().equalsIgnoreCase(name)) return true;
        }
        return false;
    }

    private static void setStatus(HeaderLines headers, String version, int status) {
        String line = (version == null || version.isEmpty() ? "HTTP/1.1" : version) + " " + status + " " + REASONS.getOrDefault(status, "Status");
        headers.set(0, new ByteBuffer(line.getBytes(StandardCharsets.US_ASCII)));
    }

    /**
     * {@code text} in the charset {@code headers}' Content-Type names. When that cannot hold it, or
     * is unknown, the text goes out as UTF-8 and the header says so.
     */
    private static byte[] encode(String text, HeaderLines headers) {
        String type = contentType(headers);
        Charset charset = charset(type);
        byte[] bytes = charset == null ? null : bytes(text, charset);
        if (bytes != null) return bytes;
        if (type != null && !StandardCharsets.UTF_8.equals(charset)) {
            StringBuilder utf8 = new StringBuilder("Content-Type: ");
            for (String part : type.split(";")) {
                if (!part.trim().regionMatches(true, 0, "charset=", 0, 8)) utf8.append(part.trim()).append("; ");
            }
            headers.setHeaderLine(utf8.append("charset=utf-8").toString());
        }
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] load(RewriteRule.Body body, HeaderLines headers) throws NoteException {
        if (body.text() != null) return encode(body.text(), headers);
        if (!ReverseProxyServer.isRewriteFileAccess()) throw new NoteException(RewriteRules.N_FILE_ACCESS);
        Path file = Path.of(body.file());
        try {
            if (Files.size(file) > RewriteRules.MAX_BODY) throw new NoteException(RewriteRules.N_FILE_SIZE);
            return Files.readAllBytes(file);
        } catch (IOException e) {
            logger.warn("rewrite body file {} cannot be read: {}", file, e.toString());
            throw new NoteException(RewriteRules.N_FILE_READ);
        }
    }

    /**
     * Collects what is written, up to a limit; past it, asks {@code spill} for where to go on
     * (once), writes what it holds there, and from then on writes straight through.
     */
    private static final class Capture extends OutputStream {
        interface Spill {
            OutputStream open() throws IOException;
        }

        private final long limit;
        private final Spill spill;
        private ByteArrayOutputStream held = new ByteArrayOutputStream();
        private OutputStream target;

        Capture(long limit, Spill spill) {
            this.limit = limit;
            this.spill = spill;
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[]{(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            if (target == null && held.size() + (long) len > limit) {
                target = spill.open();
                held.writeTo(target);
                held = null;
            }
            if (target != null) target.write(b, off, len);
            else held.write(b, off, len);
        }

        @Override
        public void flush() throws IOException {
            if (target != null) target.flush();
        }

        boolean spilled() {
            return target != null;
        }

        byte[] bytes() {
            return held.toByteArray();
        }
    }

    /** An {@link HttpStreamWriter} as an OutputStream. */
    private static final class WriterStream extends OutputStream {
        private final HttpStreamWriter out;

        WriterStream(HttpStreamWriter out) {
            this.out = out;
        }

        @Override
        public void write(int b) throws IOException {
            out.write(b);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            out.write(b, off, len);
        }

        @Override
        public void flush() throws IOException {
            out.flush();
        }
    }

    /** The notes that say the rule itself cannot work. */
    private static final Set<String> RULE_ERRORS = Set.of(RewriteRules.N_FILE_ACCESS, RewriteRules.N_FILE_SIZE,
            RewriteRules.N_FILE_READ, RewriteRules.N_REPLACE_FAILED);

    /** {@code e}'s code to go on with, or an exception when the rule is at fault. */
    private static String noteOrFail(NoteException e, RewritePlan plan) throws RewriteFailedException {
        if (RULE_ERRORS.contains(e.getMessage())) throw new RewriteFailedException(e.getMessage(), plan.rules());
        return e.getMessage();
    }

    /** A rule's change that was not made; the message is the note's code. */
    static final class NoteException extends Exception {
        NoteException(String code) {
            super(code, null, false, false);
        }
    }
}
