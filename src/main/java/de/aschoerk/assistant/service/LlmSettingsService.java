package de.aschoerk.assistant.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.aschoerk.assistant.config.AiProvider;
import de.aschoerk.assistant.config.AiSettings;
import de.aschoerk.assistant.config.AppProperties;
import de.aschoerk.assistant.web.SettingsRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Owns the active LLM connection settings: merge, validate, persist and expose them.
 * The only place that reads or writes {@code ai-settings.json}.
 */
@Service
public class LlmSettingsService {

    private static final Logger LOG = LoggerFactory.getLogger(LlmSettingsService.class);
    private final ObjectMapper mapper = new ObjectMapper();
    private final Path settingsFile;

    private volatile AiSettings settings;

    public LlmSettingsService(AppProperties props) {
        AppProperties.Ai aiProps = props.getAi();
        this.settingsFile = Paths.get(aiProps.getSettingsFile()).toAbsolutePath().normalize();

        AiSettings initial = loadPersisted();
        if (initial == null) {
            String model = Texts.blankToNull(aiProps.getModel()) != null
                ? aiProps.getModel()
                : AiProvider.from(aiProps.getProvider()).defaultModel();
            initial = new AiSettings(
                AiProvider.from(aiProps.getProvider()),
                Texts.blankToNull(aiProps.getBaseUrl()) != null
                    ? aiProps.getBaseUrl()
                    : AiProvider.from(aiProps.getProvider()).defaultBaseUrl(),
                aiProps.getApiKey(),
                model,
                aiProps.getTemperature(),
                Texts.blankToNull(model) != null ? List.of(model) : List.of());
        }
        this.settings = initial;
        String problem = validate(initial);
        if (problem != null) {
            // Never fail at startup: the user can fix the connection in the settings page.
            LOG.warn("LLM connection is incomplete: {}", problem);
        }
    }

    // ------------------------------------------------------------------ read

    public AiSettings current() {
        return settings;
    }

    public Map<String, Object> currentView() {
        return settings.toView();
    }

    public List<Map<String, Object>> providerPresets() {
        List<Map<String, Object>> presets = new ArrayList<>();
        for (AiProvider p : AiProvider.all()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", p.id());
            m.put("label", p.label());
            m.put("baseUrl", p.defaultBaseUrl());
            m.put("requiresApiKey", p.requiresApiKey());
            m.put("defaultModel", p.defaultModel());
            presets.add(m);
        }
        return presets;
    }

    public String describeCurrent() {
        return describe(settings);
    }

    /** Model id of the active connection, stored alongside assistant answers. */
    public String currentModel() {
        return settings.model();
    }

    /** Models the chat page may offer (the ones selected on the settings page). */
    public List<String> availableModels() {
        return settings.availableModels();
    }

    /**
     * Switches the active model to one of the available models. Used by the chat page's
     * model selector; it never changes the provider, base URL or API key.
     */
    public synchronized Map<String, Object> selectModel(String model) {
        String candidate = model == null ? "" : model.trim();
        if (candidate.isEmpty()) {
            throw new IllegalArgumentException("No model selected.");
        }
        if (!settings.availableModels().contains(candidate)) {
            throw new IllegalArgumentException(
                "Model '" + candidate + "' is not in the list of available models.");
        }
        if (candidate.equals(settings.model())) {
            return settings.toView();
        }
        AiSettings updated = settings.withModel(candidate);
        this.settings = updated;
        persist(updated);
        LOG.info("Active model changed to {}", candidate);
        return updated.toView();
    }

    // ------------------------------------------------------------------ write

    /** Defines provider, base URL, API key and model and applies them immediately. */
    public synchronized Map<String, Object> updateSettings(SettingsRequest request) {
        AiSettings candidate = merge(settings, request);
        requireKeyForNewHost(request, candidate);
        String problem = validate(candidate);
        if (problem != null) {
            throw new IllegalArgumentException(problem);
        }
        this.settings = candidate;
        persist(candidate);
        LOG.info("LLM settings changed: provider={} baseUrl={} model={} apiKeyConfigured={}",
            candidate.provider().id(), candidate.baseUrl(), candidate.model(), candidate.hasApiKey());
        return candidate.toView();
    }

    // -------------------------------------------------------------- validation

    public String validate(AiSettings s) {
        String endpointProblem = validateEndpoint(s);
        if (endpointProblem != null) {
            return endpointProblem;
        }
        if (s.model() == null || s.model().isBlank()) {
            return "No model configured.";
        }
        return null;
    }

    /** Only checks what is needed to talk to the provider (base URL + credentials). */
    public String validateEndpoint(AiSettings s) {
        if (s.baseUrl() == null || s.baseUrl().isBlank()) {
            return "No base URL configured for provider '" + s.provider().id() + "'.";
        }
        if (s.provider().requiresApiKey() && !s.hasApiKey()) {
            return "Provider '" + s.provider().id() + "' requires an API key.";
        }
        return null;
    }

