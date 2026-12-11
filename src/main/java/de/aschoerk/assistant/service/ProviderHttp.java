package de.aschoerk.assistant.service;

import de.aschoerk.assistant.config.AiSettings;
import de.aschoerk.assistant.config.AppProperties;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Provider-agnostic HTTP concerns: OpenRouter attribution headers, the masked header
 * view for the browser-side communication log, and the response headers worth keeping.
 */
@Component
public final class ProviderHttp {

    /**
     * App identity for OpenRouter. The referer URL is what OpenRouter keys the app by —
     * it creates the app entry on the first request and fixes its metadata then — and
     * {@code X-OpenRouter-Title} is the display name. Both are configurable because a
     * bare localhost referer ends up as an app named after the URL.
     */
    private final String attributionTitle;
    private final String attributionReferer;

    public ProviderHttp(AppProperties props) {
        AppProperties.Ai ai = props.getAi();
        this.attributionTitle = ai.getAttributionTitle();
        this.attributionReferer = ai.getAttributionReferer();
    }

    /** OpenRouter accepts extra request fields (such as the actual usage cost) that other APIs reject. */
    public boolean isOpenRouter(String baseUrl) {
        return baseUrl != null && baseUrl.toLowerCase(Locale.ROOT).contains("openrouter.ai");
    }

    /**
     * Identifies this client to OpenRouter: {@code HTTP-Referer} creates/selects the app
     * entry and {@code X-OpenRouter-Title} sets the name shown next to it (apps on
     * localhost are only tracked when that exact header is sent). {@code X-Title} is
     * still accepted by OpenRouter under its old name. Other providers reject unknown
     * headers, so they are only sent to OpenRouter.
     */
    public void attributeApp(WebClient.Builder builder, String baseUrl) {
        if (!isOpenRouter(baseUrl)) {
            return;
        }
        builder.defaultHeader("HTTP-Referer", attributionReferer);
        builder.defaultHeader("X-OpenRouter-Title", attributionTitle);
        builder.defaultHeader("X-Title", attributionTitle);
    }

    /**
     * The request headers as they are sent, for the browser-side communication log.
     * Credentials are masked: the log is stored in the browser and must never contain
     * the API key in clear text.
     */
    public Map<String, String> redactedHeaders(AiSettings active, String baseUrl) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE);
        headers.put(HttpHeaders.ACCEPT, MediaType.TEXT_EVENT_STREAM_VALUE);
        if (active.hasApiKey()) {
            headers.put(HttpHeaders.AUTHORIZATION, "Bearer " + maskSecret(active.apiKey()));
        }
        if (isOpenRouter(baseUrl)) {
            headers.put("HTTP-Referer", attributionReferer);
            headers.put("X-OpenRouter-Title", attributionTitle);
            headers.put("X-Title", attributionTitle);
        }
        return headers;
    }

    /** Response headers worth keeping; hop-by-hop and cookie headers are dropped. */
    public static Map<String, String> responseHeaders(HttpHeaders headers) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String name : new String[] {"content-type", "x-request-id", "x-ratelimit-limit",
            "x-ratelimit-remaining", "x-ratelimit-reset", "retry-after", "cache-control",
            "openrouter-processing-time", "openrouter-version", "server", "date"}) {
            @SuppressWarnings("null")
            String value = headers.getFirst(name);
            if (value != null && !value.isBlank()) {
                out.put(name, value);
            }
        }
        return out;
    }

    /** "sk-or-v1-…c0ffee" — enough to identify a key, not enough to use it. */
    public static String maskSecret(String secret) {
        if (secret == null || secret.isBlank()) {
            return "";
        }
        String trimmed = secret.strip();
        if (trimmed.length() <= 12) {
            return "***";
        }
        return trimmed.substring(0, 6) + "…" + trimmed.substring(trimmed.length() - 4);
    }
}
