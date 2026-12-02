package de.aschoerk.assistant.config;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Immutable snapshot of the LLM connection settings.
 */
public record AiSettings(AiProvider provider,
                         String baseUrl,
                         String apiKey,
                         String model,
                         double temperature) {

    /** Fallback key for local providers that do not check credentials but require a non-blank value. */
    private static final String NO_KEY = "not-needed";

    public boolean hasApiKey() {
        return apiKey != null && !apiKey.isBlank();
    }

    /** Key to hand to the OpenAI API client; local providers get a placeholder. */
    public String effectiveApiKey() {
        return hasApiKey() ? apiKey : NO_KEY;
    }

    public String maskedApiKey() {
        if (!hasApiKey()) {
            return "";
        }
        String key = apiKey;
        if (key.length() <= 8) {
            return "****";
        }
        return key.substring(0, 6) + "..." + key.substring(key.length() - 4);
    }

    /** Sanitised view for the UI/API — never exposes the raw key. */
    public Map<String, Object> toView() {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("provider", provider.id());
        view.put("providerLabel", provider.label());
        view.put("baseUrl", baseUrl);
        view.put("model", model);
        view.put("temperature", temperature);
        view.put("apiKeyConfigured", hasApiKey());
        view.put("apiKeyMasked", maskedApiKey());
        view.put("apiKeyRequired", provider.requiresApiKey());
        return view;
    }

    public AiSettings withApiKey(String newApiKey) {
        return new AiSettings(provider, baseUrl, newApiKey, model, temperature);
    }
}
