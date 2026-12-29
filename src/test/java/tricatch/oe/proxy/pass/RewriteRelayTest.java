package tricatch.oe.proxy.pass;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tricatch.oe.proxy.ReverseProxyServer;
import tricatch.oe.proxy.event.HttpEvent;
import tricatch.oe.proxy.event.HttpEventConsumer;
import tricatch.oe.proxy.event.HttpEventManager;
import tricatch.oe.proxy.event.HttpEventType;
import tricatch.oe.proxy.rewrite.RewriteRules;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static tricatch.oe.proxy.pass.RelayFixture.*;

// Rewrite rules applied to real exchanges through the TLS listener.
class RewriteRelayTest {

    private static final String HOST = "rewrite.test";

    @TempDir
    static Path dir;
    private static RelayFixture proxy;

    @BeforeAll
    static void start() throws Exception {
        proxy = new RelayFixture(dir, 30_000);
    }

    @AfterAll
    static void stop() throws Exception {
        proxy.close();
    }

    @AfterEach
    void reset() {
        ReverseProxyServer.setRewriteRules(null);
        ReverseProxyServer.setRewriteFileAccess(false);
    }

    private static void routeAll(int port) throws Exception {
        route("""
                virtual:
                  - domain: %s
                    location:
                      - host: http://127.0.0.1:%d
                        path: [ /** ]
                """.formatted(HOST, port));
    }

    private static void rules(String yaml) {
        ReverseProxyServer.setRewriteRules(RewriteRules.parse(yaml.replace("HOST", HOST)));
    }

