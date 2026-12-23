package de.aschoerk.assistant.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.aschoerk.assistant.config.AiProvider;
import de.aschoerk.assistant.config.AiSettings;
import de.aschoerk.assistant.config.AppProperties;
import de.aschoerk.assistant.config.LlmConnection;
import de.aschoerk.assistant.config.ModelSettings;
import de.aschoerk.assistant.web.ConnectionRequest;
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
import java.util.Locale;
import java.util.Map;

/**
 * Owns the configured LLM connections and which one is active: merge, validate, persist
 * and expose them. The only place that reads or writes {@code ai-settings.json}.
 *
 * <p>No API key is stored. The keys live in the browser; a request that talks to a
 * provider carries the key for the connection it uses, and the server keeps it for the
 * duration of that request only. {@code app.ai.api-key} remains as an optional fallback
 * for callers that are not a browser.</p>
 */
@Service
public class LlmSettingsService {

    private static final Logger LOG = LoggerFactory.getLogger(LlmSettingsService.class);

    private final ObjectMapper mapper = new ObjectMapper();
    private final Path settingsFile;

    /** {@code app.ai.api-key}: used when a request brings no key of its own. */
    private final String fallbackApiKey;

    /**
     * Which connection and model new messages go to is a property of the machine: a
     * {@code localhost} endpoint exists on one host only. The shared file keeps the value
     * as the default for a host without its own.
     */
    private final HostSettingsService host;

    /** The stored state. It never carries an API key. */
    private volatile AiSettings settings;

    /**
     * The active connection as recorded in the shared file. It is the default for a host
     * that has not chosen yet, so a host switching its connection must not move it.
     */
    private volatile String sharedActiveConnection = AiSettings.DEFAULT_CONNECTION_ID;

    /** Key found in an {@code ai-settings.json} written by an older version; handed out once. */
    private volatile String legacyKey;

    public LlmSettingsService(AppProperties props) {
        AppProperties.Ai aiProps = props.getAi();
        this.settingsFile = Paths.get(aiProps.getSettingsFile()).toAbsolutePath().normalize();
        this.fallbackApiKey = aiProps.getApiKey() == null ? "" : aiProps.getApiKey().trim();
        this.host = new HostSettingsService(props);

        AiSettings initial = loadPersisted();
        if (initial == null) {
            AiProvider provider = AiProvider.from(aiProps.getProvider());
            String model = Texts.blankToNull(aiProps.getModel()) != null
                ? aiProps.getModel()
                : provider.defaultModel();
            initial = new AiSettings(
                provider,
                Texts.blankToNull(aiProps.getBaseUrl()) != null
                    ? aiProps.getBaseUrl()
                    : provider.defaultBaseUrl(),
                "",
                model,
                aiProps.getTemperature(),
                Texts.blankToNull(model) != null ? List.of(model) : List.of());
        }
        this.settings = attach(initial);
        String problem = validate(initial);
        if (problem != null) {
            // Never fail at startup: the user can fix the connection in the settings page.
            LOG.warn("LLM connection is incomplete: {}", problem);
        }
    }

    // ------------------------------------------------------------------ read

    /**
     * The settings as they are used right now: the stored state with the
     * {@code app.ai.api-key} fallback attached. A request that brings its own key
     * overrides it with {@link AiSettings#withApiKey(String)}. The fallback is never
     * written to the settings file.
     */
    public AiSettings current() {
        return settings;
    }

    /** Attaches the fallback key to a snapshot before it becomes the current one. */
    private AiSettings attach(AiSettings s) {
        return fallbackApiKey.isEmpty() ? s.withApiKey("") : s.withApiKey(fallbackApiKey);
    }

