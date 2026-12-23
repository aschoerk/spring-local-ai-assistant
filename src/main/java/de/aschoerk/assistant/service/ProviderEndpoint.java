package de.aschoerk.assistant.service;

import java.util.Locale;

/**
 * A provider base URL split into the endpoint root and the Responses path.
 *
 * <p>Accepts "https://host/v1", "https://host/v1/responses" and "https://host"; a legacy
 * "/chat/completions" ending is accepted and mapped to "/responses".</p>
 */
public record ProviderEndpoint(String baseUrl, String responsesPath) {

    public static ProviderEndpoint resolve(String rawBaseUrl) {
        String url = rawBaseUrl == null ? "" : rawBaseUrl.trim();
        while (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        String lower = url.toLowerCase(Locale.ROOT);
        for (String suffix : new String[] {"/chat/completions", "/responses"}) {
            if (lower.endsWith(suffix)) {
                return new ProviderEndpoint(url.substring(0, url.length() - suffix.length()), "/responses");
            }
        }
        if (lower.matches(".*/v\\d+")) {
            // already versioned, e.g. https://openrouter.ai/api/v1
            return new ProviderEndpoint(url, "/responses");
        }
        return new ProviderEndpoint(url, "/v1/responses");
    }

    /**
     * Path of the provider's image-generation endpoint, derived from the Responses path:
     * {@code /v1/responses} becomes {@code /v1/images}, {@code /responses} becomes
     * {@code /images}. OpenRouter mounts it at {@code POST /api/v1/images}.
     */
    public String imagesPath() {
        int slash = responsesPath.lastIndexOf('/');
        return slash < 0 ? "/images" : responsesPath.substring(0, slash) + "/images";
    }

    /** Path of the image-model catalog ({@code GET /api/v1/images/models} on OpenRouter). */
    public String imageModelsPath() {
        return imagesPath() + "/models";
    }
}
