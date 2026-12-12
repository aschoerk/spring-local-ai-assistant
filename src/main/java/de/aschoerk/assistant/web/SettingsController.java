package de.aschoerk.assistant.web;

import de.aschoerk.assistant.config.AppProperties;
import de.aschoerk.assistant.service.LlmSettingsService;
import de.aschoerk.assistant.service.ProviderProbeService;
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
 *   <li>{@code GET  /api/settings}                 – current provider/model (API key masked)</li>
 *   <li>{@code GET  /api/settings/providers}       – known provider presets</li>
 *   <li>{@code PUT  /api/settings}                 – define provider / API key / model and apply</li>
 *   <li>{@code POST /api/settings/test-provider}   – test provider endpoint + API key</li>
 *   <li>{@code POST /api/settings/test-model}      – send a test prompt to the model</li>
 *   <li>{@code GET  /api/settings/tools}           – file/shell/search settings</li>
 *   <li>{@code PUT  /api/settings/tools}           – update + persist tool settings</li>
 *   <li>{@code POST /api/settings/tools/test-search} – run a SearXNG query with candidate settings</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/settings")
public class SettingsController {

    private final LlmSettingsService settings;
    private final ProviderProbeService probe;
    private final ToolSettingsService toolSettings;
    private final WebSearchTools webSearchTools;

    public SettingsController(LlmSettingsService settings, ProviderProbeService probe,
                              ToolSettingsService toolSettings, WebSearchTools webSearchTools) {
        this.settings = settings;
        this.probe = probe;
        this.toolSettings = toolSettings;
        this.webSearchTools = webSearchTools;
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

    /** Switches the active model to one of the models selected on the settings page. */
    @PutMapping("/model")
    public ResponseEntity<?> selectModel(@RequestBody(required = false) Map<String, String> body) {
        String model = body == null ? null : body.get("model");
        try {
            return ResponseEntity.ok(settings.selectModel(model));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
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