    /**
     * The view the settings page renders. It reports a key as configured only when the
     * server has the {@code app.ai.api-key} fallback; the keys the user types live in the
     * browser and never reach this view.
     */
    public Map<String, Object> currentView() {
        return current().toView();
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

    /** Id of the active connection. */
    public String currentConnection() {
        return settings.activeConnection();
    }

    /** Models the chat page may offer for the active connection. */
    public List<String> availableModels() {
        return settings.availableModels();
    }

    /** The configured connections, without any key. */
    public List<LlmConnection> connections() {
        return settings.connections();
    }

    /** The connection with the given id, or {@code null} when there is none. */
    public LlmConnection connection(String id) {
        if (id == null) {
            return null;
        }
        for (LlmConnection c : settings.connections()) {
            if (c.id().equals(id)) {
                return c;
            }
        }
        return null;
    }

    /**
     * The key an older {@code ai-settings.json} still contains, handed to the browser once
     * so the user does not have to type it again. The file is rewritten without it.
     */
    public synchronized String takeoverKey() {
        String key = legacyKey;
        if (key == null || key.isBlank()) {
            return null;
        }
        legacyKey = null;
        persist(settings);
        LOG.info("Handed the API key of the old settings file to the browser and removed it");
        return key;
    }

    // ------------------------------------------------------------------ write

    /**
     * Switches the active model to one of the available models of the active connection.
     * Used by the chat page's model selector; it never changes the provider or base URL.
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
        this.settings = attach(updated);
        persist(updated);
        rememberHostSelection(updated);
        LOG.info("Active model changed to {}", candidate);
        return updated.toView();
    }

    /**
     * Switches to a connection and selects one of its models. This is what picking
     * {@code Label / model} in the chat page's model selector does, so a message can go
     * to a local model without re-entering URL and key.
     */
    public synchronized Map<String, Object> selectConnectionModel(String connectionId, String model) {
        String cid = connectionId == null ? "" : connectionId.trim();
        if (cid.isEmpty()) {
            return selectModel(model);
        }
        LlmConnection conn = requireConnection(cid);
        String candidate = model == null ? "" : model.trim();
        if (candidate.isEmpty()) {
            throw new IllegalArgumentException("No model selected.");
        }
        if (!conn.availableModels().contains(candidate)) {
            throw new IllegalArgumentException("Model '" + candidate
                + "' is not in the list of available models of connection '" + cid + "'.");
        }
        if (cid.equals(settings.activeConnection()) && candidate.equals(settings.model())) {
            return settings.toView();
        }
        AiSettings updated = settings.withConnectionModel(cid, candidate);
        this.settings = attach(updated);
        persist(updated);
        rememberHostSelection(updated);
        LOG.info("Active connection/model changed to {} / {}", cid, candidate);
        return updated.toView();
    }

    /** Defines provider, base URL and model of the active connection and applies them. */
    public synchronized Map<String, Object> updateSettings(SettingsRequest request) {
        AiSettings candidate = merge(settings, request);
        String problem = validate(candidate);
        if (problem != null) {
            throw new IllegalArgumentException(problem);
        }
        // The key was only needed to validate the candidate; it is not stored.
        this.settings = attach(candidate);
        persist(this.settings);
        rememberHostSelection(this.settings);
        LOG.info("LLM settings changed: connection={} provider={} baseUrl={} model={}",
            this.settings.activeConnection(), candidate.provider().id(), candidate.baseUrl(),
            candidate.model());
        return this.settings.toView();
    }

    // ------------------------------------------------------------- connections

    /** Adds a connection and returns the whole settings view. */
    public synchronized Map<String, Object> addConnection(ConnectionRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("Request body required.");
        }
        String id = Texts.hasText(request.id()) ? request.id().trim() : nextConnectionId(request);
        if (connection(id) != null) {
            throw new IllegalArgumentException("A connection with id '" + id + "' already exists.");
        }
        LlmConnection conn = buildConnection(id, request);
        String problem = validateConnection(conn, request.apiKey());
        if (problem != null) {
            throw new IllegalArgumentException(problem);
        }
        List<LlmConnection> list = new ArrayList<>(settings.connections());
        list.add(conn);
        // The temperature of a connection request belongs to that connection; the
        // installation-wide value stays what it was.
        AiSettings updated = new AiSettings(list, settings.activeConnection(),
            settings.temperature(), "");
        this.settings = attach(updated);
        persist(updated);
        LOG.info("LLM connection added: {} ({})", id, describe(conn));
        return updated.toView();
    }

