package de.aschoerk.assistant.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.aschoerk.assistant.config.AppProperties;
import de.aschoerk.assistant.config.ToolSettings;
import de.aschoerk.assistant.web.ToolSettingsRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Runtime-editable settings for the shell/file tools and the SearXNG web search.
 *
 * <p>The values are applied to the shared {@link AppProperties} instance, which the
 * tools read on every call, and are persisted to {@code app.tools-settings-file}
 * so they survive a restart.</p>
 */
@Service
public class ToolSettingsService {

    private static final Logger LOG = LoggerFactory.getLogger(ToolSettingsService.class);

    private final AppProperties props;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Path settingsFile;

    public ToolSettingsService(AppProperties props) {
        this.props = props;
        this.settingsFile = Paths.get(props.getToolsSettingsFile()).toAbsolutePath().normalize();
        mergePersisted(ToolSettings.from(props));
        LOG.info("Tool settings: {}", describe(current()));
    }

    // ------------------------------------------------------------------ reading

    public ToolSettings current() {
        return ToolSettings.from(props);
    }

    public Map<String, Object> currentView() {
        return current().toView();
    }

    // ------------------------------------------------------------------ writing

    public synchronized Map<String, Object> update(ToolSettingsRequest request) {
        ToolSettings merged = merge(current(), request);
        String problem = validate(merged);
        if (problem != null) {
            throw new IllegalArgumentException(problem);
        }
        apply(merged);
        persist(merged);
        LOG.info("Tool settings changed: {}", describe(merged));
        return merged.toView();
    }

    /** Candidate settings for a test run — merged from the request but not applied. */
    public AppProperties.Search candidateSearch(ToolSettingsRequest request) {
        ToolSettings s = request == null ? current() : merge(current(), request);
        AppProperties.Search search = new AppProperties.Search();
        search.setBaseUrl(s.searchBaseUrl());
        search.setMaxResults(s.searchMaxResults());
        search.setLanguage(s.searchLanguage());
        search.setCategories(s.searchCategories());
        search.setTimeoutSeconds(s.searchTimeoutSeconds());
        search.setMaxOutputChars(s.searchMaxOutputChars());
        return search;
    }

    /** Overlays the request on the base; null means "keep", empty searchBaseUrl disables search. */
    public ToolSettings merge(ToolSettings base, ToolSettingsRequest req) {
        if (req == null) {
            return base;
        }
        return new ToolSettings(
            hasText(req.allowedBasePath()) ? req.allowedBasePath().trim() : base.allowedBasePath(),
            req.shellEnabled() != null ? req.shellEnabled() : base.shellEnabled(),
            req.shellTimeoutSeconds() != null ? req.shellTimeoutSeconds() : base.shellTimeoutSeconds(),
            req.shellMaxOutputChars() != null ? req.shellMaxOutputChars() : base.shellMaxOutputChars(),
            req.searchBaseUrl() != null ? req.searchBaseUrl().trim() : base.searchBaseUrl(),
            req.searchMaxResults() != null ? req.searchMaxResults() : base.searchMaxResults(),
            hasText(req.searchLanguage()) ? req.searchLanguage().trim() : base.searchLanguage(),
            hasText(req.searchCategories()) ? req.searchCategories().trim() : base.searchCategories(),
            req.searchTimeoutSeconds() != null ? req.searchTimeoutSeconds() : base.searchTimeoutSeconds(),
            req.searchMaxOutputChars() != null ? req.searchMaxOutputChars() : base.searchMaxOutputChars());
    }

    // -------------------------------------------------------------------- internals

    private void apply(ToolSettings s) {
        props.setAllowedBasePath(s.allowedBasePath());
        props.setShellEnabled(s.shellEnabled());
        props.setShellTimeoutSeconds(s.shellTimeoutSeconds());
        props.setShellMaxOutputChars(s.shellMaxOutputChars());

        AppProperties.Search search = props.getSearch();
        search.setBaseUrl(s.searchBaseUrl());
        search.setMaxResults(s.searchMaxResults());
        search.setLanguage(s.searchLanguage());
        search.setCategories(s.searchCategories());
        search.setTimeoutSeconds(s.searchTimeoutSeconds());
        search.setMaxOutputChars(s.searchMaxOutputChars());
    }

