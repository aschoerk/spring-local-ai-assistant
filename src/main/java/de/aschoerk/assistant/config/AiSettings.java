package de.aschoerk.assistant.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Immutable snapshot of the LLM settings: the configured connections, which one is
 * active, and the temperature.
 *
 * <p>{@code apiKey} is not part of the stored state. It is attached for the duration of
 * one request — the browser holds the keys and sends the one that belongs to the
 * connection being used — so the accessors {@link #provider()}, {@link #baseUrl()},
 * {@link #apiKey()} and {@link #model()} describe the active connection as it is used
 * right now.</p>
 */
public final class AiSettings {

    /** Fallback key for local providers that do not check credentials but require a non-blank value. */
    private static final String NO_KEY = "not-needed";

    /** Id of the connection created from the flat, single-connection settings format. */
    public static final String DEFAULT_CONNECTION_ID = "default";

    private static final LlmConnection NONE =
        new LlmConnection("", "", AiProvider.OPENROUTER, "", "", List.of());

    private final List<LlmConnection> connections;
    private final String activeConnection;
    private final double temperature;
    private final String apiKey;

    public AiSettings(List<LlmConnection> connections, String activeConnection,
                      double temperature, String apiKey) {
        this.connections = List.copyOf(connections == null ? List.of() : connections);
        this.activeConnection = activeConnection == null ? "" : activeConnection;
        this.temperature = temperature;
        this.apiKey = apiKey == null ? "" : apiKey;
    }

    /**
     * Single-connection settings. The connection is stored under
     * {@link #DEFAULT_CONNECTION_ID}, so a caller that only knows one endpoint keeps
     * working.
     */
    public AiSettings(AiProvider provider, String baseUrl, String apiKey, String model,
                      double temperature, List<String> models) {
        this(List.of(new LlmConnection(DEFAULT_CONNECTION_ID,
                provider == null ? "" : provider.label(), provider, baseUrl, model, models)),
            DEFAULT_CONNECTION_ID, temperature, apiKey);
    }

    /** Convenience constructor for callers that only know the active model. */
    public AiSettings(AiProvider provider, String baseUrl, String apiKey, String model,
                      double temperature) {
        this(provider, baseUrl, apiKey, model, temperature,
            model == null || model.isBlank() ? List.of() : List.of(model));
    }

    // ------------------------------------------------------------------ state

    public List<LlmConnection> connections() {
        return connections;
    }

    public String activeConnection() {
        return active().id();
    }

    /** The connection the accessors below describe; never {@code null}. */
    public LlmConnection active() {
        for (LlmConnection c : connections) {
            if (c.id().equals(activeConnection)) {
                return c;
            }
        }
        return connections.isEmpty() ? NONE : connections.get(0);
    }

    public AiProvider provider() {
        return active().provider();
    }

    public String baseUrl() {
        return active().baseUrl();
    }

    public String apiKey() {
        return apiKey;
    }

    public String model() {
        return active().model();
    }

    /** The models of the active connection. */
    public List<String> models() {
        return active().availableModels();
    }

    /** The installation-wide temperature: the bottom of the per-model chain. */
    public double temperature() {
        return temperature;
    }

    /** The settings that apply to the model the next request goes to. */
    public ModelSettings modelSettings() {
        return active().settingsFor(model());
    }

    /**
     * The temperature actually sent: the model's own value, else the connection default,
     * else the installation-wide value.
     */
    public double effectiveTemperature() {
        Double perModel = modelSettings().temperature();
        return perModel != null ? perModel : temperature;
    }

    /**
     * False when the model must not receive a {@code temperature} parameter at all
     * (reasoning models reject it).
     */
    public boolean sendsTemperature() {
        Boolean flag = modelSettings().sendTemperature();
        return flag == null || flag;
    }

    /** The tool-round budget of the active model, or {@code fallback} when it sets none. */
    public int maxToolRounds(int fallback) {
        Integer rounds = modelSettings().maxToolRounds();
        return rounds != null && rounds > 0 ? rounds : fallback;
    }

    public boolean hasApiKey() {
        return apiKey != null && !apiKey.isBlank();
    }

    /** Key to hand to the OpenAI API client; local providers get a placeholder. */
    public String effectiveApiKey() {
        return hasApiKey() ? apiKey : NO_KEY;
    }

    public String maskedApiKey() {
        if (!hasApiKey()) {
            return "";
        }
        String key = apiKey;
        if (key.length() <= 8) {
            return "****";
        }
        return key.substring(0, 6) + "..." + key.substring(key.length() - 4);
    }

    /** Sanitised view for the UI/API — never exposes the raw key. */
    public Map<String, Object> toView() {
        LlmConnection a = active();
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("provider", a.provider().id());
        view.put("providerLabel", a.provider().label());
        view.put("baseUrl", a.baseUrl());
        view.put("model", a.model());
        view.put("models", a.availableModels());
        view.put("temperature", temperature);
        view.put("effectiveTemperature", effectiveTemperature());
        view.put("sendsTemperature", sendsTemperature());
        view.put("modelSettings", modelSettings().toView());
        view.put("apiKeyConfigured", hasApiKey());
        view.put("apiKeyMasked", maskedApiKey());
        view.put("apiKeyRequired", a.provider().requiresApiKey());
        view.put("activeConnection", a.id());
        List<Map<String, Object>> conns = new ArrayList<>();
        for (LlmConnection c : connections) {
            conns.add(c.toView());
        }
        view.put("connections", conns);
        return view;
    }

    /**
     * Models the chat page may offer for the active connection. Falls back to the active
     * model when the list is empty (e.g. a settings file written before the list existed).
     */
    public List<String> availableModels() {
        return active().availableModels();
    }

    /** Copy of the model list, for callers that want to mutate it. */
    public List<String> modelsCopy() {
        return active().modelsCopy();
    }

    // ------------------------------------------------------------------ copies

    public AiSettings withApiKey(String newApiKey) {
        return new AiSettings(connections, activeConnection, temperature, newApiKey);
    }

    public AiSettings withTemperature(double newTemperature) {
        return new AiSettings(connections, activeConnection, newTemperature, apiKey);
    }

    /** Replaces the active model of the active connection. */
    public AiSettings withModel(String newModel) {
        return replaceActive(active().withModel(newModel));
    }

    /** Replaces the model list of the active connection. */
    public AiSettings withModels(List<String> newModels) {
        return replaceActive(active().withModels(newModels));
    }

    /** Switches the active connection; unknown ids are rejected. */
    public AiSettings withConnection(String id) {
        if (id == null || id.isBlank()) {
            return this;
        }
        for (LlmConnection c : connections) {
            if (c.id().equals(id)) {
                return new AiSettings(connections, id, temperature, apiKey);
            }
        }
        throw new IllegalArgumentException("Unknown connection '" + id + "'.");
    }

    /** Switches to the given connection and selects one of its models. */
    public AiSettings withConnectionModel(String connectionId, String newModel) {
        AiSettings switched = withConnection(connectionId);
        return switched.withModel(newModel);
    }

    /** Replaces one connection by its id and keeps the rest untouched. */
    public AiSettings withReplaced(LlmConnection updated) {
        List<LlmConnection> list = new ArrayList<>(connections.size());
        for (LlmConnection c : connections) {
            list.add(c.id().equals(updated.id()) ? updated : c);
        }
        return new AiSettings(list, activeConnection, temperature, apiKey);
    }

    private AiSettings replaceActive(LlmConnection updated) {
        return withReplaced(updated);
    }
}
