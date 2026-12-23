package de.aschoerk.assistant.web;

import java.util.List;

/**
 * Partial update of the tool settings. A {@code null} field means "keep the current
 * value"; an explicit empty string for {@code searchBaseUrl} disables web search.
 *
 * <p>The service decides per field whether it belongs to the shared settings file or to
 * this machine's file, so a request may carry both kinds in one body.</p>
 */
public record ToolSettingsRequest(
        String allowedBasePath,
        Boolean shellEnabled,
        Integer shellTimeoutSeconds,
        Integer shellMaxOutputChars,
        Integer maxToolRounds,
        List<String> shellAllowlist,
        List<String> shellAlwaysAsk,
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
        String fetchDenylist,
        Integer mavenTimeoutSeconds,
        Integer playwrightTimeoutSeconds,
        Integer angularTimeoutSeconds) {

    /** The request without the build timeouts, which keep their current values. */
    public ToolSettingsRequest(String allowedBasePath, Boolean shellEnabled,
                               Integer shellTimeoutSeconds, Integer shellMaxOutputChars,
                               Integer maxToolRounds, List<String> shellAllowlist,
                               List<String> shellAlwaysAsk, String searchBaseUrl,
                               Integer searchMaxResults, String searchLanguage,
                               String searchCategories, Integer searchTimeoutSeconds,
                               Integer searchMaxOutputChars, Boolean fetchEnabled,
                               Integer fetchTimeoutSeconds, Integer fetchMaxChars,
                               String fetchAllowlist, String fetchDenylist) {
        this(allowedBasePath, shellEnabled, shellTimeoutSeconds, shellMaxOutputChars,
            maxToolRounds, shellAllowlist, shellAlwaysAsk, searchBaseUrl, searchMaxResults,
            searchLanguage, searchCategories, searchTimeoutSeconds, searchMaxOutputChars,
            fetchEnabled, fetchTimeoutSeconds, fetchMaxChars, fetchAllowlist, fetchDenylist,
            null, null, null);
    }
}
