package de.aschoerk.assistant.web;

import java.util.List;

/**
 * Partial update of the LLM settings. Any field left {@code null}/blank means
 * "keep the current value", so the UI can send back the masked API key untouched.
 *
 * <p>{@code models} replaces the set of models made available on the settings page;
 * {@code model} selects the active one (it is added to {@code models} when missing).</p>
 */
public record SettingsRequest(
    String provider,
    String baseUrl,
    String apiKey,
    String model,
    Double temperature,
    List<String> models) {

    /** Convenience constructor for callers that do not change the model list. */
    public SettingsRequest(String provider, String baseUrl, String apiKey, String model,
                           Double temperature) {
        this(provider, baseUrl, apiKey, model, temperature, null);
    }
}
