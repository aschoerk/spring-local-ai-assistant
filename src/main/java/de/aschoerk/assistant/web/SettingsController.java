package de.aschoerk.assistant.web;

import de.aschoerk.assistant.config.AppProperties;
import de.aschoerk.assistant.service.LlmSettingsService;
import de.aschoerk.assistant.service.ProviderProbeService;
import de.aschoerk.assistant.service.ToolRegistry;
import de.aschoerk.assistant.service.ToolSettingsService;
import de.aschoerk.assistant.tools.WebSearchTools;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Runtime configuration of the LLM connection.
 *
 * <ul>
 *   <li>{@code GET  /api/settings}                 – active connection/model plus all connections</li>
 *   <li>{@code GET  /api/settings/providers}       – known provider presets</li>
 *   <li>{@code PUT  /api/settings}                 – define provider / model of the active connection</li>
 *   <li>{@code PUT  /api/settings/model}           – switch the active model (and connection)</li>
 *   <li>{@code GET  /api/settings/connections}     – the configured connections</li>
 *   <li>{@code POST /api/settings/connections}     – add a connection</li>
 *   <li>{@code PUT  /api/settings/connections/{id}} – change a connection</li>
 *   <li>{@code DELETE /api/settings/connections/{id}} – remove a connection</li>
 *   <li>{@code PUT  /api/settings/connections/{id}/activate} – make it the active one</li>
 *   <li>{@code POST /api/settings/keys/takeover}   – hand over a key from an old settings file</li>
 *   <li>{@code POST /api/settings/test-provider}   – test provider endpoint + API key</li>
 *   <li>{@code POST /api/settings/test-model}      – send a test prompt to the model</li>
 *   <li>{@code GET  /api/settings/tools}           – file/shell/search settings</li>
 *   <li>{@code PUT  /api/settings/tools}           – update + persist tool settings</li>
 *   <li>{@code POST /api/settings/tools/test-search} – run a SearXNG query with candidate settings</li>
 * </ul>
 *
 * <p>No API key is stored on the server. The keys live in the browser and are sent with
 * the request that needs them — in the body of the probe and connection calls, and in the
 * {@code X-Provider-Key} header of the chat calls.</p>
 */
@RestController
@RequestMapping("/api/settings")
public class SettingsController {

    private final LlmSettingsService settings;
    private final ProviderProbeService probe;
    private final ToolSettingsService toolSettings;
    private final WebSearchTools webSearchTools;
    private final ToolRegistry toolRegistry;

    public SettingsController(LlmSettingsService settings, ProviderProbeService probe,
                              ToolSettingsService toolSettings, WebSearchTools webSearchTools,
                              ToolRegistry toolRegistry) {
        this.settings = settings;
        this.probe = probe;
        this.toolSettings = toolSettings;
        this.webSearchTools = webSearchTools;
        this.toolRegistry = toolRegistry;
    }

    @GetMapping
    public Map<String, Object> get() {
        return settings.currentView();
    }

    @GetMapping("/providers")
    public List<Map<String, Object>> providers() {
        return settings.providerPresets();
    }

