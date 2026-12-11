package de.aschoerk.assistant.tools;

import com.github.tomakehurst.wiremock.junit5.WireMockRuntimeInfo;
import com.github.tomakehurst.wiremock.junit5.WireMockTest;
import de.aschoerk.assistant.config.AppProperties;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.stubFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.verify;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests for the real HTTP transport of {@link WebFetchTools} against a WireMock server.
 *
 * <p>{@link WebFetchTools#send} is called directly with the loopback address, so the
 * SSRF guard (which would refuse loopback) is bypassed on purpose: these tests cover the
 * socket, the HTTP/1.1 request line, the {@code Host} header and the response parsing,
 * not the address validation.</p>
 */
@WireMockTest
class WebFetchToolsWireMockTest {

    private static WebFetchTools tools() {
        return new WebFetchTools(new AppProperties());
    }

    private static AppProperties.Fetch settings() {
        return new AppProperties().getFetch();
    }

    private static URI uri(WireMockRuntimeInfo wm, String path) {
        return URI.create(wm.getHttpBaseUrl() + path);
    }

    @Test
    void sendFetchesAPlainTextPage(WireMockRuntimeInfo wm) throws Exception {
        stubFor(get(urlPathEqualTo("/hello")).willReturn(aResponse()
            .withStatus(200)
            .withHeader("Content-Type", "text/plain; charset=utf-8")
            .withBody("hello from wiremock")));

        WebFetchTools.FetchResponse response = tools().send(
            uri(wm, "/hello"), InetAddress.getLoopbackAddress(), settings());

        assertThat(response.status()).isEqualTo(200);
        assertThat(response.firstHeader("content-type")).contains("text/plain");
        assertThat(new String(response.body(), StandardCharsets.UTF_8)).isEqualTo("hello from wiremock");

        verify(getRequestedFor(urlPathEqualTo("/hello")));
    }

    @Test
    void sendSendsThePathAndQuery(WireMockRuntimeInfo wm) throws Exception {
        stubFor(get(urlPathEqualTo("/search")).willReturn(aResponse()
            .withStatus(200)
            .withHeader("Content-Type", "text/plain")
            .withBody("ok")));

        tools().send(uri(wm, "/search?q=spring&page=2"),
            InetAddress.getLoopbackAddress(), settings());

        verify(getRequestedFor(urlPathEqualTo("/search"))
            .withQueryParam("q", com.github.tomakehurst.wiremock.client.WireMock.equalTo("spring"))
            .withQueryParam("page", com.github.tomakehurst.wiremock.client.WireMock.equalTo("2")));
    }

    @Test
    void sendReturnsTheRedirectStatusAndLocation(WireMockRuntimeInfo wm) throws Exception {
        stubFor(get(urlPathEqualTo("/old")).willReturn(aResponse()
            .withStatus(302)
            .withHeader("Location", "/new")));

        WebFetchTools.FetchResponse response = tools().send(
            uri(wm, "/old"), InetAddress.getLoopbackAddress(), settings());

        assertThat(response.status()).isEqualTo(302);
        assertThat(response.firstHeader("location")).isEqualTo("/new");
    }

    @Test
    void sendReadsAChunkedResponse(WireMockRuntimeInfo wm) throws Exception {
        stubFor(get(urlPathEqualTo("/chunked")).willReturn(aResponse()
            .withStatus(200)
            .withHeader("Content-Type", "text/plain")
            .withHeader("Transfer-Encoding", "chunked")
            .withBody("chunked body")));

        WebFetchTools.FetchResponse response = tools().send(
            uri(wm, "/chunked"), InetAddress.getLoopbackAddress(), settings());

        assertThat(new String(response.body(), StandardCharsets.UTF_8)).isEqualTo("chunked body");
    }

    @Test
    void sendReportsANotFoundStatus(WireMockRuntimeInfo wm) throws Exception {
        stubFor(get(urlPathEqualTo("/missing")).willReturn(aResponse().withStatus(404)));

        WebFetchTools.FetchResponse response = tools().send(
            uri(wm, "/missing"), InetAddress.getLoopbackAddress(), settings());

        assertThat(response.status()).isEqualTo(404);
    }

    @Test
    void fetchUrlRefusesLoopbackBeforeSending(WireMockRuntimeInfo wm) {
        // The full fetchUrl path still applies the SSRF guard, so a loopback URL is
        // refused even though a server is listening there.
        String out = tools().fetchUrl(wm.getHttpBaseUrl() + "/hello");

        assertThat(out).contains("private or local");
    }
}
