package de.aschoerk.assistant.config;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Immutable snapshot of everything that can be edited on the settings page:
 * the file/shell tool limits and the local SearXNG connection.
 *
 * <p>The values live in {@link AppProperties}; this record is used for validation,
 * persistence and for rendering the settings page.</p>
 */
public record ToolSettings(
        String allowedBasePath,
        boolean shellEnabled,
        int shellTimeoutSeconds,
        int shellMaxOutputChars,
        int maxToolRounds,
        int mavenTimeoutSeconds,
        int playwrightTimeoutSeconds,
        int angularTimeoutSeconds,
        List<String> shellAllowlist,
        List<String> shellAlwaysAsk,
        String searchBaseUrl,
        int searchMaxResults,
        String searchLanguage,
        String searchCategories,
        int searchTimeoutSeconds,
        int searchMaxOutputChars,
        boolean fetchEnabled,
        int fetchTimeoutSeconds,
        int fetchMaxChars,
        String fetchAllowlist,
        String fetchDenylist) {

    public static ToolSettings from(AppProperties props) {
        AppProperties.Search search = props.getSearch();
        AppProperties.Fetch fetch = props.getFetch();
        return new ToolSettings(
            props.getAllowedBasePath(),
            props.isShellEnabled(),
            props.getShellTimeoutSeconds(),
            props.getShellMaxOutputChars(),
            props.getMaxToolRounds(),
            props.getMavenTimeoutSeconds(),
            props.getPlaywrightTimeoutSeconds(),
            props.getAngularTimeoutSeconds(),
            List.copyOf(props.getShellAllowlist()),
            List.copyOf(props.getShellAlwaysAsk()),
            search.getBaseUrl(),
            search.getMaxResults(),
            search.getLanguage(),
            search.getCategories(),
            search.getTimeoutSeconds(),
            search.getMaxOutputChars(),
            fetch.isEnabled(),
            fetch.getTimeoutSeconds(),
            fetch.getMaxChars(),
            fetch.getAllowlist(),
            fetch.getDenylist());
    }

    public boolean searchEnabled() {
        return searchBaseUrl != null && !searchBaseUrl.isBlank();
    }

    /** Sanitised view for the settings page. */
    public Map<String, Object> toView() {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("allowedBasePath", allowedBasePath);
        view.put("allowedBasePathExists", allowedBasePathExists());
        view.put("shellEnabled", shellEnabled);
        view.put("shellTimeoutSeconds", shellTimeoutSeconds);
        view.put("shellMaxOutputChars", shellMaxOutputChars);
        view.put("maxToolRounds", maxToolRounds);
        view.put("mavenTimeoutSeconds", mavenTimeoutSeconds);
        view.put("playwrightTimeoutSeconds", playwrightTimeoutSeconds);
        view.put("angularTimeoutSeconds", angularTimeoutSeconds);
        view.put("shellAllowlist", shellAllowlist == null ? List.of() : shellAllowlist);
        view.put("shellAlwaysAsk", shellAlwaysAsk == null ? List.of() : shellAlwaysAsk);
        view.put("searchBaseUrl", searchBaseUrl);
        view.put("searchEnabled", searchEnabled());
        view.put("searchMaxResults", searchMaxResults);
        view.put("searchLanguage", searchLanguage);
        view.put("searchCategories", searchCategories);
        view.put("searchTimeoutSeconds", searchTimeoutSeconds);
        view.put("searchMaxOutputChars", searchMaxOutputChars);
        view.put("fetchEnabled", fetchEnabled);
        view.put("fetchTimeoutSeconds", fetchTimeoutSeconds);
        view.put("fetchMaxChars", fetchMaxChars);
        view.put("fetchAllowlist", fetchAllowlist);
        view.put("fetchDenylist", fetchDenylist);
        return view;
    }

    private boolean allowedBasePathExists() {
        if (allowedBasePath == null || allowedBasePath.isBlank()) {
            return false;
        }
        try {
            return Files.isDirectory(Paths.get(allowedBasePath.trim()));
        } catch (Exception e) {
            return false;
        }
    }
}
