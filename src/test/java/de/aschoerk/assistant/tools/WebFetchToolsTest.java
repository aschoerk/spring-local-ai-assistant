package de.aschoerk.assistant.tools;

import de.aschoerk.assistant.config.AppProperties;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for {@link WebFetchTools}. The network is not touched: the SSRF guard and
 * the HTML-to-text extraction are tested directly.
 */
class WebFetchToolsTest {

    private static WebFetchTools tools() {
        return new WebFetchTools(new AppProperties());
    }

    private static AppProperties.Fetch settings() {
        return new AppProperties().getFetch();
    }

    // ------------------------------------------------------------------ SSRF guard

    @Test
    void refusesNonHttpSchemes() {
        assertThat(tools().validateTarget(URI.create("file:///etc/passwd"), settings()))
            .contains("only http and https");
        assertThat(tools().validateTarget(URI.create("ftp://example.com/x"), settings()))
            .contains("only http and https");
    }

    @Test
    void refusesLoopbackAndPrivateAddresses() {
        assertThat(tools().validateTarget(URI.create("http://127.0.0.1/"), settings()))
            .contains("private or local");
        assertThat(tools().validateTarget(URI.create("http://localhost/"), settings()))
            .contains("private or local");
        assertThat(tools().validateTarget(URI.create("http://10.0.0.1/"), settings()))
            .contains("private or local");
        assertThat(tools().validateTarget(URI.create("http://192.168.1.1/"), settings()))
            .contains("private or local");
        assertThat(tools().validateTarget(URI.create("http://169.254.169.254/"), settings()))
            .contains("private or local");
    }

    @Test
    void refusesAdditionalReservedRanges() {
        // 0.0.0.0/8, 100.64/10, 198.18/15 and the IPv4-mapped IPv6 form.
        assertThat(tools().validateTarget(URI.create("http://0.0.0.0/"), settings()))
            .contains("private or local");
        assertThat(tools().validateTarget(URI.create("http://100.64.0.1/"), settings()))
            .contains("private or local");
        assertThat(tools().validateTarget(URI.create("http://198.18.0.1/"), settings()))
            .contains("private or local");
        assertThat(tools().validateTarget(URI.create("http://[::ffff:127.0.0.1]/"), settings()))
            .contains("private or local");
    }

    @Test
    void resolvePinsTheValidatedAddress() {
        // A public literal address must resolve to exactly that address, so the caller
        // connects to the checked IP instead of resolving the host again.
        WebFetchTools.Target target = tools().resolve(URI.create("http://93.184.216.34/"), settings());

        assertThat(target.error()).isNull();
        assertThat(target.ip().getHostAddress()).isEqualTo("93.184.216.34");
    }

    @Test
    void refusesHostsOnTheDenyList() {
        AppProperties.Fetch s = settings();
        s.setDenylist("example.com");
        assertThat(tools().validateTarget(URI.create("http://example.com/"), s))
            .contains("deny list");
        assertThat(tools().validateTarget(URI.create("http://sub.example.com/"), s))
            .contains("deny list");
    }

    @Test
    void refusesHostsNotOnTheAllowList() {
        AppProperties.Fetch s = settings();
        s.setAllowlist("wikipedia.org");
        assertThat(tools().validateTarget(URI.create("http://example.com/"), s))
            .contains("not on the allow list");
        // A public host on the allow list passes the host checks (DNS may still fail offline,
        // so only assert that it is not rejected for the allow list).
        String result = tools().validateTarget(URI.create("http://en.wikipedia.org/"), s);
        assertThat(result == null || !result.contains("allow list")).isTrue();
    }

    // ---------------------------------------------------------------- extraction

    @Test
    void extractsReadableTextFromHtml() {
        String html = """
            <html><head><title>T</title><style>.x{}</style></head>
            <body><nav>menu</nav><main><h1>Heading</h1><p>Hello   world</p>
            <script>alert(1)</script></main><footer>foot</footer></body></html>
            """;
        String out = tools().extract(URI.create("https://example.org/a"), "text/html; charset=utf-8",
            html.getBytes(StandardCharsets.UTF_8), settings());

        assertThat(out).contains("Heading");
        assertThat(out).contains("Hello world");
        assertThat(out).doesNotContain("alert(1)");
        assertThat(out).doesNotContain("menu");
        assertThat(out).doesNotContain("foot");
    }

    @Test
    void returnsPlainTextAsIs() {
        String out = tools().extract(URI.create("https://example.org/a.txt"), "text/plain",
            "line one\nline two".getBytes(StandardCharsets.UTF_8), settings());

        assertThat(out).contains("line one");
        assertThat(out).contains("line two");
    }