    /** Changes one connection; the id stays. */
    public synchronized Map<String, Object> updateConnection(String id, ConnectionRequest request) {
        LlmConnection existing = requireConnection(id);
        if (request == null) {
            throw new IllegalArgumentException("Request body required.");
        }
        LlmConnection conn = mergeConnection(existing, request);
        String problem = validateConnection(conn, request.apiKey());
        if (problem != null) {
            throw new IllegalArgumentException(problem);
        }
        AiSettings updated = settings.withReplaced(conn);
        this.settings = attach(updated);
        persist(updated);
        LOG.info("LLM connection changed: {} ({})", id, describe(conn));
        return updated.toView();
    }

    /** Removes a connection; the last one cannot be deleted. */
    public synchronized Map<String, Object> deleteConnection(String id) {
        LlmConnection existing = requireConnection(id);
        if (settings.connections().size() <= 1) {
            throw new IllegalArgumentException("The last connection cannot be deleted.");
        }
        List<LlmConnection> list = new ArrayList<>(settings.connections());
        list.removeIf(c -> c.id().equals(existing.id()));
        String active = settings.activeConnection().equals(existing.id())
            ? list.get(0).id()
            : settings.activeConnection();
        AiSettings updated = new AiSettings(list, active, settings.temperature(), "");
        this.settings = attach(updated);
        persist(updated);
        rememberHostSelection(updated);
        LOG.info("LLM connection deleted: {}", id);
        return updated.toView();
    }

    /** Makes the given connection the one new messages use. */
    public synchronized Map<String, Object> activateConnection(String id) {
        LlmConnection existing = requireConnection(id);
        if (existing.id().equals(settings.activeConnection())) {
            return settings.toView();
        }
        AiSettings updated = settings.withConnection(existing.id());
        this.settings = attach(updated);
        persist(updated);
        rememberHostSelection(updated);
        LOG.info("Active connection changed to {}", existing.id());
        return updated.toView();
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
        return validateEndpoint(s.provider(), s.baseUrl(), s.hasApiKey());
    }

    /** The same check for one connection and the key supplied with the request. */
    public String validateConnection(LlmConnection c, String apiKey) {
        String problem = validateEndpoint(c.provider(), c.baseUrl(),
            apiKey != null && !apiKey.isBlank());
        if (problem != null) {
            return problem;
        }
        if (c.model() == null || c.model().isBlank()) {
            return "No model configured.";
        }
        String rangeProblem = validateModelSettings(c.defaults());
        if (rangeProblem != null) {
            return rangeProblem;
        }
        for (Map.Entry<String, ModelSettings> e : c.modelSettings().entrySet()) {
            rangeProblem = validateModelSettings(e.getValue());
            if (rangeProblem != null) {
                return "Model '" + e.getKey() + "': " + rangeProblem;
            }
        }
        return null;
    }

    /** Range checks for one per-model layer; {@code null} when every value is usable. */
    private static String validateModelSettings(ModelSettings s) {
        if (s == null) {
            return null;
        }
        if (s.temperature() != null && (s.temperature() < 0 || s.temperature() > 2)) {
            return "Temperature must be between 0 and 2.";
        }
        if (s.maxToolRounds() != null && (s.maxToolRounds() < 1 || s.maxToolRounds() > 100)) {
            return "Max tool rounds must be between 1 and 100.";
        }
        if (s.maxOutputTokens() != null && (s.maxOutputTokens() < 1 || s.maxOutputTokens() > 1_000_000)) {
            return "Max output tokens must be between 1 and 1000000.";
        }
        if (s.maxContextWindow() != null
            && (s.maxContextWindow() < 1 || s.maxContextWindow() > 10_000_000)) {
            return "Max context window must be between 1 and 10000000.";
        }
        return null;
    }