    /**
     * Test endpoints must not be usable to send the stored API key to an arbitrary host:
     * a base URL that differs from the stored one is only accepted together with its own key.
     */
    public String foreignBaseUrlProblem(SettingsRequest req) {
        if (req == null || Texts.hasText(req.apiKey()) || !Texts.hasText(settings.apiKey())) {
            return null;
        }
        String effectiveBaseUrl;
        try {
            effectiveBaseUrl = merge(settings, req).baseUrl();
        } catch (Exception e) {
            return null; // merge/validation errors are reported by the caller
        }
        if (effectiveBaseUrl.equals(settings.baseUrl())) {
            return null;
        }
        return "Changing the base URL requires entering the API key again.";
    }

    /** Never carry a stored API key over to a different host without the user re-entering it. */
    private void requireKeyForNewHost(SettingsRequest req, AiSettings candidate) {
        if (req == null || Texts.hasText(req.apiKey()) || !Texts.hasText(settings.apiKey())) {
            return;
        }
        if (!candidate.baseUrl().equals(settings.baseUrl())) {
            throw new IllegalArgumentException(
                "Base URL changed — re-enter the API key for the new host.");
        }
    }

    /**
     * Merges a (possibly partial) request onto the current settings. Blank values mean
     * "keep what is there", so the UI can send back the masked key untouched.
     */
    public AiSettings merge(AiSettings base, SettingsRequest req) {
        AiProvider provider = AiProvider.from(Texts.firstNonBlank(req.provider(), base.provider().id()));

        boolean providerChanged = provider != base.provider();
        String baseUrl;
        if (Texts.hasText(req.baseUrl())) {
            baseUrl = req.baseUrl().trim();
        } else if (providerChanged) {
            baseUrl = provider.defaultBaseUrl();
        } else {
            baseUrl = base.baseUrl();
        }

        String apiKey = Texts.hasText(req.apiKey()) ? req.apiKey().trim() : base.apiKey();

        String model;
        if (Texts.hasText(req.model())) {
            model = req.model().trim();
        } else if (providerChanged) {
            model = provider.defaultModel();
        } else {
            model = base.model();
        }

        // The model list is replaced only when the request carries one; the active model
        // is always part of it so the chat page can select it.
        List<String> models;
        if (req.models() != null) {
            models = new ArrayList<>(req.models());
        } else if (providerChanged) {
            models = new ArrayList<>();
        } else {
            models = base.modelsCopy();
        }
        if (Texts.hasText(model) && !models.contains(model)) {
            models.add(0, model);
        }

        double temperature = req.temperature() != null ? req.temperature() : base.temperature();
        return new AiSettings(provider, baseUrl, apiKey, model, temperature, models);
    }

    // ------------------------------------------------------------- persistence

    private AiSettings loadPersisted() {
        if (!Files.isRegularFile(settingsFile)) {
            return null;
        }
        try {
            JsonNode root = mapper.readTree(Files.readString(settingsFile));
            AiProvider provider = AiProvider.from(root.path("provider").asText(""));
            double temperature = root.path("temperature").asDouble(0.7);
            List<String> models = new ArrayList<>();
            JsonNode modelsNode = root.path("models");
            if (modelsNode.isArray()) {
                for (JsonNode m : modelsNode) {
                    if (m.isTextual() && !m.asText().isBlank()) {
                        models.add(m.asText().trim());
                    }
                }
            }
            String model = Texts.firstNonBlank(root.path("model").asText(""), provider.defaultModel());
            if (models.isEmpty() && Texts.hasText(model)) {
                models.add(model);
            }
            AiSettings loaded = new AiSettings(
                provider,
                Texts.firstNonBlank(root.path("baseUrl").asText(""), provider.defaultBaseUrl()),
                root.path("apiKey").asText(""),
                model,
                temperature,
                models);
            LOG.info("Loaded persisted LLM settings from {}: {}", settingsFile, describe(loaded));
            return loaded;
        } catch (Exception e) {
            LOG.warn("Could not read persisted LLM settings from {}: {}", settingsFile, e.toString());
            return null;
        }
    }

    private void persist(AiSettings s) {
        try {
            Path parent = settingsFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("provider", s.provider().id());
            data.put("baseUrl", s.baseUrl());
            data.put("apiKey", s.apiKey());
            data.put("model", s.model());
            data.put("models", s.availableModels());
            data.put("temperature", s.temperature());
            Files.writeString(settingsFile, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(data));
            try {
                Files.setPosixFilePermissions(settingsFile, PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException ignored) {
                // non-POSIX file system
            }
        } catch (IOException e) {
            LOG.warn("Could not persist LLM settings to {}: {}", settingsFile, e.toString());
        }
    }

    private static String describe(AiSettings s) {
        return s.provider().id() + " / " + s.model() + " @ " + s.baseUrl();
    }
}
