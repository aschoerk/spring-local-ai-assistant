package de.aschoerk.assistant.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * One configured LLM endpoint: provider, base URL, the model used for new messages and
 * the models the chat page may offer for it.
 *
 * <p>The API key is deliberately not part of a connection. It lives in the browser and is
 * passed through the server for a single request, so {@code ai-settings.json} holds no
 * secret and a connection can be shared between browsers without sharing credentials.</p>
 */
public record LlmConnection(String id,
                            String label,
                            AiProvider provider,
                            String baseUrl,
                            String model,
                            List<String> models) {

    public LlmConnection {
        provider = provider == null ? AiProvider.OPENROUTER : provider;
        baseUrl = baseUrl == null ? "" : baseUrl.trim();
        model = model == null ? "" : model.trim();
        models = normalizeModels(models);
    }

    /** Convenience constructor: a connection whose only model is the active one. */
    public LlmConnection(String id, String label, AiProvider provider, String baseUrl, String model) {
        this(id, label, provider, baseUrl, model,
            model == null || model.isBlank() ? List.of() : List.of(model));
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

    /**
     * Models the chat page may offer for this connection. Falls back to the active model
     * when the list is empty (e.g. a settings file written before the list existed).
     */
    public List<String> availableModels() {
        if (!models.isEmpty()) {
            return models;
        }
        return model.isBlank() ? List.of() : List.of(model);
    }

    /** Copy of the model list, for callers that want to mutate it. */
    public List<String> modelsCopy() {
        return new ArrayList<>(availableModels());
    }

    public LlmConnection withModel(String newModel) {
        return new LlmConnection(id, label, provider, baseUrl, newModel, models);
    }

    /** Replaces the model list; the active model is kept when still present, else the first. */
    public LlmConnection withModels(List<String> newModels) {
        List<String> normalized = normalizeModels(newModels);
        String active = model;
        if (normalized.isEmpty()) {
            active = "";
        } else if (active.isBlank() || !normalized.contains(active)) {
            active = normalized.get(0);
        }
        return new LlmConnection(id, label, provider, baseUrl, active, normalized);
    }

    /** Sanitised view for the UI/API. */
    public Map<String, Object> toView() {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", id);
        view.put("label", label);
        view.put("provider", provider.id());
        view.put("providerLabel", provider.label());
        view.put("baseUrl", baseUrl);
        view.put("model", model);
        view.put("models", availableModels());
        view.put("requiresApiKey", provider.requiresApiKey());
        return view;
    }

    /** "Label / model" — how the chat page's model selector names this entry. */
    public String displayName() {
        return (label == null || label.isBlank() ? provider.label() : label) + " / " + model;
    }
}
