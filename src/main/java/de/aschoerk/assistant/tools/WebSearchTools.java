package de.aschoerk.assistant.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.aschoerk.assistant.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Web search backed by a local SearXNG instance (default {@code http://localhost:8888}).
 *
 * <p>SearXNG only answers {@code format=json} requests when {@code json} is listed in
 * {@code search.formats} in its {@code settings.yml}; otherwise it replies HTTP 403.</p>
 */
@Component
public class WebSearchTools {

    private static final Logger LOG = LoggerFactory.getLogger(WebSearchTools.class);

    private static final int MAX_TITLE_CHARS = 200;
    private static final int MAX_SNIPPET_CHARS = 300;
    private static final int MAX_ANSWER_CHARS = 500;

    private static final String USER_AGENT = "spring-local-ai-assistant/0.1";

    /** Start of every result that carries hits; see {@link #hasResults(String)}. */
    private static final String RESULTS_PREFIX = "SearXNG results for \"";

    private final AppProperties.Search search;
    private final ObjectMapper mapper = new ObjectMapper();

    public WebSearchTools(AppProperties props) {
        this.search = props.getSearch();
    }

    @Tool(description = """
        Search the internet for current information through the local SearXNG metasearch \
        server. Use this when the question requires up-to-date facts, news, versions, \
        release notes or other data not in your training. Returns the top results with \
        title, URL, snippet, publication date (when the engine provides one) and engine. \
        Optional timeRange restricts results to recent pages: \"day\", \"week\", \"month\" \
        or \"year\" — use it for news and \"current\"/\"latest\" questions. Cite the URLs you used.""")
    public String webSearch(String query, String timeRange) {
        return webSearch(search, query, timeRange);
    }

    /**
     * Whether a {@link #webSearch(String, String)} result carries search hits. The fetch
     * budget of an answer hangs on this: only a search that put new pages in front of the
     * model earns a fresh budget, so a broken or empty SearXNG cannot hand out fetches
     * round after round.
     */
    public static boolean hasResults(String result) {
        return result != null && result.startsWith(RESULTS_PREFIX);
    }

    /** Runs a search with explicit settings; used by the settings page test button. */
    public String webSearch(AppProperties.Search settings, String query) {
        return webSearch(settings, query, null);
    }

    /** Runs a search with explicit settings and an optional SearXNG {@code time_range}. */
    public String webSearch(AppProperties.Search settings, String query, String timeRange) {
        if (query == null || query.isBlank()) {
            return "Error: query must not be empty.";
        }
        if (settings.getBaseUrl() == null || settings.getBaseUrl().isBlank()) {
            return "Web search is disabled: no SearXNG base URL is configured on the settings page.";
        }
        URI uri = Objects.requireNonNull(buildSearchUri(settings, query, timeRange));
        try {
            String body = WebClient.builder()
                .baseUrl(Objects.requireNonNull(stripTrailingSlash(settings.getBaseUrl())))
                .defaultHeader("User-Agent", USER_AGENT)
                .defaultHeader("Accept", "application/json")
                .build()
                .get()
                .uri(uri)
                .retrieve()
                .bodyToMono(String.class)
                .block(Duration.ofSeconds(settings.getTimeoutSeconds()));
            JsonNode root = mapper.readTree(body == null || body.isBlank() ? "{}" : body);
            return formatResults(settings, query, root);
        } catch (WebClientResponseException e) {
            return describeHttpError(e);
        } catch (Exception e) {
            LOG.warn("SearXNG request to {}{} failed: {}", settings.getBaseUrl(), uri, rootMessage(e));
            return "Search failed: SearXNG is not reachable at " + settings.getBaseUrl()
                + " (" + rootMessage(e) + "). Check that the instance is running.";
        }
    }

    // ------------------------------------------------------------------ internals

    private URI buildSearchUri(AppProperties.Search settings, String query, String timeRange) {
        // Absolute URI: WebClient must not re-encode it, and a relative URI object ignores baseUrl.
        UriComponentsBuilder builder = UriComponentsBuilder
            .fromUriString(stripTrailingSlash(settings.getBaseUrl()) + "/search")
            .queryParam("q", query)
            .queryParam("format", "json");
        if (hasText(settings.getLanguage()) && !"all".equalsIgnoreCase(settings.getLanguage())) {
            builder.queryParam("language", settings.getLanguage());
        }
        if (hasText(settings.getCategories())) {
            builder.queryParam("categories", settings.getCategories());
        }
        String range = normalizeTimeRange(timeRange);
        if (range != null) {
            builder.queryParam("time_range", range);
        }
        return builder.build().encode().toUri();
    }

    /** Maps the model's time range to a SearXNG value, or {@code null} when unset/invalid. */
    private static String normalizeTimeRange(String timeRange) {
        if (!hasText(timeRange)) {
            return null;
        }
        String value = timeRange.trim().toLowerCase(Locale.ROOT);
        return switch (value) {
            case "day", "week", "month", "year" -> value;
            default -> null;
        };
    }

    private String formatResults(AppProperties.Search settings, String query, JsonNode root) {
        JsonNode results = root.path("results");
        List<JsonNode> hits = new ArrayList<>();
        Set<String> seenUrls = new HashSet<>();
        if (results.isArray()) {
            for (JsonNode result : results) {
                if (hits.size() >= settings.getMaxResults()) {
                    break;
                }
                String url = result.path("url").asText("").trim();
                if (isHttpUrl(url) && seenUrls.add(url)) {
                    hits.add(result);
                }
            }
        }

        StringBuilder sb = new StringBuilder();
        sb.append(hits.isEmpty()
            ? "SearXNG returned no results for \"" + query + "\"."
            : RESULTS_PREFIX + query + "\" (" + hits.size() + " shown):");

        int i = 0;
        for (JsonNode result : hits) {
            i++;
            sb.append("\n").append(i).append(". ")
                .append(abbreviate(oneLine(result.path("title").asText("(no title)")), MAX_TITLE_CHARS))
                .append("\n   ").append(result.path("url").asText("").trim());
            String published = oneLine(result.path("publishedDate").asText(""));
            String engine = engineOf(result);
            if (!published.isEmpty()) {
                sb.append("  (").append(abbreviate(published, 40)).append(")");
            }
            if (!engine.isEmpty()) {
                sb.append("  [").append(abbreviate(engine, 40)).append("]");
            }
            sb.append("\n");
            String snippet = oneLine(result.path("content").asText(""));
            if (!snippet.isEmpty()) {
                sb.append("   ").append(abbreviate(snippet, MAX_SNIPPET_CHARS)).append("\n");
            }
        }

        JsonNode answers = root.path("answers");
        if (answers.isArray() && !answers.isEmpty()) {
            sb.append("\nDirect answers:\n");
            for (JsonNode answer : answers) {
                String text = answer.isTextual() ? answer.asText() : answer.path("answer").asText("");
                if (hasText(text)) {
                    sb.append("- ").append(abbreviate(oneLine(text), MAX_ANSWER_CHARS)).append("\n");
                }
            }
        }

        JsonNode suggestions = root.path("suggestions");
        if (suggestions.isArray() && !suggestions.isEmpty()) {
            Set<String> values = new LinkedHashSet<>();
            for (JsonNode suggestion : suggestions) {
                String text = suggestion.asText("");
                if (hasText(text)) {
                    values.add(text.trim());
                }
            }
            if (!values.isEmpty()) {
                sb.append("\nRelated queries: ").append(String.join(", ", values)).append("\n");
            }
        }

        return abbreviate(sb.toString().trim(), settings.getMaxOutputChars());
    }

    private String describeHttpError(WebClientResponseException e) {
        int status = e.getStatusCode().value();
        LOG.warn("SearXNG answered HTTP {}: {}", status, abbreviate(oneLine(e.getResponseBodyAsString()), 300));
        if (status == 403) {
            return "SearXNG refused the JSON API request (HTTP 403). "
                + "Enable JSON output: add 'json' under search.formats in the SearXNG settings.yml "
                + "(e.g. /etc/searxng/settings.yml) and restart searxng.";
        }
        if (status == 429) {
            return "SearXNG rate-limited the request (HTTP 429). Wait a moment, or disable "
                + "'limiter' in the SearXNG settings.yml for local use.";
        }
        if (status == 400) {
            return "SearXNG rejected the request (HTTP 400): "
                + abbreviate(oneLine(e.getResponseBodyAsString()), 300);
        }
        return "Search failed: SearXNG answered HTTP " + status + ": "
            + abbreviate(oneLine(e.getResponseBodyAsString()), 300);
    }

    private static boolean isHttpUrl(String url) {
        String lower = url.toLowerCase(Locale.ROOT);
        return lower.startsWith("http://") || lower.startsWith("https://");
    }

    /**
     * SearXNG reports the engines as an {@code engines} array (and sometimes a single
     * {@code engine} string); join them so the model can see where a hit came from.
     */
    private static String engineOf(JsonNode result) {
        JsonNode engines = result.path("engines");
        if (engines.isArray() && !engines.isEmpty()) {
            List<String> names = new ArrayList<>();
            for (JsonNode engine : engines) {
                String name = oneLine(engine.asText(""));
                if (!name.isEmpty()) {
                    names.add(name);
                }
            }
            if (!names.isEmpty()) {
                return String.join(",", names);
            }
        }
        return oneLine(result.path("engine").asText(""));
    }

    private static String stripTrailingSlash(String url) {
        String value = url == null ? "" : url.trim();
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        return value;
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static String oneLine(String text) {
        return text == null ? "" : text.replaceAll("\\s+", " ").trim();
    }

    private static String abbreviate(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() <= max ? text : text.substring(0, max) + "…";
    }

    private static String rootMessage(Throwable t) {
        Throwable root = t;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root.getClass().getSimpleName()
            + (root.getMessage() == null ? "" : ": " + abbreviate(oneLine(root.getMessage()), 200));
    }
}
