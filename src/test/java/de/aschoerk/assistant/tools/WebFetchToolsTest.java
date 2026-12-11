package de.aschoerk.assistant.tools;

import de.aschoerk.assistant.config.AppProperties;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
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
}