    private static String validateEndpoint(AiProvider provider, String baseUrl, boolean hasKey) {
        if (baseUrl == null || baseUrl.isBlank()) {
            return "No base URL configured for provider '" + provider.id() + "'.";
        }
        if (provider.requiresApiKey() && !hasKey) {
            return "Provider '" + provider.id() + "' requires an API key.";
        }
        return null;
    }

    /**
     * Merges a (possibly partial) request onto the current settings. Blank values mean
     * "keep what is there". The request's key is carried into the result for validation
     * and for the request that follows; it is never persisted.
     */
    public AiSettings merge(AiSettings base, SettingsRequest req) {
        LlmConnection merged = mergeConnection(base.active(), req.provider(), req.baseUrl(),
            req.model(), req.models());
        double temperature = req.temperature() != null ? req.temperature() : base.temperature();
        String apiKey = Texts.hasText(req.apiKey()) ? req.apiKey().trim() : base.apiKey();
        return new AiSettings(replace(base.connections(), merged), base.activeConnection(),
            temperature, apiKey);
    }

    /** Merges the fields of one request onto a connection. */
    public LlmConnection mergeConnection(LlmConnection base, ConnectionRequest req) {
        LlmConnection merged = mergeConnection(base, req.provider(), req.baseUrl(), req.model(),
            req.models());
        String label = Texts.hasText(req.label()) ? req.label().trim() : merged.label();
        // A temperature in a connection request is the connection default, not the
        // installation-wide value: it must not change the other connections.
        ModelSettings defaults = merged.defaults();
        if (req.temperature() != null) {
            defaults = defaults.withTemperature(req.temperature());
        }
        if (req.defaults() != null) {
            defaults = defaults.merge(req.defaults());
        }
        return new LlmConnection(merged.id(), label, merged.provider(), merged.baseUrl(),
            merged.model(), merged.models(), defaults,
            req.modelSettings() != null ? req.modelSettings() : merged.modelSettings());
    }

    private static LlmConnection mergeConnection(LlmConnection base, String provider,
                                                 String baseUrl, String model, List<String> models) {
        AiProvider p = AiProvider.from(Texts.firstNonBlank(provider, base.provider().id()));
        boolean providerChanged = p != base.provider();

        String url;
        if (Texts.hasText(baseUrl)) {
            url = baseUrl.trim();
        } else if (providerChanged) {
            url = p.defaultBaseUrl();
        } else {
            url = base.baseUrl();
        }

        String m;
        if (Texts.hasText(model)) {
            m = model.trim();
        } else if (providerChanged) {
            m = p.defaultModel();
        } else {
            m = base.model();
        }

        // The model list is replaced only when the request carries one; the active model
        // is always part of it so the chat page can select it.
        List<String> ms;
        if (models != null) {
            ms = new ArrayList<>(models);
        } else if (providerChanged) {
            ms = new ArrayList<>();
        } else {
            ms = base.modelsCopy();
        }
        if (Texts.hasText(m) && !ms.contains(m)) {
            ms.add(0, m);
        }
        return new LlmConnection(base.id(), base.label(), p, url, m, ms,
            base.defaults(), base.modelSettings());
    }

