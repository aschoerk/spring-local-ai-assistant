package de.aschoerk.assistant.web;

import de.aschoerk.assistant.config.AppProperties;
import de.aschoerk.assistant.service.LlmSettingsService;
import de.aschoerk.assistant.service.ProviderProbeService;
import de.aschoerk.assistant.service.ToolSettingsService;
import de.aschoerk.assistant.tools.WebSearchTools;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * MockMvc slice tests for {@link SettingsController}. The services are mocked so the
 * tests only cover request mapping, JSON binding and error handling.
 */
@WebMvcTest(SettingsController.class)
class SettingsControllerMockMvcTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private LlmSettingsService settings;

    @MockitoBean
    private ProviderProbeService probe;

    @MockitoBean
    private ToolSettingsService toolSettings;

    @MockitoBean
    private WebSearchTools webSearchTools;

    // ------------------------------------------------------------- LLM settings

    @Test
    void getSettingsReturnsTheMaskedView() throws Exception {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("provider", "openrouter");
        view.put("providerLabel", "OpenRouter");
        view.put("model", "anthropic/claude-3.5-sonnet");
        view.put("apiKeyConfigured", true);
        view.put("apiKeyMasked", "sk-or-...abcd");
        when(settings.currentView()).thenReturn(view);

        mockMvc.perform(get("/api/settings"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.provider").value("openrouter"))
            .andExpect(jsonPath("$.model").value("anthropic/claude-3.5-sonnet"))
            .andExpect(jsonPath("$.apiKeyMasked").value("sk-or-...abcd"))
            .andExpect(jsonPath("$.apiKey").doesNotExist());
    }

    @SuppressWarnings("null")
    @Test
    void putSettingsAppliesTheUpdate() throws Exception {
        Map<String, Object> applied = new LinkedHashMap<>();
        applied.put("provider", "ollama");
        applied.put("model", "llama3.2");
        when(settings.updateSettings(any(SettingsRequest.class))).thenReturn(applied);

        mockMvc.perform(put("/api/settings")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"provider":"ollama","baseUrl":"http://localhost:11434/v1","model":"llama3.2"}
                    """))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.provider").value("ollama"))
            .andExpect(jsonPath("$.model").value("llama3.2"));
    }

    @SuppressWarnings("null")
    @Test
    void putSettingsTurnsValidationFailuresIntoBadRequest() throws Exception {
        when(settings.updateSettings(any(SettingsRequest.class)))
            .thenThrow(new IllegalArgumentException("Unknown provider 'nope'."));

        mockMvc.perform(put("/api/settings")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"provider\":\"nope\"}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.error").value(containsString("Unknown provider")));
    }

    @SuppressWarnings("null")
    @Test
    void putSettingsAcceptsAModelList() throws Exception {
        Map<String, Object> applied = new LinkedHashMap<>();
        applied.put("model", "gpt-4o");
        applied.put("models", List.of("gpt-4o", "o3"));
        when(settings.updateSettings(any(SettingsRequest.class))).thenReturn(applied);

        mockMvc.perform(put("/api/settings")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"provider":"openai","model":"gpt-4o","models":["gpt-4o","o3"]}
                    """))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.models[0]").value("gpt-4o"))
            .andExpect(jsonPath("$.models[1]").value("o3"));
    }

    @Test
    void putModelSwitchesTheActiveModel() throws Exception {
        when(settings.selectModel("o3")).thenReturn(Map.of("model", "o3"));

        mockMvc.perform(put("/api/settings/model")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"model\":\"o3\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.model").value("o3"));
    }

    @Test
    void putModelRejectsAnUnavailableModel() throws Exception {
        when(settings.selectModel("nope"))
            .thenThrow(new IllegalArgumentException("Model 'nope' is not in the list of available models."));

        mockMvc.perform(put("/api/settings/model")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"model\":\"nope\"}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.error").value(containsString("not in the list")));
    }

    @SuppressWarnings("null")
    @Test
    void testProviderPassesTheRequestThrough() throws Exception {
        when(probe.testProvider(any(SettingsRequest.class)))
            .thenReturn(Map.of("ok", true, "modelCount", 3, "latencyMs", 12));

        mockMvc.perform(post("/api/settings/test-provider")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.ok").value(true))
            .andExpect(jsonPath("$.modelCount").value(3));
    }

    // ------------------------------------------------------------ tool settings

    @Test
    void getToolsReturnsTheCurrentSettings() throws Exception {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("allowedBasePath", "/home/llmuser/shared");
        view.put("shellEnabled", true);
        view.put("searchMaxResults", 5);
        when(toolSettings.currentView()).thenReturn(view);

        mockMvc.perform(get("/api/settings/tools"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.allowedBasePath").value("/home/llmuser/shared"))
            .andExpect(jsonPath("$.shellEnabled").value(true))
            .andExpect(jsonPath("$.searchMaxResults").value(5));
    }

    @SuppressWarnings("null")
    @Test
    void putToolsAppliesTheUpdate() throws Exception {
        Map<String, Object> applied = new LinkedHashMap<>();
        applied.put("allowedBasePath", "/tmp/shared");
        applied.put("searchBaseUrl", "http://localhost:8888");
        when(toolSettings.update(any(ToolSettingsRequest.class))).thenReturn(applied);

        mockMvc.perform(put("/api/settings/tools")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"allowedBasePath":"/tmp/shared","searchBaseUrl":"http://localhost:8888"}
                    """))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.allowedBasePath").value("/tmp/shared"))
            .andExpect(jsonPath("$.searchBaseUrl").value("http://localhost:8888"));
    }

    @SuppressWarnings("null")
    @Test
    void putToolsTurnsValidationFailuresIntoBadRequest() throws Exception {
        when(toolSettings.update(any(ToolSettingsRequest.class)))
            .thenThrow(new IllegalArgumentException("Shell timeout must be between 1 and 3600 seconds."));

        mockMvc.perform(put("/api/settings/tools")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"shellTimeoutSeconds\":99999}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.error").value(containsString("Shell timeout")));
    }

    // ------------------------------------------------------------ search testing

    @SuppressWarnings("null")
    @Test
    void testSearchRejectsABlankQuery() throws Exception {
        mockMvc.perform(post("/api/settings/tools/test-search")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"query\":\"   \"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.ok").value(false))
            .andExpect(jsonPath("$.error").value("Enter a query to test."));
    }

    @SuppressWarnings("null")
    @Test
    void testSearchReturnsAPreviewOnSuccess() throws Exception {
        AppProperties.Search candidate = new AppProperties.Search();
        candidate.setBaseUrl("http://localhost:8888");
        when(toolSettings.candidateSearch(any())).thenReturn(candidate);
        when(webSearchTools.webSearch(any(AppProperties.Search.class), eq("spring boot")))
            .thenReturn("SearXNG results for \"spring boot\" (1 shown):\n1. Spring Boot");

        mockMvc.perform(post("/api/settings/tools/test-search")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"query\":\"spring boot\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.ok").value(true))
            .andExpect(jsonPath("$.baseUrl").value("http://localhost:8888"))
            .andExpect(jsonPath("$.preview").value(containsString("SearXNG results")));
    }

    @SuppressWarnings("null")
    @Test
    void testSearchSurfacesConnectionFailures() throws Exception {
        AppProperties.Search candidate = new AppProperties.Search();
        candidate.setBaseUrl("http://localhost:1/v1");
        when(toolSettings.candidateSearch(any())).thenReturn(candidate);
        when(webSearchTools.webSearch(any(AppProperties.Search.class), eq("anything")))
            .thenReturn("Search failed: SearXNG is not reachable at http://localhost:1/v1");

        mockMvc.perform(post("/api/settings/tools/test-search")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"query\":\"anything\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.ok").value(false))
            .andExpect(jsonPath("$.error").value(containsString("not reachable")))
            .andExpect(jsonPath("$.preview").doesNotExist());
    }

    @Test
    void providersListsTheKnownPresets() throws Exception {
        when(settings.providerPresets()).thenReturn(List.of(
            Map.of("id", "openrouter", "label", "OpenRouter"),
            Map.of("id", "ollama", "label", "Ollama (local)")));

        mockMvc.perform(get("/api/settings/providers"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.length()").value(2))
            .andExpect(jsonPath("$[0].id").value("openrouter"))
            .andExpect(jsonPath("$[1].id").value("ollama"));
    }
}