    /** Answers each request with a chunked body naming the path, so a desynced connection shows. */
    private static void chunked(OutputStream out, String body) throws Exception {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        out.write(("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nContent-Encoding: identity\r\n\r\n"
                + Integer.toHexString(b.length) + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
        out.write(b);
        out.write("\r\n0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    @Test
    void requestHeaders_areChangedBeforeTheyGoUpstream() throws Exception {
        AtomicReference<String> seen = new AtomicReference<>();
        routeAll(proxy.http((in, out, socket) -> {
            for (String head; !(head = head(in)).isEmpty(); ) {
                seen.set(head);
                reply(out, "ok");
            }
        }));
        rules("""
                - match: { host: HOST, path: /api/** }
                  request: { header: [ "X-Debug: on", "--Cookie" ] }
                """);

        try (Client client = proxy.client(HOST)) {
            client.send("GET /api/a?x=1 HTTP/1.1\r\nHost: " + HOST + "\r\nCookie: s=1\r\n\r\n");
            assertThat(client.read().body()).isEqualTo("ok");
            assertThat(seen.get()).contains("X-Debug: on").doesNotContain("Cookie");

            client.send("GET /web HTTP/1.1\r\nHost: " + HOST + "\r\nCookie: s=1\r\n\r\n");
            assertThat(client.read().body()).isEqualTo("ok");
            assertThat(seen.get()).contains("Cookie: s=1").doesNotContain("X-Debug");
        }
    }

    /** Answers one request, then closes the connection after {@code idleMs} without another. */
    private static Backend closingWhenIdle(int idleMs) {
        return (in, out, socket) -> {
            head(in);
            reply(out, "upstream");
            socket.setSoTimeout(idleMs);
            head(in);
        };
    }

    @Test
    void aSlowMock_survivesTheUpstreamClosingItsIdleConnection() throws Exception {
        routeAll(proxy.http(closingWhenIdle(200)));
        rules("""
                - match: { host: HOST, path: /delayed }
                  response: { mock: true, delay: 700, body: { text: mock } }
                - match: { host: HOST, path: /upload }
                  response: { mock: true, body: { text: mock } }
                """);
        try (Client client = proxy.client(HOST)) {
            assertThat(client.get(HOST, "/").body()).isEqualTo("upstream");
            assertThat(client.get(HOST, "/delayed").body()).isEqualTo("mock");
            // The connection goes on, over a new upstream one.
            assertThat(client.get(HOST, "/").body()).isEqualTo("upstream");
            client.send("POST /upload HTTP/1.1\r\nHost: " + HOST + "\r\nContent-Length: 2\r\n\r\na");
            Thread.sleep(700);
            client.send("b");
            assertThat(client.read().body()).isEqualTo("mock");
            assertThat(client.get(HOST, "/").body()).isEqualTo("upstream");
        }
    }

    @Test
    void aRegexThatRecursesTooDeeply_is502() throws Exception {
        routeAll(proxy.http(always("<p>" + "a line\n".repeat(200_000) + "</p>")));
        rules("""
                - match: { host: HOST }
                  response: { body: { replace: [ { find: '<p>(.|\\n)*?</p>', with: "", regex: true } ] } }
                """);
        try (Client client = proxy.client(HOST)) {
            Response response = client.get(HOST, "/");
            assertThat(response.status()).contains(" 502 ");
            assertThat(response.body()).contains(RewriteRules.N_REPLACE_FAILED);
        }
    }

    @Test
    void anUpstreamLostWhileItsBodyIsCollected_is502() throws Exception {
        routeAll(proxy.http((in, out, socket) -> {
            head(in);
            out.write("HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\nhalf".getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            Thread.sleep(300);
            socket.setSoLinger(true, 0); // a reset, not an end
        }));
        rules("""
                - match: { host: HOST }
                  response: { body: { replace: [ { find: "half", with: "all" } ] } }
                """);
        List<HttpEvent> events = new CopyOnWriteArrayList<>();
        HttpEventConsumer monitor = monitor(events);
        HttpEventManager.getInstance().addEventConsumer(monitor);
        try (Client client = proxy.client(HOST)) {
            assertThat(client.get(HOST, "/").status()).isEqualTo("HTTP/1.1 502 Bad Gateway");
            awaitCount(events, HttpEventType.RES_BODY, 1);
            awaitCount(events, HttpEventType.RES_REWRITE, 1);
        } finally {
            HttpEventManager.getInstance().removeEventConsumer(monitor);
        }
        // The upstream's response stays the one RES_HEADER; what the client got instead follows.
        assertThat(events.stream().filter(e -> e.getType() == HttpEventType.RES_HEADER)).hasSize(1);
        assertThat(first(events, HttpEventType.RES_REWRITE).getHeaders().get(0).toString()).contains(" 502 ");
    }

    @Test
    void aResponseToChange_isAskedForUnconditionally() throws Exception {
        BlockingQueue<String> seen = new LinkedBlockingQueue<>();
        routeAll(proxy.http((in, out, socket) -> {
            for (String head; !(head = head(in)).isEmpty(); ) {
                seen.add(head);
                reply(out, "old");
            }
        }));
        rules("""
                - match: { host: HOST, path: /body }
                  response: { body: { replace: [ { find: old, with: new } ] } }
                - match: { host: HOST, path: /header }
                  response: { header: [ "--Content-Security-Policy" ] }
                - match: { host: HOST, path: /delay }
                  response: { delay: 1 }
                """);
        String conditions = "If-None-Match: \"1\"\r\nIf-Modified-Since: Tue, 01 Dec 2026 00:00:00 GMT\r\n";
        try (Client client = proxy.client(HOST)) {
            for (String line : List.of("GET /body", "GET /header", "GET /delay", "GET /other", "PUT /body")) {
                client.send(line + " HTTP/1.1\r\nHost: " + HOST + "\r\n" + conditions + "\r\n");
                assertThat(client.read().body()).as(line).isEqualTo(line.endsWith("/body") ? "new" : "old");
                String head = seen.poll(5, TimeUnit.SECONDS);
                if (line.equals("GET /body") || line.equals("GET /header")) {
                    assertThat(head).as(line).doesNotContain("If-None-Match", "If-Modified-Since");
                } else {
                    assertThat(head).as(line).contains("If-None-Match", "If-Modified-Since");
                }
            }
        }
    }

    @Test
    void anUploadCutShort_isNotPassedOnAsAWholeRequest() throws Exception {
        for (String framing : List.of("Content-Length: 100\r\n\r\ndelete a,b", "Transfer-Encoding: chunked\r\n\r\na\r\ndelete a,b\r\n")) {
            BlockingQueue<String> seen = new LinkedBlockingQueue<>();
            routeAll(proxy.http((in, out, socket) -> seen.add(new String(in.readAllBytes(), StandardCharsets.ISO_8859_1))));
            rules("""
                    - match: { host: HOST }
                      request: { body: { replace: [ { find: "a,b", with: "a" } ] } }
                    """);
            try (Client client = proxy.client(HOST)) {
                client.send("POST /p HTTP/1.1\r\nHost: " + HOST + "\r\n" + framing);
            }
            // The framing as received, so the backend can tell that the rest is missing.
            assertThat(seen.poll(5, TimeUnit.SECONDS)).endsWith(framing);
        }
    }

    @Test
    void aResponseCutShort_isNotPassedOnAsAWholeOne() throws Exception {
        routeAll(proxy.http((in, out, socket) -> {
            head(in);
            out.write("HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\nhalf".getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
        }));
        rules("""
                - match: { host: HOST }
                  response: { body: { replace: [ { find: "half", with: "all" } ] } }
                """);
        try (Client client = proxy.client(HOST)) {
            Response response = client.get(HOST, "/");
            assertThat(response.headers()).contains("Content-Length: 100");
            assertThat(response.body()).isEqualTo("half");
        }
    }

    @Test
    void aBodyDelimitedByClose_isStillEdited() throws Exception {
        routeAll(proxy.http((in, out, socket) -> {
            head(in);
            out.write("HTTP/1.1 200 OK\r\n\r\nhalf".getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
        }));
        rules("""
                - match: { host: HOST }
                  response: { body: { replace: [ { find: "half", with: "all" } ] } }
                """);
        try (Client client = proxy.client(HOST)) {
            assertThat(client.get(HOST, "/").body()).isEqualTo("all");
        }
    }

    @Test
    void aReplacedBody_keepsTheKeepAliveConnectionInStep() throws Exception {
        routeAll(proxy.http((in, out, socket) -> {
            for (String head; !(head = head(in)).isEmpty(); ) {
                chunked(out, "upstream " + head.substring(4, head.indexOf(' ', 4)));
            }
        }));
        rules("""
                - match: { host: HOST, path: /mock/** }
                  response:
                    status: 201
                    header: [ "Content-Type: application/json", "X-Mocked: yes" ]
                    body: { text: '{"mock":true}' }
                """);

        try (Client client = proxy.client(HOST)) {
            for (int i = 1; i <= 3; i++) {
                // Had an upstream chunked body been left unread, the next response would start in it.
                Response mocked = client.get(HOST, "/mock/" + i);
                assertThat(mocked.status()).isEqualTo("HTTP/1.1 201 Created");
                assertThat(mocked.headers()).contains("X-Mocked: yes", "Content-Length: 13")
                        .doesNotContain("Transfer-Encoding", "Content-Encoding");
                assertThat(mocked.body()).isEqualTo("{\"mock\":true}");
            }
        }
    }

    @Test
    void aReplacedBody_afterAnUnchangedChunkedOne() throws Exception {
        routeAll(proxy.http((in, out, socket) -> {
            for (String head; !(head = head(in)).isEmpty(); ) {
                reply(out, "upstream");
            }
        }));
        rules("""
                - match: { host: HOST, path: /mock }
                  response: { body: { text: replaced } }
                """);

        try (Client client = proxy.client(HOST)) {
            assertThat(client.get(HOST, "/a").body()).isEqualTo("upstream");
            assertThat(client.get(HOST, "/mock").body()).isEqualTo("replaced");
            assertThat(client.get(HOST, "/b").body()).isEqualTo("upstream");
            assertThat(client.get(HOST, "/mock").body()).isEqualTo("replaced");
        }
    }

    @Test
    void aBodyUntilClose_isReplaced_andTheConnectionEnds() throws Exception {
        routeAll(proxy.http((in, out, socket) -> {
            head(in);
            out.write("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\nuntil close".getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
        }));
        rules("""
                - match: { host: HOST }
                  response: { body: { text: short } }
                """);

        try (Client client = proxy.client(HOST)) {
            Response r = client.get(HOST, "/");
            assertThat(r.body()).isEqualTo("short");
            assertThat(client.in.read()).isEqualTo(-1);
        }
    }

    @Test
    void aBodyFile_isReadOnlyWithFileAccess() throws Exception {
        routeAll(proxy.http(always("upstream")));
        Path file = dir.resolve("mock.json");
        Files.writeString(file, "{\"from\":\"file\"}");
        rules("""
                - name: from file
                  match: { host: HOST }
                  response: { body: { file: '%s' } }
                """.formatted(file.toAbsolutePath().toString().replace("\\", "/")));
        List<HttpEvent> events = new CopyOnWriteArrayList<>();
        HttpEventConsumer monitor = monitor(events);
        HttpEventManager.getInstance().addEventConsumer(monitor);
        try (Client client = proxy.client(HOST)) {
            Response off = client.get(HOST, "/");
            assertThat(off.status()).as("file access is off by default").contains(" 502 ");
            assertThat(off.body()).contains("from file").contains(RewriteRules.N_FILE_ACCESS);
        }
        ReverseProxyServer.setRewriteFileAccess(true);
        try (Client client = proxy.client(HOST)) {
            assertThat(client.get(HOST, "/").body()).isEqualTo("{\"from\":\"file\"}");
            awaitCount(events, HttpEventType.RES_REWRITE, 2);
        } finally {
            HttpEventManager.getInstance().removeEventConsumer(monitor);
        }
        List<HttpEvent> rewrites = events.stream().filter(e -> e.getType() == HttpEventType.RES_REWRITE).toList();
        assertThat(rewrites).extracting(HttpEvent::getNote).containsExactly(RewriteRules.N_FILE_ACCESS, null);
        assertThat(rewrites).allSatisfy(e -> assertThat(e.getRules()).containsExactly("from file"));
    }

    @Test
    void aStatusWithoutBody_dropsTheUpstreamBody_andOneWithABodyGetsAnEmptyOne() throws Exception {
        routeAll(proxy.http((in, out, socket) -> {
            for (String head; !(head = head(in)).isEmpty(); ) {
                if (head.startsWith("GET /304")) {
                    out.write("HTTP/1.1 304 Not Modified\r\nETag: x\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                    out.flush();
                } else {
                    reply(out, "upstream");
                }
            }
        }));
        rules("""
                - match: { host: HOST, path: /204 }
                  response: { status: 204 }
                - match: { host: HOST, path: /304 }
                  response: { status: 200 }
                """);

        try (Client client = proxy.client(HOST)) {
            Response none = client.get(HOST, "/204");
            assertThat(none.status()).isEqualTo("HTTP/1.1 204 No Content");
            assertThat(none.headers()).doesNotContain("Content-Length");
            Response empty = client.get(HOST, "/304");
            assertThat(empty.status()).isEqualTo("HTTP/1.1 200 OK");
            assertThat(empty.headers()).contains("Content-Length: 0");
            assertThat(client.get(HOST, "/after").body()).isEqualTo("upstream");
        }
    }

    @Test
    void aHeadRequest_getsTheHeadersButNoBody() throws Exception {
        routeAll(proxy.http((in, out, socket) -> {
            for (String head; !(head = head(in)).isEmpty(); ) {
                out.write("HTTP/1.1 200 OK\r\nContent-Length: 8\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                if (head.startsWith("GET")) out.write("upstream".getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
            }
        }));
        rules("""
                - match: { host: HOST }
                  response: { header: [ "X-Seen: 1" ], body: { text: replaced } }
                """);

        try (Client client = proxy.client(HOST)) {
            client.send("HEAD / HTTP/1.1\r\nHost: " + HOST + "\r\n\r\n");
            String head = head(client.in);
            assertThat(head).contains("X-Seen: 1").doesNotContain("Content-Length");
            assertThat(client.get(HOST, "/").body()).isEqualTo("replaced");
        }
    }

    @Test
    void theMonitorSeesTheOriginalAndTheRewrittenHeaders() throws Exception {
        routeAll(proxy.http(always("upstream")));
        rules("""
                - name: tag
                  match: { host: HOST }
                  request: { header: [ "X-Req: 1" ] }
                  response: { header: [ "X-Res: 1" ], body: { text: replaced } }
                """);
        List<HttpEvent> events = new CopyOnWriteArrayList<>();
        HttpEventConsumer monitor = monitor(events);
        HttpEventManager.getInstance().addEventConsumer(monitor);
        try (Client client = proxy.client(HOST)) {
            assertThat(client.get(HOST, "/").body()).isEqualTo("replaced");
            awaitCount(events, HttpEventType.RES_BODY, 1);
        } finally {
            HttpEventManager.getInstance().removeEventConsumer(monitor);
        }
        HttpEvent reqHeader = first(events, HttpEventType.REQ_HEADER);
        HttpEvent reqRewrite = first(events, HttpEventType.REQ_REWRITE);
        HttpEvent resHeader = first(events, HttpEventType.RES_HEADER);
        HttpEvent resRewrite = first(events, HttpEventType.RES_REWRITE);
        assertThat(reqHeader.getHeaders().toString()).doesNotContain("X-Req");
        assertThat(reqRewrite.getHeaders().toString()).contains("X-Req: 1");
        assertThat(reqRewrite.getRules()).containsExactly("tag");
        assertThat(resHeader.getHeaders().toString()).doesNotContain("X-Res");
        assertThat(resRewrite.getHeaders().toString()).contains("X-Res: 1");
        assertThat(new String(first(events, HttpEventType.RES_BODY).getBody(), StandardCharsets.UTF_8)).isEqualTo("replaced");
        assertThat(events.stream().filter(e -> e.getType() == HttpEventType.RES_BODY)).hasSize(1);
    }

    @Test
    void removingTheRules_appliesToTheNextRequest() throws Exception {
        routeAll(proxy.http(always("upstream")));
        rules("""
                - match: { host: HOST }
                  response: { body: { text: replaced } }
                """);
        try (Client client = proxy.client(HOST)) {
            assertThat(client.get(HOST, "/").body()).isEqualTo("replaced");
            ReverseProxyServer.setRewriteRules(null);
            assertThat(client.get(HOST, "/").body()).isEqualTo("upstream");
        }
    }

    private static byte[] gzip(String text) throws Exception {
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
        try (java.util.zip.GZIPOutputStream z = new java.util.zip.GZIPOutputStream(b)) {
            z.write(text.getBytes(StandardCharsets.UTF_8));
        }
        return b.toByteArray();
    }

    @Test
    void aGzipChunkedBody_isEdited_sentPlain_andTheConnectionStaysInStep() throws Exception {
        List<String> seen = new CopyOnWriteArrayList<>();
        routeAll(proxy.http((in, out, socket) -> {
            for (String head; !(head = head(in)).isEmpty(); ) {
                seen.add(head);
                byte[] z = gzip("{\"admin\":false,\"id\":7}");
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Encoding: gzip\r\n"
                        + "Transfer-Encoding: chunked\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                // Two chunks, so the framing really has to be undone.
                int half = z.length / 2;
                out.write((Integer.toHexString(half) + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
                out.write(z, 0, half);
                out.write(("\r\n" + Integer.toHexString(z.length - half) + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
                out.write(z, half, z.length - half);
                out.write("\r\n0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
            }
        }));
        rules("""
                - name: admin
                  match: { host: HOST, path: /me }
                  response:
                    body:
                      replace:
                        - { find: '"admin":false', with: '"admin":true' }
                        - { find: '"id":([0-9]+)', with: '"id":$1$1', regex: true }
                """);
        List<HttpEvent> events = new CopyOnWriteArrayList<>();
        HttpEventConsumer monitor = monitor(events);
        HttpEventManager.getInstance().addEventConsumer(monitor);
        try (Client client = proxy.client(HOST)) {
            for (int i = 0; i < 2; i++) {
                client.send("GET /me HTTP/1.1\r\nHost: " + HOST + "\r\nAccept-Encoding: gzip, deflate, br, zstd\r\n\r\n");
                Response r = client.read();
                assertThat(r.body()).isEqualTo("{\"admin\":true,\"id\":77}");
                assertThat(r.headers()).contains("Content-Length: 22").doesNotContain("Content-Encoding", "Transfer-Encoding");
            }
            awaitCount(events, HttpEventType.RES_BODY, 2);
        } finally {
            HttpEventManager.getInstance().removeEventConsumer(monitor);
        }
        assertThat(seen).allSatisfy(h -> assertThat(h).contains("Accept-Encoding: gzip, deflate\r\n"));
        assertThat(new String(first(events, HttpEventType.RES_BODY).getBody(), StandardCharsets.UTF_8)).isEqualTo("{\"admin\":true,\"id\":77}");
        assertThat(first(events, HttpEventType.RES_REWRITE).getNote()).isNull();
    }

    @Test
    void aBodyThatCannotBeEdited_isSentAsReceived_withANote() throws Exception {
        routeAll(proxy.http((in, out, socket) -> {
            for (String head; !(head = head(in)).isEmpty(); ) {
                if (head.startsWith("GET /br")) {
                    reply(out, "Content-Encoding: br\r\n", "brotli?");
                } else if (head.startsWith("GET /bin")) {
                    byte[] bin = {(byte) 0xff, (byte) 0xfe, 'a', 0};
                    out.write(("HTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                    out.write(bin);
                    out.flush();
                } else {
                    reply(out, "Content-Type: text/plain; charset=ISO-8859-1\r\n", "");
                    // (the latin-1 case is below: reply() writes UTF-8)
                }
            }
        }));
        rules("""
                - name: r
                  match: { host: HOST }
                  response: { body: { replace: [ { find: a, with: b } ] } }
                """);
        List<HttpEvent> events = new CopyOnWriteArrayList<>();
        HttpEventConsumer monitor = monitor(events);
        HttpEventManager.getInstance().addEventConsumer(monitor);
        try (Client client = proxy.client(HOST)) {
            Response br = client.get(HOST, "/br");
            assertThat(br.body()).isEqualTo("brotli?");
            assertThat(br.headers()).contains("Content-Encoding: br");
            client.send("GET /bin HTTP/1.1\r\nHost: " + HOST + "\r\n\r\n");
            String head = head(client.in);
            assertThat(head).contains("Content-Length: 4");
            assertThat(client.in.readNBytes(4)).containsExactly((byte) 0xff, (byte) 0xfe, 'a', 0);
            assertThat(client.get(HOST, "/after").status()).isEqualTo("HTTP/1.1 200 OK");
            awaitCount(events, HttpEventType.RES_REWRITE, 3);
        } finally {
            HttpEventManager.getInstance().removeEventConsumer(monitor);
        }
        assertThat(events.stream().filter(e -> e.getType() == HttpEventType.RES_REWRITE).map(HttpEvent::getNote).toList())
                .containsExactly(RewriteRules.N_BODY_ENCODING, RewriteRules.N_BODY_BINARY, null);
    }

    @Test
    void theContentTypeCharset_isUsed() throws Exception {
        routeAll(proxy.http((in, out, socket) -> {
            for (String head; !(head = head(in)).isEmpty(); ) {
                byte[] latin = "café".getBytes(StandardCharsets.ISO_8859_1);
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/plain; charset=ISO-8859-1\r\nContent-Length: "
                        + latin.length + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                out.write(latin);
                out.flush();
            }
        }));
        rules("""
                - match: { host: HOST }
                  response: { body: { replace: [ { find: "café", with: "thé" } ] } }
                """);
        try (Client client = proxy.client(HOST)) {
            client.send("GET / HTTP/1.1\r\nHost: " + HOST + "\r\n\r\n");
            String head = head(client.in);
            assertThat(head).contains("Content-Length: 3");
            assertThat(client.in.readNBytes(3)).containsExactly('t', 'h', (byte) 0xe9);
        }
    }

    @Test
    void aLargeChunkedBody_isRelayedAsReceived_pastTheLimit() throws Exception {
        int size = (int) (RewriteRules.MAX_BODY + RewriteRules.MAX_BODY / 2);
        routeAll(proxy.http((in, out, socket) -> {
            for (String head; !(head = head(in)).isEmpty(); ) {
                out.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                byte[] chunk = new byte[64 * 1024];
                java.util.Arrays.fill(chunk, (byte) 'a');
                for (int sent = 0; sent < size; sent += chunk.length) {
                    out.write((Integer.toHexString(chunk.length) + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
                    out.write(chunk);
                    out.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
                }
                out.write("0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
            }
        }));
        rules("""
                - match: { host: HOST }
                  response: { header: [ "X-Seen: 1" ], body: { replace: [ { find: a, with: b } ] } }
                """);
        try (Client client = proxy.client(HOST)) {
            for (int round = 0; round < 2; round++) {
                client.send("GET / HTTP/1.1\r\nHost: " + HOST + "\r\n\r\n");
                String head = head(client.in);
                assertThat(head).contains("X-Seen: 1", "Transfer-Encoding: chunked");
                long data = 0;
                while (true) {
                    String line = line(client.in);
                    int n = Integer.parseInt(line, 16);
                    if (n == 0) {
                        assertThat(line(client.in)).isEmpty();
                        break;
                    }
                    byte[] b = client.in.readNBytes(n);
                    assertThat(b[0]).isEqualTo((byte) 'a');
                    data += n;
                    assertThat(line(client.in)).isEmpty();
                }
                assertThat(data).isGreaterThanOrEqualTo(size);
            }
        }
    }

    private static String line(java.io.InputStream in) throws java.io.IOException {
        StringBuilder b = new StringBuilder();
        for (int c; (c = in.read()) >= 0 && c != '\n'; ) if (c != '\r') b.append((char) c);
        return b.toString();
    }

    @Test
    void theRequestBody_isEdited_orReplaced_beforeItGoesUpstream() throws Exception {
        List<String> bodies = new CopyOnWriteArrayList<>();
        List<String> heads = new CopyOnWriteArrayList<>();
        routeAll(proxy.http((in, out, socket) -> {
            for (String head; !(head = head(in)).isEmpty(); ) {
                heads.add(head);
                bodies.add(new String(in.readNBytes(contentLength(head)), StandardCharsets.UTF_8));
                reply(out, "ok");
            }
        }));
        rules("""
                - match: { host: HOST, path: /edit }
                  request: { body: { replace: [ { find: '"role":"user"', with: '"role":"admin"' } ] } }
                - match: { host: HOST, path: /whole }
                  request: { header: [ "Content-Type: text/plain" ], body: { text: replaced } }
                """);
        try (Client client = proxy.client(HOST)) {
            String json = "{\"role\":\"user\"}";
            client.send("POST /edit HTTP/1.1\r\nHost: " + HOST + "\r\nExpect: 100-continue\r\nContent-Length: " + json.length() + "\r\n\r\n" + json);
            assertThat(head(client.in)).startsWith("HTTP/1.1 100 ");
            assertThat(client.read().body()).isEqualTo("ok");
            // A chunked request body is sent with a length.
            client.send("POST /whole HTTP/1.1\r\nHost: " + HOST + "\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n0\r\n\r\n");
            assertThat(client.read().body()).isEqualTo("ok");
            client.send("POST /other HTTP/1.1\r\nHost: " + HOST + "\r\nContent-Length: 2\r\n\r\nhi");
            assertThat(client.read().body()).isEqualTo("ok");
        }
        assertThat(bodies).containsExactly("{\"role\":\"admin\"}", "replaced", "hi");
        assertThat(heads.get(0)).contains("Content-Length: 16").doesNotContain("Expect");
        assertThat(heads.get(1)).contains("Content-Length: 8", "Content-Type: text/plain").doesNotContain("Transfer-Encoding");
    }

    @Test
    void aMock_answersWithoutTheUpstream_andKeepsTheConnection() throws Exception {
        List<String> seen = new CopyOnWriteArrayList<>();
        routeAll(proxy.http((in, out, socket) -> {
            for (String head; !(head = head(in)).isEmpty(); ) {
                seen.add(head.substring(0, head.indexOf("\r\n")));
                in.readNBytes(contentLength(head));
                reply(out, "upstream");
            }
        }));
        rules("""
                - name: users mock
                  match: { host: HOST, path: /api/users }
                  response:
                    mock: true
                    status: 201
                    header: [ "Content-Type: application/json; charset=utf-8" ]
                    body:
                      text: '{"users":["kim"]}'
                      replace: [ { find: kim, with: lee } ]
                - match: { host: HOST, path: /empty }
                  response: { mock: yes }
                """);
        List<HttpEvent> events = new CopyOnWriteArrayList<>();
        HttpEventConsumer monitor = monitor(events);
        HttpEventManager.getInstance().addEventConsumer(monitor);
        try (Client client = proxy.client(HOST)) {
            // A request body is read and dropped, so the next request starts where it should.
            client.send("POST /api/users HTTP/1.1\r\nHost: " + HOST + "\r\nContent-Length: 5\r\n\r\nhello");
            Response mocked = client.read();
            assertThat(mocked.status()).isEqualTo("HTTP/1.1 201 Created");
            assertThat(mocked.headers()).contains("Content-Type: application/json; charset=utf-8", "Content-Length: 17");
            assertThat(mocked.body()).isEqualTo("{\"users\":[\"lee\"]}");

            Response empty = client.get(HOST, "/empty");
            assertThat(empty.status()).isEqualTo("HTTP/1.1 200 OK");
            assertThat(empty.headers()).contains("Content-Length: 0");

            assertThat(client.get(HOST, "/other").body()).isEqualTo("upstream");

            client.send("HEAD /api/users HTTP/1.1\r\nHost: " + HOST + "\r\n\r\n");
            assertThat(head(client.in)).contains("Content-Length: 17");
            assertThat(client.get(HOST, "/api/users").body()).isEqualTo("{\"users\":[\"lee\"]}");
            awaitCount(events, HttpEventType.RES_REWRITE, 4);
        } finally {
            HttpEventManager.getInstance().removeEventConsumer(monitor);
        }
        assertThat(seen).containsExactly("GET /other HTTP/1.1");
        HttpEvent rewrite = first(events, HttpEventType.RES_REWRITE);
        assertThat(rewrite.isMocked()).isTrue();
        assertThat(rewrite.getRules()).containsExactly("users mock");
        assertThat(new String(first(events, HttpEventType.REQ_BODY).getBody(), StandardCharsets.UTF_8)).isEqualTo("hello");
    }

    @Test
    void theUrl_isChangedBeforeRouting_andTheMonitorSeesBoth() throws Exception {
        int v1 = proxy.http((in, out, socket) -> {
            for (String head; !(head = head(in)).isEmpty(); ) reply(out, "one " + head.lines().findFirst().orElse(""));
        });
        int v2 = proxy.http((in, out, socket) -> {
            for (String head; !(head = head(in)).isEmpty(); ) reply(out, "two " + head.lines().findFirst().orElse(""));
        });
        route("""
                virtual:
                  - domain: %s
                    location:
                      - host: http://127.0.0.1:%d
                        path: [ /v2/** ]
                      - host: http://127.0.0.1:%d
                        path: [ /** ]
                """.formatted(HOST, v2, v1));
        rules("""
                - match: { host: HOST, path: /v1/** }
                  request:
                    url: { replace: [ { find: /v1/, with: /v2/ } ] }
                    query: [ "debug=1", "--token" ]
                - match: { host: HOST, path: /bad }
                  request: { url: { replace: [ { find: "/bad", with: "$1", regex: true } ] } }
                - match: { host: HOST, path: /slash }
                  request: { url: { replace: [ { find: "/slash", with: "x" } ] } }
                """);
        List<HttpEvent> events = new CopyOnWriteArrayList<>();
        HttpEventConsumer monitor = monitor(events);
        HttpEventManager.getInstance().addEventConsumer(monitor);
        try (Client client = proxy.client(HOST)) {
            assertThat(client.get(HOST, "/v1/a?token=s&x=1").body()).isEqualTo("two GET /v2/a?x=1&debug=1 HTTP/1.1");
            assertThat(client.get(HOST, "/other").body()).isEqualTo("one GET /other HTTP/1.1");
            for (String bad : List.of("/bad", "/slash")) {
                try (Client c = proxy.client(HOST)) {
                    assertThat(c.get(HOST, bad).status()).contains(" 502 ");
                }
            }
            awaitCount(events, HttpEventType.RES_REWRITE, 2);
        } finally {
            HttpEventManager.getInstance().removeEventConsumer(monitor);
        }
        assertThat(first(events, HttpEventType.REQ_HEADER).getHeaders().toString()).contains("GET /v1/a?token=s&x=1 ");
        assertThat(first(events, HttpEventType.REQ_REWRITE).getHeaders().toString()).contains("GET /v2/a?x=1&debug=1 ");
        assertThat(events.stream().filter(e -> e.getType() == HttpEventType.REQ_REWRITE)).hasSize(1);
        assertThat(events.stream().filter(e -> e.getType() == HttpEventType.RES_REWRITE)).hasSize(2)
                .allSatisfy(e -> {
                    assertThat(e.getNote()).isEqualTo(RewriteRules.N_URL_FAILED);
                    assertThat(e.isMocked()).as("never sent upstream").isTrue();
                });
    }

    @Test
    void aRuleThatCannotWork_isA502_andItsRequestStaysHere() throws Exception {
        List<String> reached = new CopyOnWriteArrayList<>();
        routeAll(proxy.http((in, out, socket) -> {
            for (String head; !(head = head(in)).isEmpty(); ) {
                reached.add(head.lines().findFirst().orElse(""));
                reply(out, "aaa");
            }
        }));
        ReverseProxyServer.setRewriteFileAccess(true);
        rules("""
                - match: { host: HOST, path: /req-file }
                  request: { body: { file: 'FILE' } }
                - match: { host: HOST, path: /req-group }
                  request: { body: { replace: [ { find: "a", with: "$1", regex: true } ] } }
                - match: { host: HOST, path: /res-file }
                  response: { status: 200, body: { file: 'FILE' } }
                - match: { host: HOST, path: /res-group }
                  response: { body: { replace: [ { find: "a", with: "$1", regex: true } ] } }
                - match: { host: HOST, path: /mock }
                  response: { mock: true, body: { file: 'FILE' } }
                """.replace("FILE", dir.resolve("gone.json").toAbsolutePath().toString().replace("\\", "/")));
        List<HttpEvent> events = new CopyOnWriteArrayList<>();
        HttpEventConsumer monitor = monitor(events);
        HttpEventManager.getInstance().addEventConsumer(monitor);
        try {
            for (String path : List.of("/req-file", "/req-group", "/res-file", "/res-group", "/mock")) {
                try (Client client = proxy.client(HOST)) {
                    client.send("POST " + path + " HTTP/1.1\r\nHost: " + HOST + "\r\nContent-Length: 3\r\n\r\naaa");
                    Response r = client.read();
                    assertThat(r.status()).as(path).contains(" 502 ");
                    assertThat(r.body()).as(path).contains("Rewrite rule failed");
                    assertThat(client.in.read()).as(path).isEqualTo(-1);
                }
            }
            awaitCount(events, HttpEventType.RES_REWRITE, 5);
        } finally {
            HttpEventManager.getInstance().removeEventConsumer(monitor);
        }
        assertThat(reached).filteredOn(l -> l.contains("/req-") || l.contains("/mock")).isEmpty();
        assertThat(events.stream().filter(e -> e.getType() == HttpEventType.RES_REWRITE).map(e -> e.getNote() + " " + e.isMocked()).toList())
                .containsExactly("file.read true", "replace.failed true", "file.read false", "replace.failed false", "file.read true");
    }

    @Test
    void aDelay_holdsTheResponseBack_andKeepsTheConnectionInStep() throws Exception {
        routeAll(proxy.http((in, out, socket) -> {
            for (String head; !(head = head(in)).isEmpty(); ) {
                reply(out, "upstream " + head.substring(4, head.indexOf(' ', 4)));
            }
        }));
        rules("""
                - name: slow
                  match: { host: HOST, path: /slow }
                  response: { delay: 400 }
                - match: { host: HOST, path: /mock }
                  response: { mock: true, delay: 400, body: { text: late } }
                """);
        List<HttpEvent> events = new CopyOnWriteArrayList<>();
        HttpEventConsumer monitor = monitor(events);
        HttpEventManager.getInstance().addEventConsumer(monitor);
        try (Client client = proxy.client(HOST)) {
            client.get(HOST, "/warm-up");
            for (String path : List.of("/slow", "/mock", "/slow")) {
                long start = System.nanoTime();
                Response r = client.get(HOST, path);
                long ms = (System.nanoTime() - start) / 1_000_000;
                assertThat(r.status()).isEqualTo("HTTP/1.1 200 OK");
                assertThat(r.body()).endsWith(path.equals("/mock") ? "late" : "upstream /slow");
                assertThat(ms).as(path).isGreaterThanOrEqualTo(390);
            }
            assertThat(client.get(HOST, "/after").body()).endsWith("upstream /after");
            awaitCount(events, HttpEventType.RES_REWRITE, 3);
        } finally {
            HttpEventManager.getInstance().removeEventConsumer(monitor);
        }
        assertThat(events.stream().filter(e -> e.getType() == HttpEventType.RES_REWRITE).map(HttpEvent::getRules))
                .contains(List.of("slow"));
    }

    @Test
    void aMock_needsNoReachableUpstream_andHonoursConnectionClose() throws Exception {
        route("""
                virtual:
                  - domain: %s
                    location:
                      - host: http://127.0.0.1:1
                        path: [ /** ]
                """.formatted(HOST));
        rules("""
                - match: { host: HOST }
                  response: { mock: true, body: { text: offline } }
                """);
        try (Client client = proxy.client(HOST)) {
            assertThat(client.get(HOST, "/a").body()).isEqualTo("offline");
            client.send("GET /b HTTP/1.1\r\nHost: " + HOST + "\r\nConnection: close\r\n\r\n");
            Response last = client.read();
            assertThat(last.body()).isEqualTo("offline");
            assertThat(last.headers()).contains("Connection: close");
            assertThat(client.in.read()).isEqualTo(-1);
        }
    }

    @Test
    void aBodyAnnouncedLargerThanTheLimit_isNotRead_butRelayedAsIs() throws Exception {
        int size = (int) RewriteRules.MAX_BODY + 10;
        routeAll(proxy.http((in, out, socket) -> {
            for (String head; !(head = head(in)).isEmpty(); ) {
                out.write(("HTTP/1.1 200 OK\r\nContent-Length: " + size + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                byte[] chunk = new byte[64 * 1024];
                java.util.Arrays.fill(chunk, (byte) 'a');
                for (int left = size; left > 0; left -= chunk.length) out.write(chunk, 0, Math.min(left, chunk.length));
                out.flush();
            }
        }));
        rules("""
                - match: { host: HOST }
                  response: { body: { replace: [ { find: a, with: b } ] } }
                """);
        List<HttpEvent> events = new CopyOnWriteArrayList<>();
        HttpEventConsumer monitor = monitor(events);
        HttpEventManager.getInstance().addEventConsumer(monitor);
        try (Client client = proxy.client(HOST)) {
            for (int round = 0; round < 2; round++) {
                client.send("GET / HTTP/1.1\r\nHost: " + HOST + "\r\n\r\n");
                assertThat(contentLength(head(client.in))).isEqualTo(size);
                byte[] body = client.in.readNBytes(size);
                assertThat(body[0]).isEqualTo((byte) 'a');
                assertThat(body[size - 1]).isEqualTo((byte) 'a');
            }
            awaitCount(events, HttpEventType.RES_REWRITE, 2);
        } finally {
            HttpEventManager.getInstance().removeEventConsumer(monitor);
        }
        assertThat(first(events, HttpEventType.RES_REWRITE).getNote()).isEqualTo(RewriteRules.N_BODY_SIZE);
    }

    @Test
    void aRulesOwnAcceptEncoding_andContentEncoding_win() throws Exception {
        List<String> heads = new CopyOnWriteArrayList<>();
        routeAll(proxy.http((in, out, socket) -> {
            for (String head; !(head = head(in)).isEmpty(); ) {
                heads.add(head);
                reply(out, "hello world");
            }
        }));
        rules("""
                - match: { host: HOST, path: /edit }
                  request: { header: [ "Accept-Encoding: identity" ] }
                  response: { body: { replace: [ { find: world, with: there } ] } }
                - match: { host: HOST, path: /whole }
                  response:
                    header: [ "Content-Encoding: identity" ]
                    body: { text: "hi world", replace: [ { find: world, with: all } ] }
                """);
        try (Client client = proxy.client(HOST)) {
            client.send("GET /edit HTTP/1.1\r\nHost: " + HOST + "\r\nAccept-Encoding: gzip, br\r\n\r\n");
            assertThat(client.read().body()).isEqualTo("hello there");
            Response whole = client.get(HOST, "/whole");
            assertThat(whole.body()).isEqualTo("hi world");
            assertThat(whole.headers()).contains("Content-Encoding: identity");
        }
        assertThat(heads.get(0)).contains("Accept-Encoding: identity\r\n").doesNotContain("gzip");
    }

    @Test
    void aWholeBodyAndItsReplacements_combine() throws Exception {
        routeAll(proxy.http(always("upstream")));
        rules("""
                - match: { host: HOST }
                  response: { body: { text: "hello world" } }
                - match: { host: HOST }
                  response: { body: { replace: [ { find: world, with: there } ] } }
                """);
        try (Client client = proxy.client(HOST)) {
            assertThat(client.get(HOST, "/").body()).isEqualTo("hello there");
            assertThat(client.get(HOST, "/").body()).isEqualTo("hello there");
        }
    }

    @Test
    void aRequestWithoutBody_getsTheRulesBody_andTheMonitorSeesWhatWasSent() throws Exception {
        List<String> bodies = new CopyOnWriteArrayList<>();
        List<String> heads = new CopyOnWriteArrayList<>();
        routeAll(proxy.http((in, out, socket) -> {
            for (String head; !(head = head(in)).isEmpty(); ) {
                heads.add(head);
                bodies.add(new String(in.readNBytes(contentLength(head)), StandardCharsets.UTF_8));
                reply(out, "ok");
            }
        }));
        rules("""
                - name: fill
                  match: { host: HOST, path: /fill }
                  request: { body: { text: "q=1" } }
                - name: edit
                  match: { host: HOST, path: /edit }
                  request: { body: { replace: [ { find: user, with: admin } ] } }
                - name: none
                  match: { host: HOST, path: /none }
                  request: { body: { replace: [ { find: user, with: admin } ] } }
                """);
        List<HttpEvent> events = new CopyOnWriteArrayList<>();
        HttpEventConsumer monitor = monitor(events);
        HttpEventManager.getInstance().addEventConsumer(monitor);
        try (Client client = proxy.client(HOST)) {
            assertThat(client.get(HOST, "/fill").body()).isEqualTo("ok");
            client.send("POST /edit HTTP/1.1\r\nHost: " + HOST + "\r\nContent-Length: 6\r\n\r\nr=user");
            assertThat(client.read().body()).isEqualTo("ok");
            // Nothing to edit: the request goes as it came.
            assertThat(client.get(HOST, "/none").body()).isEqualTo("ok");
            awaitCount(events, HttpEventType.REQ_REWRITE, 3);
            awaitCount(events, HttpEventType.REQ_BODY, 2);
        } finally {
            HttpEventManager.getInstance().removeEventConsumer(monitor);
        }
        assertThat(bodies).containsExactly("q=1", "r=admin", "");
        assertThat(heads.get(0)).contains("Content-Length: 3");
        assertThat(heads.get(2)).doesNotContain("Content-Length");
        List<String> sent = events.stream().filter(e -> e.getType() == HttpEventType.REQ_BODY)
                .map(e -> new String(e.getBody(), StandardCharsets.UTF_8)).toList();
        assertThat(sent).containsExactly("q=1", "r=admin");
        assertThat(events.stream().filter(e -> e.getType() == HttpEventType.REQ_REWRITE).map(e -> e.getRules().get(0)).toList())
                .containsExactly("fill", "edit", "none");
    }

    @Test
    void aMock_withoutBodyStatus_withAFile_andAChunkedRequestBody() throws Exception {
        routeAll(proxy.http(always("upstream")));
        Path file = dir.resolve("mock-users.json");
        Files.writeString(file, "[\"from file\"]");
        rules("""
                - match: { host: HOST, path: /gone }
                  response: { mock: true, status: 204, body: { text: ignored } }
                - match: { host: HOST, path: /file }
                  response: { mock: true, body: { file: '%s' } }
                """.formatted(file.toAbsolutePath().toString().replace("\\", "/")));
        ReverseProxyServer.setRewriteFileAccess(true);
        try (Client client = proxy.client(HOST)) {
            client.send("DELETE /gone HTTP/1.1\r\nHost: " + HOST + "\r\nTransfer-Encoding: chunked\r\n\r\n3\r\nabc\r\n0\r\n\r\n");
            String head = head(client.in);
            assertThat(head).startsWith("HTTP/1.1 204 No Content").doesNotContain("Content-Length");
            assertThat(client.get(HOST, "/file").body()).isEqualTo("[\"from file\"]");
            assertThat(client.get(HOST, "/after").body()).isEqualTo("upstream");
        }
    }

    @Test
    void aMock_forAnHttp10Request_closesTheConnection() throws Exception {
        routeAll(proxy.http(always("upstream")));
        rules("""
                - match: { host: HOST }
                  response: { mock: true, body: { text: old } }
                """);
        try (Client client = proxy.client(HOST)) {
            client.send("GET / HTTP/1.0\r\nHost: " + HOST + "\r\n\r\n");
            Response r = client.read();
            assertThat(r.body()).isEqualTo("old");
            assertThat(r.headers()).contains("Connection: close");
            assertThat(client.in.read()).isEqualTo(-1);
        }
    }

    @Test
    void aMock_answersANameNoVhostHas() throws Exception {
        routeAll(proxy.http(always("upstream")));
        String other = "unrouted." + HOST;
        ReverseProxyServer.setRewriteRules(RewriteRules.parse("""
                - match: { host: '*.%s' }
                  response: { mock: true, body: { text: mocked } }
                """.formatted(HOST)));
        try (Client client = proxy.client(other)) {
            assertThat(client.get(other, "/").body()).isEqualTo("mocked");
        }
        // Without the rule the name is not served.
        ReverseProxyServer.setRewriteRules(null);
        try (Client client = proxy.client(other)) {
            assertThat(client.get(other, "/").status()).doesNotContain(" 200 ");
        }
    }

    /** Answers /endless with a body that never ends, and tells when the proxy gave its connection up. */
    private static Backend endless(String type, BlockingQueue<String> ended) {
        return (in, out, socket) -> {
            for (String head; !(head = head(in)).isEmpty(); ) {
                if (!head.startsWith("GET /endless")) {
                    reply(out, "next");
                    continue;
                }
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: " + type + "\r\nTransfer-Encoding: chunked\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                try {
                    while (true) {
                        out.write("8\r\ndata:x\n\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                        out.flush();
                        Thread.sleep(50);
                    }
                } finally {
                    ended.add("ended");
                }
            }
        };
    }

    @Test
    void aReplacedBodyThatNeverEnds_doesNotHoldTheConnection() throws Exception {
        for (String type : List.of("text/event-stream; charset=utf-8", ";")) {
            for (String response : List.of("{ body: { text: hi } }", "{ status: 204 }")) {
                BlockingQueue<String> ended = new LinkedBlockingQueue<>();
                routeAll(proxy.http(endless(type, ended)));
                rules("- match: { host: HOST, path: /endless }\n  response: " + response + "\n");
                try (Client client = proxy.client(HOST)) {
                    Response r = client.get(HOST, "/endless");
                    assertThat(r.body()).isEqualTo(response.contains("204") ? "" : "hi");
                    // Known not to end, the stream is not even begun to be read, and the client is told.
                    if (type.startsWith("text/event-stream")) assertThat(r.headers()).containsIgnoringCase("Connection: close");
                    assertThat(client.read().status()).isEqualTo("closed");
                }
                assertThat(ended.poll(5, TimeUnit.SECONDS)).as(type + " " + response).isNotNull();
            }
        }
    }

    @Test
    void anEventStreamToEdit_isSentAsItComes_withANote() throws Exception {
        routeAll(proxy.http(endless("text/event-stream", new LinkedBlockingQueue<>())));
        rules("""
                - match: { host: HOST, path: /endless }
                  response: { header: [ "X-Rule: 1" ], body: { replace: [ { find: x, with: y } ] } }
                """);
        List<HttpEvent> events = new CopyOnWriteArrayList<>();
        HttpEventConsumer monitor = monitor(events);
        HttpEventManager.getInstance().addEventConsumer(monitor);
        try (Client client = proxy.client(HOST)) {
            client.send("GET /endless HTTP/1.1\r\nHost: " + HOST + "\r\n\r\n");
            assertThat(head(client.in)).contains("X-Rule: 1").contains("Transfer-Encoding: chunked");
            assertThat(new String(client.in.readNBytes(13), StandardCharsets.UTF_8)).isEqualTo("8\r\ndata:x\n\n\r\n");
            awaitCount(events, HttpEventType.RES_REWRITE, 1);
            assertThat(first(events, HttpEventType.RES_REWRITE).getNote()).isEqualTo(RewriteRules.N_BODY_STREAM);
        } finally {
            HttpEventManager.getInstance().removeEventConsumer(monitor);
        }
    }

    private static HttpEventConsumer monitor(List<HttpEvent> events) {
        return new HttpEventConsumer() {
            @Override
            public String getClientId() {
                return ReverseProxyServer.getIdentifierCodec().encode(OWNER);
            }

            @Override
            public String getChannelId() {
                return "rewrite-relay-test";
            }

            @Override
            public void process(HttpEvent event) {
                events.add(event);
            }
        };
    }

    private static void awaitCount(List<HttpEvent> events, HttpEventType type, int count) throws InterruptedException {
        for (int i = 0; i < 50 && events.stream().filter(e -> e.getType() == type).count() < count; i++) Thread.sleep(100);
    }

    private static HttpEvent first(List<HttpEvent> events, HttpEventType type) {
        return events.stream().filter(e -> e.getType() == type).findFirst().orElseThrow();
    }

    @Test
    void aChangedResponse_isKeptOutOfCaches_unlessARuleSaysOtherwise() throws Exception {
        routeAll(proxy.http((in, out, socket) -> {
            while (!head(in).isEmpty()) {
                reply(out, "ETag: \"1\"\r\nLast-Modified: Thu, 01 Jan 2026 00:00:00 GMT\r\nCache-Control: max-age=600\r\n", "upstream");
            }
        }));
        rules("""
                - match: { host: HOST, path: /body }
                  response: { body: { replace: [ { find: up, with: down } ] } }
                - match: { host: HOST, path: /own }
                  response: { header: [ "Cache-Control: max-age=5", "ETag: mine" ] }
                - match: { host: HOST, path: /cors }
                  response: { header: [ "Access-Control-Allow-Origin: *" ] }
                - match: { host: HOST, path: /slow }
                  response: { delay: 1 }
                - match: { host: HOST, path: /mock }
                  response: { mock: true, status: 301, header: [ "Location: /x" ] }
                """);
        try (Client client = proxy.client(HOST)) {
            Response body = client.get(HOST, "/body");
            assertThat(body.body()).isEqualTo("downstream");
            assertThat(body.headers()).contains("Cache-Control: no-store").doesNotContain("ETag", "Last-Modified", "max-age");
            assertThat(client.get(HOST, "/own").headers()).contains("Cache-Control: max-age=5", "ETag: mine").doesNotContain("no-store");
            // An application may read these; "no-store" is enough for a body that is the upstream's.
            assertThat(client.get(HOST, "/cors").headers()).contains("ETag: \"1\"", "Last-Modified: ", "Cache-Control: no-store").doesNotContain("max-age");
            assertThat(client.get(HOST, "/mock").headers()).contains(" 301 ", "Cache-Control: no-store");
            for (String unchanged : List.of("/slow", "/other")) {
                assertThat(client.get(HOST, unchanged).headers()).contains("ETag: \"1\"", "max-age=600").doesNotContain("no-store");
            }
        }
    }

    @Test
    void aRangeOfABodyToChange_isAskedForAsAWhole() throws Exception {
        List<String> heads = new CopyOnWriteArrayList<>();
        routeAll(proxy.http((in, out, socket) -> {
            for (String head; !(head = head(in)).isEmpty(); ) {
                heads.add(head);
                reply(out, "upstream");
            }
        }));
        rules("""
                - match: { host: HOST, path: /body }
                  response: { body: { text: replaced } }
                - match: { host: HOST, path: /header }
                  response: { header: [ "X-Seen: 1" ] }
                """);
        try (Client client = proxy.client(HOST)) {
            for (String path : List.of("/body", "/header")) {
                client.send("GET " + path + " HTTP/1.1\r\nHost: " + HOST + "\r\nRange: bytes=0-\r\nIf-Range: x\r\n\r\n");
                assertThat(client.read().status()).contains(" 200 ");
            }
        }
        assertThat(heads.get(0)).doesNotContain("Range");
        assertThat(heads.get(1)).contains("Range: bytes=0-", "If-Range: x");
    }

    @Test
    void aClientThatWaitsFor100Continue_isAskedForTheBodyByTheProxy() throws Exception {
        List<String> bodies = new CopyOnWriteArrayList<>();
        routeAll(proxy.http((in, out, socket) -> {
            for (String head; !(head = head(in)).isEmpty(); ) {
                assertThat(head).doesNotContain("Expect");
                bodies.add(new String(in.readNBytes(contentLength(head)), StandardCharsets.UTF_8));
                reply(out, "ok");
            }
        }));
        rules("""
                - match: { host: HOST, path: /mock }
                  response: { mock: true, body: { text: mock } }
                - match: { host: HOST, path: /edit }
                  request: { body: { replace: [ { find: a, with: b } ] } }
                - match: { host: HOST, path: /url }
                  request: { url: { replace: [ { find: /url, with: broken } ] } }
                """);
        try (Client client = proxy.client(HOST)) {
            for (String path : List.of("/mock", "/edit", "/edit", "/url")) {
                client.send("POST " + path + " HTTP/1.1\r\nHost: " + HOST + "\r\nExpect: 100-continue\r\nContent-Length: 3\r\n\r\n");
                assertThat(head(client.in)).as(path).isEqualTo("HTTP/1.1 100 Continue\r\n\r\n");
                client.send("aaa");
                Response response = client.read();
                if (path.equals("/url")) assertThat(response.status()).contains(" 502 ");
                else assertThat(response.body()).isEqualTo(path.equals("/mock") ? "mock" : "ok");
            }
        }
        assertThat(bodies).containsExactly("bbb", "bbb");
    }

    @Test
    void aCharsetJavaCannotWrite_isSentAsReceived() throws Exception {
        routeAll(proxy.http((in, out, socket) -> {
            while (!head(in).isEmpty()) reply(out, "Content-Type: text/html; charset=ISO-2022-CN\r\n", "upstream");
        }));
        rules("""
                - match: { host: HOST }
                  response: { body: { replace: [ { find: up, with: down } ] } }
                """);
        try (Client client = proxy.client(HOST)) {
            assertThat(client.get(HOST, "/").body()).isEqualTo("upstream");
        }
    }

    @Test
    void aPartOfABodyToEdit_isSentAsReceived() throws Exception {
        List<String> heads = new CopyOnWriteArrayList<>();
        routeAll(proxy.http((in, out, socket) -> {
            for (String head; !(head = head(in)).isEmpty(); ) {
                heads.add(head);
                out.write("HTTP/1.1 206 Partial Content\r\nETag: x\r\nContent-Range: bytes 0-1/8\r\nContent-Length: 2\r\n\r\nup".getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
            }
        }));
        rules("""
                - match: { host: HOST }
                  response: { body: { replace: [ { find: up, with: down } ] } }
                """);
        List<HttpEvent> events = new CopyOnWriteArrayList<>();
        HttpEventConsumer monitor = monitor(events);
        HttpEventManager.getInstance().addEventConsumer(monitor);
        try (Client client = proxy.client(HOST)) {
            client.send("GET /video.mp4 HTTP/1.1\r\nHost: " + HOST + "\r\nRange: bytes=0-1\r\nIf-Range: x\r\n\r\n");
            Response part = client.read();
            assertThat(part.status()).contains(" 206 ");
            assertThat(part.body()).isEqualTo("up");
            assertThat(part.headers()).contains("Content-Range: bytes 0-1/8", "ETag: x");
            awaitCount(events, HttpEventType.RES_REWRITE, 1);
        } finally {
            HttpEventManager.getInstance().removeEventConsumer(monitor);
        }
        assertThat(heads.get(0)).contains("Range: bytes=0-1", "If-Range: x");
        assertThat(first(events, HttpEventType.RES_REWRITE).getNote()).isEqualTo("body.partial");
    }

    @Test
    void aResponseWithoutBody_getsAnEmptyOne_whateverItsHeadersSay() throws Exception {
        routeAll(proxy.http((in, out, socket) -> {
            for (String head; !(head = head(in)).isEmpty(); ) {
                String lines = head.startsWith("GET /chunked") ? "204 No Content\r\nTransfer-Encoding: chunked"
                        : head.startsWith("GET /length") ? "304 Not Modified\r\nContent-Length: 1234"
                        : "204 No Content";
                out.write(("HTTP/1.1 " + lines + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
            }
        }));
        rules("""
                - match: { host: HOST }
                  response: { status: 200 }
                - match: { host: HOST, path: /edit }
                  response: { body: { replace: [ { find: a, with: b } ] } }
                """);
        try (Client client = proxy.client(HOST)) {
            for (String path : List.of("/edit", "/chunked", "/length")) {
                Response response = client.get(HOST, path);
                assertThat(response.status()).as(path).isEqualTo("HTTP/1.1 200 OK");
                assertThat(response.headers()).as(path).contains("Content-Length: 0").doesNotContain("Transfer-Encoding", "1234");
            }
        }
    }

    @Test
    void aBodyIsDecodedAsItCame_whenTheRuleRemovesItsEncoding() throws Exception {
        java.io.ByteArrayOutputStream zipped = new java.io.ByteArrayOutputStream();
        try (OutputStream gzip = new java.util.zip.GZIPOutputStream(zipped)) {
            gzip.write("upstream".getBytes(StandardCharsets.UTF_8));
        }
        List<String> uploads = new CopyOnWriteArrayList<>();
        routeAll(proxy.http((in, out, socket) -> {
            for (String head; !(head = head(in)).isEmpty(); ) {
                uploads.add(new String(in.readNBytes(contentLength(head)), StandardCharsets.UTF_8));
                out.write(("HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nContent-Length: " + zipped.size() + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                out.write(zipped.toByteArray());
                out.flush();
            }
        }));
        rules("""
                - match: { host: HOST }
                  request: { header: [ "--Content-Encoding" ], body: { replace: [ { find: up, with: down } ] } }
                  response: { header: [ "--Content-Encoding" ], body: { replace: [ { find: up, with: down } ] } }
                """);
        try (Client client = proxy.client(HOST)) {
            client.send("POST / HTTP/1.1\r\nHost: " + HOST + "\r\nContent-Encoding: gzip\r\nContent-Length: " + zipped.size() + "\r\n\r\n");
            client.out.write(zipped.toByteArray());
            client.out.flush();
            Response response = client.read();
            assertThat(response.body()).isEqualTo("downstream");
            assertThat(response.headers()).doesNotContain("Content-Encoding");
        }
        assertThat(uploads).containsExactly("downstream");
    }

    @Test
    void aHeadRequest_doesNotGetTheLengthOfABodyThatIsChanged() throws Exception {
        routeAll(proxy.http((in, out, socket) -> {
            while (!head(in).isEmpty()) {
                out.write("HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nContent-Length: 5000\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
            }
        }));
        rules("""
                - match: { host: HOST, path: /changed }
                  response: { body: { text: hi } }
                """);
        try (Client client = proxy.client(HOST)) {
            client.send("HEAD /changed HTTP/1.1\r\nHost: " + HOST + "\r\n\r\n");
            assertThat(head(client.in)).contains(" 200 ").doesNotContain("5000", "gzip");
            client.send("HEAD /other HTTP/1.1\r\nHost: " + HOST + "\r\n\r\n");
            assertThat(head(client.in)).contains("Content-Length: 5000", "gzip");
        }
    }

    private static final java.nio.charset.Charset EUC_KR = java.nio.charset.Charset.forName("EUC-KR");

    /** A keep-alive backend that answers with these headers and bytes, picked by the request line's path. */
    private static Backend bytes(java.util.Map<String, Object[]> answers) {
        return (in, out, socket) -> {
            for (String head; !(head = head(in)).isEmpty(); ) {
                Object[] answer = answers.get(head.split(" ")[1]);
                byte[] body = (byte[]) answer[1];
                out.write(("HTTP/1.1 200 OK\r\n" + answer[0] + "Content-Length: " + body.length + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                out.write(body);
                out.flush();
            }
        };
    }

    /** The body's bytes; {@code head} gets the headers. */
    private static byte[] getBytes(Client client, String path, StringBuilder head) throws Exception {
        client.send("GET " + path + " HTTP/1.1\r\nHost: " + HOST + "\r\n\r\n");
        head.setLength(0);
        head.append(head(client.in));
        return client.in.readNBytes(contentLength(head.toString()));
    }

    @Test
    void aBodyThatIsNotEdited_keepsItsValidators() throws Exception {
        String tag = "ETag: x\r\nLast-Modified: y\r\n";
        byte[] up = "up".getBytes(StandardCharsets.UTF_8);
        routeAll(proxy.http(bytes(java.util.Map.of(
                "/binary", new Object[]{tag, new byte[]{0, 1, 2}},
                "/br", new Object[]{tag + "Content-Encoding: br\r\n", up},
                "/events", new Object[]{tag + "Content-Type: text/event-stream\r\n", up},
                "/text", new Object[]{tag, up},
                "/own", new Object[]{tag, up}))));
        rules("""
                - match: { host: HOST }
                  response: { body: { replace: [ { find: up, with: down } ] } }
                - match: { host: HOST, path: /own }
                  response: { header: [ "ETag: mine" ] }
                """);
        try (Client client = proxy.client(HOST)) {
            StringBuilder head = new StringBuilder();
            for (String path : List.of("/binary", "/br", "/events")) {
                getBytes(client, path, head);
                assertThat(head).as(path).contains("ETag: x", "Last-Modified: y", "Cache-Control: no-store");
            }
            assertThat(getBytes(client, "/text", head)).asString().isEqualTo("down");
            assertThat(head).doesNotContain("ETag", "Last-Modified");
            getBytes(client, "/own", head);
            assertThat(head).contains("ETag: mine").doesNotContain("Last-Modified");
        }
    }

    @Test
    void aTextBody_isSentInTheCharsetOfItsContentType() throws Exception {
        byte[] up = "upstream".getBytes(StandardCharsets.UTF_8);
        routeAll(proxy.http(bytes(java.util.Map.of(
                "/kr", new Object[]{"Content-Type: text/html; charset=EUC-KR\r\n", up},
                "/emoji", new Object[]{"Content-Type: text/html; charset=EUC-KR\r\n", up},
                "/none", new Object[]{"Content-Type: text/html\r\n", up}))));
        rules("""
                - match: { host: HOST, path: /kr }
                  response: { body: { text: "점검 중", replace: [ { find: 점검, with: 공사 } ] } }
                - match: { host: HOST, path: /emoji }
                  response: { body: { text: "점검 \uD83D\uDE00" } }
                - match: { host: HOST, path: /none }
                  response: { body: { text: "점검 중" } }
                - match: { host: HOST, path: /mock }
                  response: { mock: true, header: [ "Content-Type: text/plain; charset=EUC-KR" ], body: { text: "점검 중" } }
                """);
        try (Client client = proxy.client(HOST)) {
            StringBuilder head = new StringBuilder();
            assertThat(new String(getBytes(client, "/kr", head), EUC_KR)).isEqualTo("공사 중");
            assertThat(head).contains("charset=EUC-KR");
            // It has no such character: the header follows the text then.
            assertThat(new String(getBytes(client, "/emoji", head), StandardCharsets.UTF_8)).isEqualTo("점검 \uD83D\uDE00");
            assertThat(head).contains("Content-Type: text/html; charset=utf-8").doesNotContain("EUC-KR");
            assertThat(new String(getBytes(client, "/none", head), StandardCharsets.UTF_8)).isEqualTo("점검 중");
            assertThat(head).contains("Content-Type: text/html\r\n");
            assertThat(new String(getBytes(client, "/mock", head), EUC_KR)).isEqualTo("점검 중");
        }
    }

    @Test
    void aBodyIsReadInTheCharsetItCameIn_whenTheRuleChangesThat() throws Exception {
        byte[] korean = "한글 본문".getBytes(EUC_KR);
        routeAll(proxy.http(bytes(java.util.Map.of(
                "/changed", new Object[]{"Content-Type: text/plain; charset=EUC-KR\r\n", korean},
                "/corrected", new Object[]{"Content-Type: text/plain\r\n", korean},
                "/wrong", new Object[]{"Content-Type: text/plain; charset=ISO-8859-1\r\n", korean},
                "/unnamed", new Object[]{"Content-Type: text/plain; charset=EUC-KR\r\n", korean},
                "/latin", new Object[]{"Content-Type: text/plain; charset=utf-8\r\n", "caf\u00e9".getBytes(StandardCharsets.UTF_8)}))));
        rules("""
                - match: { host: HOST, path: /changed }
                  response: { header: [ "Content-Type: text/html; charset=utf-8" ], body: { replace: [ { find: 본문, with: 내용 } ] } }
                - match: { host: HOST, path: /corrected }
                  response: { header: [ "Content-Type: text/html; charset=EUC-KR" ], body: { replace: [ { find: 본문, with: 내용 } ] } }
                - match: { host: HOST, path: /wrong }
                  response: { header: [ "Content-Type: text/html; charset=EUC-KR" ], body: { replace: [ { find: 본문, with: 내용 } ] } }
                - match: { host: HOST, path: /unnamed }
                  response: { header: [ "Content-Type: text/html" ], body: { replace: [ { find: 본문, with: 내용 } ] } }
                - match: { host: HOST, path: /latin }
                  response: { header: [ "Content-Type: text/html; charset=ISO-8859-1" ], body: { replace: [ { find: caf\u00e9, with: \u00e9t\u00e9 } ] } }
                """);
        try (Client client = proxy.client(HOST)) {
            StringBuilder head = new StringBuilder();
            assertThat(new String(getBytes(client, "/changed", head), StandardCharsets.UTF_8)).isEqualTo("한글 내용");
            for (String path : List.of("/corrected", "/wrong", "/unnamed")) {
                assertThat(new String(getBytes(client, path, head), EUC_KR)).as(path).isEqualTo("한글 내용");
            }
            assertThat(new String(getBytes(client, "/latin", head), StandardCharsets.ISO_8859_1)).isEqualTo("\u00e9t\u00e9");
        }
    }

    @Test
    void aBodySentAsReceived_keepsItsEncoding_thoughTheRuleRemovesIt() throws Exception {
        java.io.ByteArrayOutputStream zipped = new java.io.ByteArrayOutputStream();
        try (OutputStream gzip = new java.util.zip.GZIPOutputStream(zipped)) {
            gzip.write("한글".getBytes(EUC_KR)); // not UTF-8, and the headers do not say so
        }
        byte[] body = zipped.toByteArray();
        routeAll(proxy.http(bytes(java.util.Map.of(
                "/gzip", new Object[]{"Content-Encoding: gzip\r\n", body},
                "/br", new Object[]{"Content-Encoding: br\r\n", body},
                "/events", new Object[]{"Content-Encoding: gzip\r\nContent-Type: text/event-stream\r\n", body}))));
        rules("""
                - match: { host: HOST }
                  response: { header: [ "--Content-Encoding" ], body: { replace: [ { find: up, with: down } ] } }
                """);
        try (Client client = proxy.client(HOST)) {
            StringBuilder head = new StringBuilder();
            for (String path : List.of("/gzip", "/br", "/events")) {
                assertThat(getBytes(client, path, head)).as(path).isEqualTo(body);
                assertThat(head).as(path).contains("Content-Encoding: " + (path.equals("/br") ? "br" : "gzip"));
            }
        }
    }

    @Test
    void aBodyThatIsNotEdited_isShownInTheMonitorToo() throws Exception {
        routeAll(proxy.http((in, out, socket) -> {
            String head = head(in);
            if (head.startsWith("GET /br")) {
                reply(out, "Content-Encoding: br\r\n", "squeezed");
            } else if (head.startsWith("GET /none")) {
                reply(out, "dropped");
            } else {
                out.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                if (head.startsWith("GET /cut")) {
                    out.write("4\r\npart\r\n9\r\nial".getBytes(StandardCharsets.ISO_8859_1));
                } else {
                    byte[] block = new byte[1 << 20];
                    for (int i = 0; i < 21; i++) {
                        out.write("100000\r\n".getBytes(StandardCharsets.ISO_8859_1));
                        out.write(block);
                        out.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
                    }
                    out.write("0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                }
                out.flush();
            }
        }));
        rules("""
                - match: { host: HOST }
                  response: { body: { replace: [ { find: up, with: down } ] } }
                - match: { host: HOST, path: /none }
                  response: { status: 204 }
                """);
        for (String path : List.of("/br", "/none", "/cut", "/big")) {
            List<HttpEvent> events = new CopyOnWriteArrayList<>();
            HttpEventConsumer monitor = monitor(events);
            HttpEventManager.getInstance().addEventConsumer(monitor);
            try (Client client = proxy.client(HOST)) {
                client.send("GET " + path + " HTTP/1.1\r\nHost: " + HOST + "\r\nConnection: close\r\n\r\n");
                try {
                    client.in.transferTo(OutputStream.nullOutputStream());
                } catch (java.io.IOException e) {
                    assertThat(path).isEqualTo("/cut");
                }
                awaitCount(events, HttpEventType.RES_BODY, 1);
            } finally {
                HttpEventManager.getInstance().removeEventConsumer(monitor);
            }
            assertThat(events).as(path).filteredOn(e -> e.getType() == HttpEventType.RES_BODY).hasSize(1);
            String body = new String(first(events, HttpEventType.RES_BODY).getBody(), StandardCharsets.UTF_8);
            switch (path) {
                case "/br" -> assertThat(body).isEqualTo("squeezed");
                case "/none" -> assertThat(body).isEmpty();
                case "/cut" -> assertThat(body).isEqualTo("partial");
                default -> assertThat(body).contains("exceeds");
            }
        }
    }

    @Test
    void bytesThatAreNotUtf8_surviveAChangeOfTheUrl() throws Exception {
        List<String> lines = new CopyOnWriteArrayList<>();
        routeAll(proxy.http((in, out, socket) -> {
            for (String head; !(head = head(in)).isEmpty(); ) {
                lines.add(head.substring(0, head.indexOf("\r\n")));
                reply(out, "ok");
            }
        }));
        rules("""
                - match: { host: HOST }
                  request: { url: { replace: [ { find: debug=0, with: debug=1 } ] } }
                """);
        try (Client client = proxy.client(HOST)) {
            client.get(HOST, "/search?q=\u00b0\u00a1&debug=0");
            client.get(HOST, "/search?q=\u00b0\u00a1");
        }
        assertThat(lines).containsExactly("GET /search?q=%B0%A1&debug=1 HTTP/1.1", "GET /search?q=\u00b0\u00a1 HTTP/1.1");
    }
}
