package de.aschoerk.assistant.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * Immutable snapshot of the LLM connection settings.
 *
 * <p>{@code models} is the set of models the user made available on the settings page;
 * {@code model} is the one currently selected for chatting. The chat page only offers
 * the models from {@code models}.</p>
 */
public record AiSettings(AiProvider provider,
                         String baseUrl,
                         String apiKey,
                         String model,
                         double temperature,
                         List<String> models) {

    /** Fallback key for local providers that do not check credentials but require a non-blank value. */
    private static final String NO_KEY = "not-needed";

    /** Convenience constructor for callers that only know the active model. */
    public AiSettings(AiProvider provider, String baseUrl, String apiKey, String model,
                      double temperature) {
        this(provider, baseUrl, apiKey, model, temperature,
            model == null || model.isBlank() ? List.of() : List.of(model));
    }

    public AiSettings {
        models = normalizeModels(models);
    }

    /** De-duplicates, trims and drops blank entries while keeping the user's order. */
    private static List<String> normalizeModels(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> unique = new LinkedHashSet<>();
        for (String m : raw) {
            if (m != null && !m.isBlank()) {
                unique.add(m.trim());
            }
        }
        return List.copyOf(unique);
    }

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
        view.put("models", availableModels());
        view.put("temperature", temperature);
        view.put("apiKeyConfigured", hasApiKey());
        view.put("apiKeyMasked", maskedApiKey());
        view.put("apiKeyRequired", provider.requiresApiKey());
        return view;
    }

    /**
     * Models the chat page may offer. Falls back to the active model when the list is
     * empty (e.g. a settings file written before the list existed).
     */
    public List<String> availableModels() {
        if (!models.isEmpty()) {
            return models;
        }
        return model == null || model.isBlank() ? List.of() : List.of(model);
    }

    public AiSettings withApiKey(String newApiKey) {
        return new AiSettings(provider, baseUrl, newApiKey, model, temperature, models);
    }

    public AiSettings withModel(String newModel) {
        return new AiSettings(provider, baseUrl, apiKey, newModel, temperature, models);
    }

    /** Replaces the model list; the active model is kept when still present, else the first. */
    public AiSettings withModels(List<String> newModels) {
        List<String> normalized = normalizeModels(newModels);
        String active = model;
        if (normalized.isEmpty()) {
            active = "";
        } else if (active == null || !normalized.contains(active)) {
            active = normalized.get(0);
        }
        return new AiSettings(provider, baseUrl, apiKey, active, temperature, normalized);
    }

    /** Copy of the model list, for callers that want to mutate it. */
    public List<String> modelsCopy() {
        return new ArrayList<>(availableModels());
    }
}
