package de.aschoerk.assistant.tools;

import de.aschoerk.assistant.config.AppProperties;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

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
}