    @Test
    void refusesBinaryContentTypes() {
        String out = tools().extract(URI.create("https://example.org/a.pdf"), "application/pdf",
            new byte[]{1, 2, 3}, settings());

        assertThat(out).contains("unsupported content type");
    }

    @Test
    void truncatesToTheConfiguredLimit() {
        AppProperties.Fetch s = settings();
        s.setMaxChars(500);
        String body = "x".repeat(2000);
        String out = tools().extract(URI.create("https://example.org/a.txt"), "text/plain",
            body.getBytes(StandardCharsets.UTF_8), s);

        assertThat(out).contains("[truncated]");
        assertThat(out.length()).isLessThan(1000);
    }

    @Test
    void reportsDisabledTool() {
        AppProperties props = new AppProperties();
        props.getFetch().setEnabled(false);
        String out = new WebFetchTools(props).fetchUrl("https://example.org/");

        assertThat(out).contains("disabled");
    }

    @Test
    void rejectsBlankAndMalformedUrls() {
        assertThat(tools().fetchUrl(null)).contains("must not be empty");
        assertThat(tools().fetchUrl("   ")).contains("must not be empty");
        assertThat(tools().fetchUrl("http://exa mple.org/")).contains("not a valid URL");
    }

    @Test
    void refusesUrlsWithoutAHost() {
        assertThat(tools().validateTarget(URI.create("http:///path"), settings()))
            .contains("no host");
    }

    @Test
    void refusesUnresolvableHosts() {
        // .invalid is reserved by RFC 2606 and never resolves.
        assertThat(tools().validateTarget(URI.create("http://does-not-exist.invalid/"), settings()))
            .contains("could not resolve host");
    }

    @Test
    void allowAndDenyListsIgnoreALeadingDotAndCase() {
        AppProperties.Fetch s = settings();
        s.setDenylist(".Example.COM");
        assertThat(tools().validateTarget(URI.create("http://example.com/"), s))
            .contains("deny list");
        assertThat(tools().validateTarget(URI.create("http://deep.sub.example.com/"), s))
            .contains("deny list");
        // A host that merely ends with the same letters is not a subdomain.
        assertThat(tools().validateTarget(URI.create("http://notexample.invalid/"), s))
            .doesNotContain("deny list");
    }

    @Test
    void aBlankAllowlistBehavesLikeNoAllowlist() {
        AppProperties.Fetch s = settings();
        s.setAllowlist("   ");
        assertThat(tools().validateTarget(URI.create("http://127.0.0.1/"), s))
            .contains("private or local");
    }

    // ------------------------------------------------------------- HTTP parsing

    @Test
    void parsesAStatusLineAndHeaders() throws IOException {
        String raw = "HTTP/1.1 200 OK\r\n"
            + "Content-Type: text/html; charset=utf-8\r\n"
            + "X-Multi: one\r\n"
            + "X-Multi: two\r\n"
            + "Content-Length: 5\r\n\r\n"
            + "hello";
        WebFetchTools.FetchResponse response = WebFetchTools.readResponse(
            new ByteArrayInputStream(raw.getBytes(StandardCharsets.ISO_8859_1)), 1024);

        assertThat(response.status()).isEqualTo(200);
        assertThat(response.firstHeader("content-type")).isEqualTo("text/html; charset=utf-8");
        assertThat(response.headers().get("x-multi")).containsExactly("one", "two");
        assertThat(new String(response.body(), StandardCharsets.UTF_8)).isEqualTo("hello");
    }

    @Test
    void readsAChunkedBody() throws IOException {
        String raw = "HTTP/1.1 200 OK\r\n"
            + "Transfer-Encoding: chunked\r\n\r\n"
            + "5\r\nhello\r\n"
            + "6\r\n world\r\n"
            + "0\r\n\r\n";
        WebFetchTools.FetchResponse response = WebFetchTools.readResponse(
            new ByteArrayInputStream(raw.getBytes(StandardCharsets.ISO_8859_1)), 1024);

        assertThat(new String(response.body(), StandardCharsets.UTF_8)).isEqualTo("hello world");
    }

    @Test
    void readsABodyWithoutContentLengthUntilEof() throws IOException {
        String raw = "HTTP/1.1 200 OK\r\n\r\nall of it";
        WebFetchTools.FetchResponse response = WebFetchTools.readResponse(
            new ByteArrayInputStream(raw.getBytes(StandardCharsets.ISO_8859_1)), 1024);

        assertThat(new String(response.body(), StandardCharsets.UTF_8)).isEqualTo("all of it");
    }