    private String validate(ToolSettings s) {
        if (!hasText(s.allowedBasePath())) {
            return "The allowed base path must not be empty.";
        }
        if (s.shellTimeoutSeconds() < 1 || s.shellTimeoutSeconds() > 3_600) {
            return "Shell timeout must be between 1 and 3600 seconds.";
        }
        if (s.shellMaxOutputChars() < 100 || s.shellMaxOutputChars() > 200_000) {
            return "Shell max output must be between 100 and 200000 characters.";
        }
        if (s.searchEnabled()) {
            String url = s.searchBaseUrl().toLowerCase(Locale.ROOT);
            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                return "The SearXNG base URL must start with http:// or https:// (or stay empty to disable search).";
            }
        }
        if (s.searchMaxResults() < 1 || s.searchMaxResults() > 50) {
            return "Search results must be between 1 and 50.";
        }
        if (s.searchTimeoutSeconds() < 1 || s.searchTimeoutSeconds() > 120) {
            return "Search timeout must be between 1 and 120 seconds.";
        }
        if (s.searchMaxOutputChars() < 200 || s.searchMaxOutputChars() > 50_000) {
            return "Search max output must be between 200 and 50000 characters.";
        }
        return null;
    }

    private void mergePersisted(ToolSettings defaults) {
        if (!Files.isRegularFile(settingsFile)) {
            return;
        }
        try {
            JsonNode root = mapper.readTree(Files.readString(settingsFile));
            ToolSettings loaded = new ToolSettings(
                firstNonBlank(root.path("allowedBasePath").asText(""), defaults.allowedBasePath()),
                root.path("shellEnabled").asBoolean(defaults.shellEnabled()),
                root.path("shellTimeoutSeconds").asInt(defaults.shellTimeoutSeconds()),
                root.path("shellMaxOutputChars").asInt(defaults.shellMaxOutputChars()),
                root.path("searchBaseUrl").asText(defaults.searchBaseUrl()),
                root.path("searchMaxResults").asInt(defaults.searchMaxResults()),
                firstNonBlank(root.path("searchLanguage").asText(""), defaults.searchLanguage()),
                firstNonBlank(root.path("searchCategories").asText(""), defaults.searchCategories()),
                root.path("searchTimeoutSeconds").asInt(defaults.searchTimeoutSeconds()),
                root.path("searchMaxOutputChars").asInt(defaults.searchMaxOutputChars()));
            apply(loaded);
            LOG.info("Loaded persisted tool settings from {}", settingsFile);
        } catch (Exception e) {
            LOG.warn("Could not read persisted tool settings from {}: {}", settingsFile, e.toString());
        }
    }

    private void persist(ToolSettings s) {
        try {
            Path parent = settingsFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("allowedBasePath", s.allowedBasePath());
            data.put("shellEnabled", s.shellEnabled());
            data.put("shellTimeoutSeconds", s.shellTimeoutSeconds());
            data.put("shellMaxOutputChars", s.shellMaxOutputChars());
            data.put("searchBaseUrl", s.searchBaseUrl());
            data.put("searchMaxResults", s.searchMaxResults());
            data.put("searchLanguage", s.searchLanguage());
            data.put("searchCategories", s.searchCategories());
            data.put("searchTimeoutSeconds", s.searchTimeoutSeconds());
            data.put("searchMaxOutputChars", s.searchMaxOutputChars());
            Files.writeString(settingsFile, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(data));
            try {
                Files.setPosixFilePermissions(settingsFile, PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException ignored) {
                // non-POSIX file system
            }
        } catch (IOException e) {
            LOG.warn("Could not persist tool settings to {}: {}", settingsFile, e.toString());
        }
    }

    private static String describe(ToolSettings s) {
        return "basePath=" + s.allowedBasePath()
            + " shell=" + (s.shellEnabled() ? "on" : "off")
            + " search=" + (s.searchEnabled() ? s.searchBaseUrl() : "disabled");
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (hasText(value)) {
                return value;
            }
        }
        return "";
    }
}