    @PutMapping
    public ResponseEntity<?> update(@RequestBody(required = false) SettingsRequest request) {
        if (request == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "Request body required."));
        }
        try {
            return ResponseEntity.ok(settings.updateSettings(request));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    /**
     * Switches the active model to one of the models selected on the settings page. With
     * a {@code connection} in the body it switches to that connection as well, which is
     * what picking {@code Label / model} in the chat page's selector does.
     */
    @PutMapping("/model")
    public ResponseEntity<?> selectModel(@RequestBody(required = false) Map<String, String> body) {
        String model = body == null ? null : body.get("model");
        String connection = body == null ? null : body.get("connection");
        try {
            return ResponseEntity.ok(connection == null || connection.isBlank()
                ? settings.selectModel(model)
                : settings.selectConnectionModel(connection, model));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    // -------------------------------------------------------------- connections

    @GetMapping("/connections")
    public List<Map<String, Object>> connections() {
        List<Map<String, Object>> out = new java.util.ArrayList<>();
        for (de.aschoerk.assistant.config.LlmConnection c : settings.connections()) {
            out.add(c.toView());
        }
        return out;
    }

    @PostMapping("/connections")
    public ResponseEntity<?> addConnection(@RequestBody(required = false) ConnectionRequest request) {
        try {
            return ResponseEntity.ok(settings.addConnection(request));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @PutMapping("/connections/{id}")
    public ResponseEntity<?> updateConnection(@PathVariable String id,
                                              @RequestBody(required = false) ConnectionRequest request) {
        try {
            return ResponseEntity.ok(settings.updateConnection(id, request));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @DeleteMapping("/connections/{id}")
    public ResponseEntity<?> deleteConnection(@PathVariable String id) {
        try {
            return ResponseEntity.ok(settings.deleteConnection(id));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @PutMapping("/connections/{id}/activate")
    public ResponseEntity<?> activateConnection(@PathVariable String id) {
        try {
            return ResponseEntity.ok(settings.activateConnection(id));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    /**
     * Hands over the API key an older {@code ai-settings.json} still contains, so the
     * browser can keep it from now on. The server drops it from the file.
     */
    @PostMapping("/keys/takeover")
    public Map<String, Object> takeoverKey() {
        String key = settings.takeoverKey();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("apiKey", key);
        return out;
    }

    @PostMapping("/test-provider")
    public Map<String, Object> testProvider(@RequestBody(required = false) SettingsRequest request) {
        return probe.testProvider(request);
    }

    @PostMapping("/models")
    public Map<String, Object> models(@RequestBody(required = false) SettingsRequest request) {
        return probe.listModels(request);
    }

    @PostMapping("/test-model")
    public Map<String, Object> testModel(@RequestBody(required = false) SettingsRequest request) {
        return probe.testModel(request);
    }

    // ------------------------------------------------------------ tool settings

    @GetMapping("/tools")
    public Map<String, Object> tools() {
        return toolSettings.currentView();
    }

    @PutMapping("/tools")
    public ResponseEntity<?> updateTools(@RequestBody(required = false) ToolSettingsRequest request) {
        try {
            return ResponseEntity.ok(toolSettings.update(request));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    /**
     * Every registered tool with its description and whether the machine-level settings
     * enable it, so the settings page can offer a switch per model.
     */
    @GetMapping("/tools/catalog")
    public List<Map<String, Object>> toolCatalog() {
        return toolRegistry.toolCatalog();
    }

    /**
     * Drops this machine's settings file: the machine-class values (base path, SearXNG
     * address, shell availability, build timeouts, allowlist) fall back to the shared
     * {@code tool-settings.json} and the environment defaults.
     */
    @DeleteMapping("/host")
    public Map<String, Object> resetHost() {
        return toolSettings.resetHostOverrides();
    }

    @PostMapping("/tools/test-search")
    public Map<String, Object> testSearch(@RequestBody(required = false) SearchTestRequest body) {
        if (body == null) {
            return Map.of("ok", false, "error", "Enter a query to test.", "latencyMs", 0);
        }
        String query = body.query() == null ? "" : body.query().trim();
        if (query.isBlank()) {
            return Map.of("ok", false, "error", "Enter a query to test.", "latencyMs", 0);
        }
        AppProperties.Search candidate = toolSettings.candidateSearch(body.settings());

        long start = System.nanoTime();
        String result = webSearchTools.webSearch(candidate, query);
        long latencyMs = (System.nanoTime() - start) / 1_000_000;

        Map<String, Object> out = new LinkedHashMap<>();
        boolean ok = isSearchSuccess(result);
        out.put("ok", ok);
        out.put("latencyMs", latencyMs);
        out.put("baseUrl", candidate.getBaseUrl());
        if (ok) {
            out.put("preview", result);
        } else {
            out.put("error", result);
        }
        return out;
    }

    private static boolean isSearchSuccess(String result) {
        if (result == null) {
            return false;
        }
        return !result.startsWith("Search failed")
            && !result.startsWith("SearXNG refused")
            && !result.startsWith("SearXNG rejected")
            && !result.startsWith("SearXNG rate-limited")
            && !result.startsWith("Web search is disabled")
            && !result.startsWith("Error:");
    }
}