    private LlmConnection buildConnection(String id, ConnectionRequest req) {
        AiProvider provider = AiProvider.from(req.provider());
        String label = Texts.hasText(req.label()) ? req.label().trim() : provider.label();
        String baseUrl = Texts.firstNonBlank(req.baseUrl(), provider.defaultBaseUrl());
        String model = Texts.firstNonBlank(req.model(), provider.defaultModel());
        List<String> models = req.models() == null ? new ArrayList<>() : new ArrayList<>(req.models());
        if (Texts.hasText(model) && !models.contains(model.trim())) {
            models.add(0, model.trim());
        }
        ModelSettings defaults = req.defaults() == null ? ModelSettings.EMPTY : req.defaults();
        if (req.temperature() != null) {
            defaults = defaults.withTemperature(req.temperature());
        }
        return new LlmConnection(id, label, provider, baseUrl, model, models, defaults,
            req.modelSettings() == null ? Map.of() : req.modelSettings());
    }

    private String nextConnectionId(ConnectionRequest req) {
        String base = Texts.hasText(req.label())
            ? req.label()
            : AiProvider.from(req.provider()).id();
        String slug = base.trim().toLowerCase(Locale.ROOT)
            .replaceAll("[^a-z0-9]+", "-")
            .replaceAll("^-+|-+$", "");
        if (slug.isEmpty()) {
            slug = "connection";
        }
        String candidate = slug;
        int n = 2;
        while (connection(candidate) != null) {
            candidate = slug + "-" + n++;
        }
        return candidate;
    }

    private LlmConnection requireConnection(String id) {
        LlmConnection conn = connection(id);
        if (conn == null) {
            throw new IllegalArgumentException("Unknown connection '" + id + "'.");
        }
        return conn;
    }

    private static List<LlmConnection> replace(List<LlmConnection> list, LlmConnection updated) {
        List<LlmConnection> out = new ArrayList<>(list.size());
        for (LlmConnection c : list) {
            out.add(c.id().equals(updated.id()) ? updated : c);
        }
        return out;
    }

    // ------------------------------------------------------------- persistence

    private AiSettings loadPersisted() {
        if (!Files.isRegularFile(settingsFile)) {
            return null;
        }
        try {
            JsonNode root = mapper.readTree(Files.readString(settingsFile));
            double temperature = root.path("temperature").asDouble(0.7);

            List<LlmConnection> connections = new ArrayList<>();
            JsonNode conns = root.path("connections");
            if (conns.isArray()) {
                for (JsonNode node : conns) {
                    LlmConnection conn = readConnection(node);
                    if (conn != null) {
                        connections.add(conn);
                    }
                }
            }
            String active = root.path("activeConnection").asText("");
            if (connections.isEmpty()) {
                // The flat format of older versions describes a single connection.
                LlmConnection single = readConnection(root);
                if (single == null) {
                    return null;
                }
                connections.add(single);
                active = single.id();
            }
            String activeId = active;
            if (activeId.isBlank() || connections.stream().noneMatch(c -> c.id().equals(activeId))) {
                active = connections.get(0).id();
            }

            // Older versions stored the key here. It is handed to the browser once and
            // dropped from the file on the next write.
            String key = root.path("apiKey").asText("");
            if (Texts.hasText(key)) {
                legacyKey = key.trim();
            }

            sharedActiveConnection = active;
            AiSettings loaded = new AiSettings(connections, active, temperature, "");
            loaded = applyHostSelection(loaded);
            LOG.info("Loaded persisted LLM settings from {}: {}", settingsFile, describe(loaded));
            return loaded;
        } catch (Exception e) {
            LOG.warn("Could not read persisted LLM settings from {}: {}", settingsFile, e.toString());
            return null;
        }
    }

