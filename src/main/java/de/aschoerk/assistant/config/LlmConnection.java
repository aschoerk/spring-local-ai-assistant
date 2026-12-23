package de.aschoerk.assistant.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * One configured LLM endpoint: provider, base URL, the model used for new messages, the
 * models the chat page may offer for it, and the settings that may differ per model.
 *
 * <p>{@code defaults} applies to every model of this connection, {@code modelSettings}
 * overrides single models by their id. Both are layers on top of the installation-wide
 * values, see {@link ModelSettings}.</p>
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
                            List<String> models,
                            ModelSettings defaults,
                            Map<String, ModelSettings> modelSettings) {

    public LlmConnection {
        provider = provider == null ? AiProvider.OPENROUTER : provider;
        baseUrl = baseUrl == null ? "" : baseUrl.trim();
        model = model == null ? "" : model.trim();
        models = normalizeModels(models);
        defaults = defaults == null ? ModelSettings.EMPTY : defaults;
        modelSettings = normalizeModelSettings(modelSettings);
    }

    /** A connection without any per-model settings. */
    public LlmConnection(String id, String label, AiProvider provider, String baseUrl,
                         String model, List<String> models) {
        this(id, label, provider, baseUrl, model, models, ModelSettings.EMPTY, Map.of());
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

    /** Drops blank model ids and layers that carry no setting at all. */
    private static Map<String, ModelSettings> normalizeModelSettings(Map<String, ModelSettings> raw) {
        if (raw == null || raw.isEmpty()) {
            return Map.of();
        }
        Map<String, ModelSettings> out = new LinkedHashMap<>();
        for (Map.Entry<String, ModelSettings> e : raw.entrySet()) {
            if (e.getKey() != null && !e.getKey().isBlank()
                && e.getValue() != null && !e.getValue().isEmpty()) {
                out.put(e.getKey().trim(), e.getValue());
            }
        }
        return Map.copyOf(out);
    }

    /**
     * The settings for one model: the connection defaults with the model's own layer on
     * top. Every field that neither layer sets stays {@code null} and inherits from the
     * installation-wide value.
     */
    public ModelSettings settingsFor(String modelId) {
        ModelSettings specific = modelId == null ? null : modelSettings.get(modelId.trim());
        return defaults.merge(specific);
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
        return new LlmConnection(id, label, provider, baseUrl, newModel, models,
            defaults, modelSettings);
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
        return new LlmConnection(id, label, provider, baseUrl, active, normalized,
            defaults, modelSettings);
    }

    public LlmConnection withDefaults(ModelSettings newDefaults) {
        return new LlmConnection(id, label, provider, baseUrl, model, models,
            newDefaults, modelSettings);
    }

    public LlmConnection withModelSettings(Map<String, ModelSettings> newModelSettings) {
        return new LlmConnection(id, label, provider, baseUrl, model, models,
            defaults, newModelSettings);
    }

    /** Sets one model's layer; an empty layer removes the entry. */
    public LlmConnection withModelSettings(String modelId, ModelSettings settings) {
        Map<String, ModelSettings> copy = new LinkedHashMap<>(modelSettings);
        if (settings == null || settings.isEmpty()) {
            copy.remove(modelId);
        } else {
            copy.put(modelId, settings);
        }
        return withModelSettings(copy);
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
        view.put("defaults", defaults.toView());
        Map<String, Object> perModel = new LinkedHashMap<>();
        for (Map.Entry<String, ModelSettings> e : modelSettings.entrySet()) {
            perModel.put(e.getKey(), e.getValue().toView());
        }
        view.put("modelSettings", perModel);
        return view;
    }

    /** "Label / model" — how the chat page's model selector names this entry. */
    public String displayName() {
        return (label == null || label.isBlank() ? provider.label() : label) + " / " + model;
    }
}