    @Test
    void capsTheBodyAtMaxBytes() throws IOException {
        String raw = "HTTP/1.1 200 OK\r\n\r\n" + "x".repeat(5000);
        WebFetchTools.FetchResponse response = WebFetchTools.readResponse(
            new ByteArrayInputStream(raw.getBytes(StandardCharsets.ISO_8859_1)), 100);

        assertThat(response.body()).hasSize(100);
    }

    @Test
    void decodesAGzippedBody() throws IOException {
        ByteArrayOutputStream gz = new ByteArrayOutputStream();
        try (GZIPOutputStream out = new GZIPOutputStream(gz)) {
            out.write("compressed text".getBytes(StandardCharsets.UTF_8));
        }
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        raw.write(("HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nContent-Length: "
            + gz.size() + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
        raw.write(gz.toByteArray());

        WebFetchTools.FetchResponse response = WebFetchTools.readResponse(
            new ByteArrayInputStream(raw.toByteArray()), 1024);

        assertThat(new String(response.body(), StandardCharsets.UTF_8)).isEqualTo("compressed text");
    }

    @Test
    void rejectsAnEmptyOrMalformedResponse() {
        assertThatThrownBy(() -> WebFetchTools.readResponse(
            new ByteArrayInputStream(new byte[0]), 1024))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("empty response");
        assertThatThrownBy(() -> WebFetchTools.readResponse(
            new ByteArrayInputStream("garbage\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1)), 1024))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("malformed status line");
    }

    // ---------------------------------------------------------------- extraction

    @Test
    void extractsTextFromJsonAndXml() {
        String json = "{\"a\":1}";
        assertThat(tools().extract(URI.create("https://example.org/a.json"), "application/json",
            json.getBytes(StandardCharsets.UTF_8), settings())).contains("{\"a\":1}");
        assertThat(tools().extract(URI.create("https://example.org/a.xml"), "text/xml",
            "<a>1</a>".getBytes(StandardCharsets.UTF_8), settings())).contains("<a>1</a>");
    }

    @Test
    void treatsAMissingContentTypeAsText() {
        String out = tools().extract(URI.create("https://example.org/a"), "",
            "plain body".getBytes(StandardCharsets.UTF_8), settings());

        assertThat(out).contains("plain body");
    }

    @Test
    void honoursTheDeclaredCharset() {
        String out = tools().extract(URI.create("https://example.org/a.txt"),
            "text/plain; charset=ISO-8859-1",
            "gr\u00fc\u00dfe".getBytes(StandardCharsets.ISO_8859_1), settings());

        assertThat(out).contains("grüße");
    }

    @Test
    void fallsBackToUtf8ForAnUnknownCharset() {
        String out = tools().extract(URI.create("https://example.org/a.txt"),
            "text/plain; charset=no-such-charset",
            "hello".getBytes(StandardCharsets.UTF_8), settings());

        assertThat(out).contains("hello");
    }

    @Test
    void reportsAPageWithoutReadableText() {
        String out = tools().extract(URI.create("https://example.org/a"), "text/html",
            "<html><body><script>x()</script></body></html>".getBytes(StandardCharsets.UTF_8),
            settings());

        assertThat(out).contains("no readable text");
    }

    @Test
    void fallsBackToTheBodyWhenThereIsNoMainElement() {
        String out = tools().extract(URI.create("https://example.org/a"), "text/html",
            "<html><body><p>just a paragraph</p></body></html>".getBytes(StandardCharsets.UTF_8),
            settings());

        assertThat(out).contains("just a paragraph");
    }

    // ---------------------------------------------------------------- redirects

    /**
     * A {@link WebFetchTools} whose DNS resolution and transport are stubbed, so the
     * redirect loop in {@link WebFetchTools#fetchUrl(String)} can be exercised without
     * touching the network. Each requested URI is recorded and answered from a script.
     */
    private static final class StubFetch extends WebFetchTools {
        /** URI -> response (or exception) to return for that hop. */
        private final Map<String, Object> script = new LinkedHashMap<>();
        private final List<String> requested = new ArrayList<>();
        private final List<String> resolved = new ArrayList<>();
        private String blockedHost;

        StubFetch(AppProperties props) {
            super(props);
        }

        StubFetch respond(String uri, int status, String location, String contentType, String body) {
            Map<String, List<String>> headers = new LinkedHashMap<>();
            if (location != null) {
                headers.put("location", List.of(location));
            }
            if (contentType != null) {
                headers.put("content-type", List.of(contentType));
            }
            script.put(uri, new FetchResponse(status, headers,
                body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8)));
            return this;
        }

        StubFetch fail(String uri, IOException error) {
            script.put(uri, error);
            return this;
        }

        StubFetch blockHost(String host) {
            this.blockedHost = host;
            return this;
        }

        @Override
        Target resolve(URI uri, AppProperties.Fetch settings) {
            resolved.add(uri.toString());
            if (blockedHost != null && blockedHost.equals(uri.getHost())) {
                return new Target(null, "Fetch refused: " + uri.getHost() + " is on the deny list.");
            }
            try {
                return new Target(InetAddress.getByName("93.184.216.34"), null);
            } catch (Exception e) {
                return new Target(null, "Fetch failed: could not resolve host.");
            }
        }

        @Override
        FetchResponse send(URI uri, InetAddress ip, AppProperties.Fetch settings) throws IOException {
            requested.add(uri.toString());
            Object answer = script.get(uri.toString());
            if (answer == null) {
                throw new IOException("no stub for " + uri);
            }
            if (answer instanceof IOException error) {
                throw error;
            }
            return (FetchResponse) answer;
        }
    }

    private static StubFetch stub() {
        return new StubFetch(new AppProperties());
    }

    @Test
    void followsARedirectToTheFinalPage() {
        StubFetch fetch = stub()
            .respond("http://example.org/old", 301, "http://example.org/new", null, null)
            .respond("http://example.org/new", 200, null, "text/plain", "final body");

        String out = fetch.fetchUrl("http://example.org/old");

        assertThat(out).contains("final body");
        assertThat(fetch.requested).containsExactly(
            "http://example.org/old", "http://example.org/new");
        // Every hop is validated again before it is fetched.
        assertThat(fetch.resolved).containsExactly(
            "http://example.org/old", "http://example.org/new");
    }

    @Test
    void resolvesARelativeLocationAgainstTheCurrentUrl() {
        StubFetch fetch = stub()
            .respond("http://example.org/a/b", 302, "/c/d", null, null)
            .respond("http://example.org/c/d", 200, null, "text/plain", "relative ok");

        String out = fetch.fetchUrl("http://example.org/a/b");

        assertThat(out).contains("relative ok");
        assertThat(fetch.requested).containsExactly(
            "http://example.org/a/b", "http://example.org/c/d");
    }

    @Test
    void followsUpToThreeRedirects() {
        StubFetch fetch = stub()
            .respond("http://example.org/0", 302, "http://example.org/1", null, null)
            .respond("http://example.org/1", 302, "http://example.org/2", null, null)
            .respond("http://example.org/2", 302, "http://example.org/3", null, null)
            .respond("http://example.org/3", 200, null, "text/plain", "made it");

        assertThat(fetch.fetchUrl("http://example.org/0")).contains("made it");
        assertThat(fetch.requested).hasSize(4);
    }

    @Test
    void refusesMoreThanThreeRedirects() {
        StubFetch fetch = stub()
            .respond("http://example.org/0", 302, "http://example.org/1", null, null)
            .respond("http://example.org/1", 302, "http://example.org/2", null, null)
            .respond("http://example.org/2", 302, "http://example.org/3", null, null)
            .respond("http://example.org/3", 302, "http://example.org/4", null, null);

        String out = fetch.fetchUrl("http://example.org/0");

        assertThat(out).contains("too many redirects");
        // The fourth hop is never fetched.
        assertThat(fetch.requested).doesNotContain("http://example.org/4");
    }

    @Test
    void reportsARedirectWithoutALocationHeader() {
        StubFetch fetch = stub()
            .respond("http://example.org/old", 302, null, null, null);

        assertThat(fetch.fetchUrl("http://example.org/old"))
            .contains("HTTP 302 without a Location header");
    }

    @Test
    void revalidatesTheRedirectTargetAndRefusesABlockedHost() {
        StubFetch fetch = stub()
            .respond("http://example.org/old", 302, "http://evil.example/", null, null)
            .blockHost("evil.example");

        String out = fetch.fetchUrl("http://example.org/old");

        assertThat(out).contains("deny list");
        // The blocked target is never fetched.
        assertThat(fetch.requested).containsExactly("http://example.org/old");
    }

    @Test
    void reportsANonSuccessStatus() {
        StubFetch fetch = stub()
            .respond("http://example.org/missing", 404, null, "text/plain", "nope");

        assertThat(fetch.fetchUrl("http://example.org/missing"))
            .contains("Fetch failed: HTTP 404");
    }

    @Test
    void reportsATimeout() {
        StubFetch fetch = stub()
            .fail("http://example.org/slow", new SocketTimeoutException("read timed out"));

        assertThat(fetch.fetchUrl("http://example.org/slow"))
            .contains("timed out after");
    }

    @Test
    void reportsATransportError() {
        StubFetch fetch = stub()
            .fail("http://example.org/broken", new IOException("connection reset"));

        assertThat(fetch.fetchUrl("http://example.org/broken"))
            .contains("Fetch failed")
            .contains("connection reset");
    }

    @Test
    void extractsTheFinalPageAfterARedirect() {
        StubFetch fetch = stub()
            .respond("http://example.org/old", 308, "http://example.org/new", null, null)
            .respond("http://example.org/new", 200, null, "text/html",
                "<html><body><main><p>redirected html</p></main></body></html>");

        String out = fetch.fetchUrl("http://example.org/old");

        assertThat(out).contains("redirected html");
        // The reported URL is the final one, not the original.
        assertThat(out).contains("http://example.org/new");
    }

    // ---------------------------------------------------------------- real transport

    /**
     * A one-shot HTTP server on loopback. It records the raw request it received and
     * answers with a canned response, so the real {@link WebFetchTools#send} can be
     * exercised without leaving the machine.
     */
    private static final class OneShotServer implements AutoCloseable {
        private final ServerSocket server;
        private final CompletableFuture<String> request = new CompletableFuture<>();
        private final Thread thread;

        OneShotServer(String rawResponse) throws IOException {
            this.server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
            this.thread = new Thread(() -> {
                try (Socket socket = server.accept()) {
                    InputStream in = socket.getInputStream();
                    ByteArrayOutputStream buffer = new ByteArrayOutputStream();
                    int b;
                    while ((b = in.read()) != -1) {
                        buffer.write(b);
                        byte[] bytes = buffer.toByteArray();
                        int n = bytes.length;
                        if (n >= 4 && bytes[n - 4] == '\r' && bytes[n - 3] == '\n'
                            && bytes[n - 2] == '\r' && bytes[n - 1] == '\n') {
                            break;
                        }
                    }
                    request.complete(buffer.toString(StandardCharsets.ISO_8859_1));
                    OutputStream out = socket.getOutputStream();
                    out.write(rawResponse.getBytes(StandardCharsets.ISO_8859_1));
                    out.flush();
                } catch (IOException ignored) {
                    // The client may close early; the test asserts on the request instead.
                }
            });
            thread.setDaemon(true);
            thread.start();
        }

        int port() {
            return server.getLocalPort();
        }

        String awaitRequest() throws Exception {
            return request.get(5, TimeUnit.SECONDS);
        }

        @Override
        public void close() throws IOException {
            server.close();
        }
    }

    @Test
    void sendSpeaksHttp11ToTheGivenAddress() throws Exception {
        String raw = "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 2\r\n\r\nhi";
        try (OneShotServer server = new OneShotServer(raw)) {
            WebFetchTools.FetchResponse response = tools().send(
                URI.create("http://127.0.0.1:" + server.port() + "/a/b?x=1"),
                InetAddress.getLoopbackAddress(), settings());

            assertThat(response.status()).isEqualTo(200);
            assertThat(new String(response.body(), StandardCharsets.UTF_8)).isEqualTo("hi");

            String request = server.awaitRequest();
            assertThat(request).startsWith("GET /a/b?x=1 HTTP/1.1\r\n");
            assertThat(request).contains("Host: 127.0.0.1:" + server.port());
            assertThat(request).contains("Connection: close");
            assertThat(request).contains("User-Agent: spring-local-ai-assistant");
        }
    }

    @Test
    void sendUsesSlashWhenTheUrlHasNoPath() throws Exception {
        String raw = "HTTP/1.1 204 No Content\r\n\r\n";
        try (OneShotServer server = new OneShotServer(raw)) {
            WebFetchTools.FetchResponse response = tools().send(
                URI.create("http://127.0.0.1:" + server.port()),
                InetAddress.getLoopbackAddress(), settings());

            assertThat(response.status()).isEqualTo(204);
            assertThat(server.awaitRequest()).startsWith("GET / HTTP/1.1\r\n");
        }
    }

    @Test
    void sendPropagatesAConnectionFailure() throws Exception {
        int closedPort;
        try (ServerSocket probe = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            closedPort = probe.getLocalPort();
        }

        assertThatThrownBy(() -> tools().send(
            URI.create("http://127.0.0.1:" + closedPort + "/"),
            InetAddress.getLoopbackAddress(), settings()))
            .isInstanceOf(IOException.class);
    }
}
