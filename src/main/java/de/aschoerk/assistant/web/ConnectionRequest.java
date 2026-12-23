package de.aschoerk.assistant.web;

import java.util.List;

/**
 * Body of the connection endpoints ({@code POST/PUT /api/settings/connections}).
 *
 * <p>Blank fields mean "keep what is there", so the settings page can send back the
 * fields it did not touch. {@code apiKey} is used to validate the connection and to test
 * it; it is never stored — the browser keeps the keys.</p>
 */
public record ConnectionRequest(
    String id,
    String label,
    String provider,
    String baseUrl,
    String apiKey,
    String model,
    List<String> models,
    Double temperature) {

    /** Convenience constructor for callers that do not change the temperature. */
    public ConnectionRequest(String id, String label, String provider, String baseUrl,
                             String apiKey, String model, List<String> models) {
        this(id, label, provider, baseUrl, apiKey, model, models, null);
    }
}
