package de.aschoerk.assistant.tools;

import com.github.tomakehurst.wiremock.junit5.WireMockRuntimeInfo;
import com.github.tomakehurst.wiremock.junit5.WireMockTest;
import de.aschoerk.assistant.config.AppProperties;
import org.junit.jupiter.api.Test;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.stubFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.verify;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link WebSearchTools} against a WireMock stand-in for the
 * SearXNG JSON API.
 */
@WireMockTest
class WebSearchToolsWireMockTest {

    private static WebSearchTools tools(String baseUrl) {
        AppProperties props = new AppProperties();
        props.getSearch().setBaseUrl(baseUrl);
        props.getSearch().setMaxResults(5);
        props.getSearch().setLanguage("en");
        props.getSearch().setCategories("general");
        return new WebSearchTools(props);
    }

    @Test
    void formatsResultsAndDropsDuplicatesAndNonHttpUrls(WireMockRuntimeInfo wm) {
        stubFor(get(urlPathEqualTo("/search")).willReturn(okJson("""
            {
              "results": [
                {"url": "https://a.example/1", "title": "Alpha", "content": "first result"},
                {"url": "javascript:alert(1)", "title": "Evil", "content": "should be filtered"},
                {"url": "https://a.example/1", "title": "Alpha duplicate", "content": "duplicate"},
                {"url": "https://b.example/2", "title": "Beta", "content": "second result"}
              ],
              "answers": ["Direct answer"],
              "suggestions": ["related one", "related two"]
            }
            """)));

        String out = tools(wm.getHttpBaseUrl()).webSearch("spring", null);

        assertThat(out).contains("(2 shown)");
        assertThat(out).contains("Alpha");
        assertThat(out).contains("https://a.example/1");
        assertThat(out).contains("Beta");
        assertThat(out).contains("https://b.example/2");
        assertThat(out).doesNotContain("Evil");
        assertThat(out).doesNotContain("should be filtered");
        assertThat(out).contains("Direct answers");
        assertThat(out).contains("Direct answer");
        assertThat(out).contains("Related queries");

        verify(getRequestedFor(urlPathEqualTo("/search"))
            .withQueryParam("q", equalTo("spring"))
            .withQueryParam("format", equalTo("json"))
            .withQueryParam("language", equalTo("en"))
            .withQueryParam("categories", equalTo("general")));
    }

    @Test
    void reportsJsonApiHintOn403(WireMockRuntimeInfo wm) {
        stubFor(get(urlPathEqualTo("/search")).willReturn(aResponse()
            .withStatus(403)
            .withHeader("Content-Type", "text/html")
            .withBody("<html>Forbidden</html>")));

        String out = tools(wm.getHttpBaseUrl()).webSearch("anything", null);

        assertThat(out).contains("HTTP 403");
        assertThat(out).contains("search.formats");
    }

    @Test
    void reportsRateLimitingOn429(WireMockRuntimeInfo wm) {
        stubFor(get(urlPathEqualTo("/search")).willReturn(aResponse().withStatus(429)));

        String out = tools(wm.getHttpBaseUrl()).webSearch("anything", null);

        assertThat(out).contains("HTTP 429");
        assertThat(out).contains("limiter");
    }

    @Test
    void reportsNoResults(WireMockRuntimeInfo wm) {
        stubFor(get(urlPathEqualTo("/search")).willReturn(okJson("{\"results\": []}")));

        String out = tools(wm.getHttpBaseUrl()).webSearch("nothing matches", null);

        assertThat(out).contains("returned no results");
    }

    @Test
    void includesPublishedDateAndEngineWhenPresent(WireMockRuntimeInfo wm) {
        stubFor(get(urlPathEqualTo("/search")).willReturn(okJson("""
            {
              "results": [
                {"url": "https://news.example/a", "title": "News", "content": "body",
                 "publishedDate": "2025-11-02T10:00:00", "engine": "bing"}
              ]
            }
            """)));

        String out = tools(wm.getHttpBaseUrl()).webSearch("news", null);

        assertThat(out).contains("2025-11-02T10:00:00");
        assertThat(out).contains("[bing]");
    }

    @Test
    void joinsTheEnginesArrayFromSearxng(WireMockRuntimeInfo wm) {
        stubFor(get(urlPathEqualTo("/search")).willReturn(okJson("""
            {
              "results": [
                {"url": "https://news.example/a", "title": "News", "content": "body",
                 "engines": ["google", "bing"]}
              ]
            }
            """)));

        String out = tools(wm.getHttpBaseUrl()).webSearch("news", null);

        assertThat(out).contains("[google,bing]");
    }

    @Test
    void passesTimeRangeToSearxng(WireMockRuntimeInfo wm) {
        stubFor(get(urlPathEqualTo("/search")).willReturn(okJson("{\"results\": []}")));

        tools(wm.getHttpBaseUrl()).webSearch("news", "week");

        verify(getRequestedFor(urlPathEqualTo("/search"))
            .withQueryParam("time_range", equalTo("week")));
    }

    @Test
    void ignoresInvalidTimeRange(WireMockRuntimeInfo wm) {
        stubFor(get(urlPathEqualTo("/search")).willReturn(okJson("{\"results\": []}")));

        tools(wm.getHttpBaseUrl()).webSearch("news", "decade");

        verify(getRequestedFor(urlPathEqualTo("/search"))
            .withoutQueryParam("time_range"));
    }

    @Test
    void searchIsDisabledWhenBaseUrlIsBlank() {
        String out = tools("").webSearch("anything", null);

        assertThat(out).startsWith("Web search is disabled");
    }
}