    private static LlmConnection readConnection(JsonNode node) {
        String providerId = node.path("provider").asText("");
        if (!Texts.hasText(providerId) && !node.has("baseUrl") && !node.has("model")) {
            return null;
        }
        AiProvider provider = AiProvider.from(providerId);
        List<String> models = new ArrayList<>();
        JsonNode modelsNode = node.path("models");
        if (modelsNode.isArray()) {
            for (JsonNode m : modelsNode) {
                if (m.isTextual() && !m.asText().isBlank()) {
                    models.add(m.asText().trim());
                }
            }
        }
        String model = Texts.firstNonBlank(node.path("model").asText(""), provider.defaultModel());
        if (models.isEmpty() && Texts.hasText(model)) {
            models.add(model);
        }
        String id = Texts.firstNonBlank(node.path("id").asText(""),
            AiSettings.DEFAULT_CONNECTION_ID);
        String label = Texts.firstNonBlank(node.path("label").asText(""), provider.label());
        ModelSettings defaults = ModelSettings.fromJson(node.path("defaults"));
        Map<String, ModelSettings> perModel = new LinkedHashMap<>();
        JsonNode perModelNode = node.path("modelSettings");
        if (perModelNode.isObject()) {
            for (Map.Entry<String, JsonNode> e : perModelNode.properties()) {
                ModelSettings layer = ModelSettings.fromJson(e.getValue());
                if (!layer.isEmpty()) {
                    perModel.put(e.getKey(), layer);
                }
            }
        }
        return new LlmConnection(id, label, provider,
            Texts.firstNonBlank(node.path("baseUrl").asText(""), provider.defaultBaseUrl()),
            model, models, defaults, perModel);
    }

    /**
     * The machine's own choice of connection and model, when it has one: a
     * {@code localhost} endpoint exists on one host only, so the shared file only holds
     * the default for a host that has not chosen yet.
     */
    private AiSettings applyHostSelection(AiSettings loaded) {
        if (!host.available() || !host.exists()) {
            return loaded;
        }
        String connection = host.text("activeConnection");
        AiSettings result = loaded;
        if (connection != null && result.connections().stream().anyMatch(c -> c.id().equals(connection))) {
            result = result.withConnection(connection);
        }
        String model = host.text("model");
        if (model != null && result.availableModels().contains(model)) {
            result = result.withModel(model);
        }
        return result;
    }

    /** Records this machine's active connection and model; the shared file keeps its own. */
    private void rememberHostSelection(AiSettings s) {
        if (!host.available()) {
            return;
        }
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("activeConnection", s.activeConnection());
        if (Texts.hasText(s.model())) {
            values.put("model", s.model());
        }
        host.putAll(values);
    }

    private void persist(AiSettings s) {
        try {
            Path parent = settingsFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("temperature", s.temperature());
            // The shared file keeps the default for a host without its own choice; the
            // machine that switched records that in its host file.
            String candidate = sharedActiveConnection;
            boolean stillThere = candidate != null && s.connections().stream()
                .anyMatch(c -> c.id().equals(candidate));
            String sharedActive = stillThere ? candidate : s.activeConnection();
            sharedActiveConnection = sharedActive;
            data.put("activeConnection", sharedActive);
            List<Map<String, Object>> conns = new ArrayList<>();
            for (LlmConnection c : s.connections()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", c.id());
                m.put("label", c.label());
                m.put("provider", c.provider().id());
                m.put("baseUrl", c.baseUrl());
                m.put("model", c.model());
                m.put("models", c.availableModels());
                if (!c.defaults().isEmpty()) {
                    m.put("defaults", c.defaults().toJson());
                }
                if (!c.modelSettings().isEmpty()) {
                    Map<String, Object> perModel = new LinkedHashMap<>();
                    for (Map.Entry<String, ModelSettings> e : c.modelSettings().entrySet()) {
                        perModel.put(e.getKey(), e.getValue().toJson());
                    }
                    m.put("modelSettings", perModel);
                }
                conns.add(m);
            }
            data.put("connections", conns);
            Files.writeString(settingsFile,
                mapper.writerWithDefaultPrettyPrinter().writeValueAsString(data));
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
        return describe(s.active()) + " (active of " + s.connections().size() + ")";
    }

    private static String describe(LlmConnection c) {
        return c.provider().id() + " / " + c.model() + " @ " + c.baseUrl();
    }
}
