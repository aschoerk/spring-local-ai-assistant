package de.aschoerk.assistant.web;

/** Body of {@code POST /api/settings/tools/test-search}. */
public record SearchTestRequest(String query, ToolSettingsRequest settings) {
}
