package de.aschoerk.assistant.web;

import de.aschoerk.assistant.config.ModelSettings;

import java.util.List;
import java.util.Map;

/**
 * Body of the connection endpoints ({@code POST/PUT /api/settings/connections}).
 *
 * <p>Blank fields mean "keep what is there", so the settings page can send back the
 * fields it did not touch. {@code apiKey} is used to validate the connection and to test
 * it; it is never stored — the browser keeps the keys.</p>
 *
 * <p>{@code temperature} is the connection's default temperature, not the
 * installation-wide one. {@code defaults} applies to every model of the connection and
 * {@code modelSettings} overrides single models by their id; both are layers of
 * {@link ModelSettings}.</p>
 */
public record ConnectionRequest(
    String id,
    String label,
    String provider,
    String baseUrl,
    String apiKey,
    String model,
    List<String> models,
    Double temperature,
    ModelSettings defaults,
    Map<String, ModelSettings> modelSettings) {

    /** Convenience constructor for callers that do not change the temperature. */
    public ConnectionRequest(String id, String label, String provider, String baseUrl,
                             String apiKey, String model, List<String> models) {
        this(id, label, provider, baseUrl, apiKey, model, models, null, null, null);
    }

    /** Convenience constructor for callers that only set the temperature. */
    public ConnectionRequest(String id, String label, String provider, String baseUrl,
                             String apiKey, String model, List<String> models,
                             Double temperature) {
        this(id, label, provider, baseUrl, apiKey, model, models, temperature, null, null);
    }
}
