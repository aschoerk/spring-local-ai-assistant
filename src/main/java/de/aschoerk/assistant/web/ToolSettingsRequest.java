package de.aschoerk.assistant.web;

/**
 * Partial update of the tool settings. A {@code null} field means "keep the current
 * value"; an explicit empty string for {@code searchBaseUrl} disables web search.
 */
public record ToolSettingsRequest(
        String allowedBasePath,
        Boolean shellEnabled,
        Integer shellTimeoutSeconds,
        Integer shellMaxOutputChars,
        Integer maxToolRounds,
        java.util.List<String> shellAllowlist,
        java.util.List<String> shellAlwaysAsk,
        String searchBaseUrl,
        Integer searchMaxResults,
        String searchLanguage,
        String searchCategories,
        Integer searchTimeoutSeconds,
        Integer searchMaxOutputChars,
        Boolean fetchEnabled,
        Integer fetchTimeoutSeconds,
        Integer fetchMaxChars,
        String fetchAllowlist,
        String fetchDenylist) {
}
