package de.aschoerk.assistant.web;

import de.aschoerk.assistant.service.AiClientService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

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
 * </ul>
 */
@RestController
@RequestMapping("/api/settings")
public class SettingsController {

    private final AiClientService ai;

    public SettingsController(AiClientService ai) {
        this.ai = ai;
    }

    @GetMapping
    public Map<String, Object> get() {
        return ai.currentView();
    }

    @GetMapping("/providers")
    public List<Map<String, Object>> providers() {
        return ai.providerPresets();
    }

    @PutMapping
    public ResponseEntity<?> update(@RequestBody(required = false) SettingsRequest request) {
        if (request == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "Request body required."));
        }
        try {
            return ResponseEntity.ok(ai.updateSettings(request));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/test-provider")
    public Map<String, Object> testProvider(@RequestBody(required = false) SettingsRequest request) {
        return ai.testProvider(request);
    }

    @PostMapping("/models")
    public Map<String, Object> models(@RequestBody(required = false) SettingsRequest request) {
        return ai.listModels(request);
    }

    @PostMapping("/test-model")
    public Map<String, Object> testModel(@RequestBody(required = false) SettingsRequest request) {
        return ai.testModel(request);
    }
}
