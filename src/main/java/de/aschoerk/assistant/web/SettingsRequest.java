package de.aschoerk.assistant.web;

/**
 * Partial update of the LLM settings. Any field left {@code null}/blank means
 * "keep the current value", so the UI can send back the masked API key untouched.
 */
public record SettingsRequest(
    String provider,
    String baseUrl,
    String apiKey,
    String model,
    Double temperature) {
}
