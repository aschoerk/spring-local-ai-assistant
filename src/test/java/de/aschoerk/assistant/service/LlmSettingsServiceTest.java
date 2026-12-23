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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for {@link LlmSettingsService}: defaults, merge rules, validation,
 * persistence and the provider presets. No network is touched.
 */
class LlmSettingsServiceTest {

    private static AppProperties props(Path dir) {
        AppProperties props = new AppProperties();
        props.getAi().setSettingsFile(dir.resolve("ai-settings.json").toString());
        // The per-host file is derived from the tool settings file's directory; without
        // this it would land in the working directory instead of the test temp dir.
        props.setToolsSettingsFile(dir.resolve("tool-settings.json").toString());
        props.setHostId("testhost");
        return props;
    }

    private static SettingsRequest request(String provider, String baseUrl, String apiKey,
                                           String model, Double temperature) {
        return new SettingsRequest(provider, baseUrl, apiKey, model, temperature);
    }

    // ------------------------------------------------------------- defaults

    @Test
    void withoutAFileTheDefaultsComeFromTheProperties(@TempDir Path dir) {
        AppProperties props = props(dir);
        props.getAi().setProvider("openai");
        props.getAi().setApiKey("sk-test");
        props.getAi().setModel("gpt-4o-mini");

        AiSettings current = new LlmSettingsService(props).current();

        assertThat(current.provider()).isEqualTo(AiProvider.OPENAI);
        assertThat(current.baseUrl()).isEqualTo(AiProvider.OPENAI.defaultBaseUrl());
        assertThat(current.apiKey()).isEqualTo("sk-test");
        assertThat(current.model()).isEqualTo("gpt-4o-mini");
    }

    @Test
    void blankBaseUrlAndModelFallBackToTheProviderDefaults(@TempDir Path dir) {
        AppProperties props = props(dir);
        props.getAi().setProvider("ollama");
        props.getAi().setBaseUrl("");
        props.getAi().setModel("");

        AiSettings current = new LlmSettingsService(props).current();

        assertThat(current.baseUrl()).isEqualTo(AiProvider.OLLAMA.defaultBaseUrl());
        assertThat(current.model()).isEqualTo(AiProvider.OLLAMA.defaultModel());
    }

    @Test
    void anIncompleteConnectionDoesNotFailAtStartup(@TempDir Path dir) {
        AppProperties props = props(dir);
        props.getAi().setProvider("openai");
        props.getAi().setApiKey("");

        // Must not throw even though the provider requires a key.
        LlmSettingsService service = new LlmSettingsService(props);

        assertThat(service.validate(service.current())).contains("requires an API key");
    }

    // ------------------------------------------------------------- reading

    @Test
    void currentViewNeverExposesTheRawKey(@TempDir Path dir) {
        AppProperties props = props(dir);
        props.getAi().setApiKey("sk-1234567890abcdef");

        Map<String, Object> view = new LlmSettingsService(props).currentView();

        assertThat(view.get("apiKeyConfigured")).isEqualTo(true);
        assertThat(view.get("apiKeyMasked")).isEqualTo("sk-123...cdef");
        assertThat(view).doesNotContainKey("apiKey");
    }

    @Test
    void providerPresetsListEveryProvider(@TempDir Path dir) {
        List<Map<String, Object>> presets = new LlmSettingsService(props(dir)).providerPresets();

        assertThat(presets).hasSize(AiProvider.values().length);
        assertThat(presets).allSatisfy(p -> assertThat(p)
            .containsKeys("id", "label", "baseUrl", "requiresApiKey", "defaultModel"));
        assertThat(presets).extracting(p -> p.get("id"))
            .contains("openrouter", "openai", "ollama", "custom");
    }

    @Test
    void currentModelAndDescribeReflectTheActiveConnection(@TempDir Path dir) {
        AppProperties props = props(dir);
        props.getAi().setProvider("openai");
        props.getAi().setModel("gpt-4o-mini");
        LlmSettingsService service = new LlmSettingsService(props);

        assertThat(service.currentModel()).isEqualTo("gpt-4o-mini");
        assertThat(service.describeCurrent()).contains("openai").contains("gpt-4o-mini");
    }

    // ------------------------------------------------------------- merge

    @Test
    void mergeKeepsBlankFields(@TempDir Path dir) {
        LlmSettingsService service = new LlmSettingsService(props(dir));
        AiSettings base = service.current();

        AiSettings merged = service.merge(base, request(null, "", "", "", null));

        assertThat(merged.provider()).isEqualTo(base.provider());
        assertThat(merged.baseUrl()).isEqualTo(base.baseUrl());
        assertThat(merged.apiKey()).isEqualTo(base.apiKey());
        assertThat(merged.model()).isEqualTo(base.model());
        assertThat(merged.temperature()).isEqualTo(base.temperature());
    }

    @Test
    void mergeAppliesTheGivenFields(@TempDir Path dir) {
        LlmSettingsService service = new LlmSettingsService(props(dir));
        AiSettings base = service.current();

        AiSettings merged = service.merge(base,
            request("openai", "http://x/v1", "new-key", "gpt-4o", 0.2));

        assertThat(merged.provider()).isEqualTo(AiProvider.OPENAI);
        assertThat(merged.baseUrl()).isEqualTo("http://x/v1");
        assertThat(merged.apiKey()).isEqualTo("new-key");
        assertThat(merged.model()).isEqualTo("gpt-4o");
        assertThat(merged.temperature()).isEqualTo(0.2);
    }

    @Test
    void changingTheProviderUsesItsDefaultsWhenNoUrlOrModelIsGiven(@TempDir Path dir) {
        LlmSettingsService service = new LlmSettingsService(props(dir));

        AiSettings merged = service.merge(service.current(), request("ollama", null, null, null, null));

        assertThat(merged.provider()).isEqualTo(AiProvider.OLLAMA);
        assertThat(merged.baseUrl()).isEqualTo(AiProvider.OLLAMA.defaultBaseUrl());
        assertThat(merged.model()).isEqualTo(AiProvider.OLLAMA.defaultModel());
    }

    @Test
    void mergeTrimsWhitespace(@TempDir Path dir) {
        LlmSettingsService service = new LlmSettingsService(props(dir));

        AiSettings merged = service.merge(service.current(),
            request("  openai  ", "  http://x/v1  ", "  key  ", "  gpt-4o  ", null));

        assertThat(merged.baseUrl()).isEqualTo("http://x/v1");
        assertThat(merged.apiKey()).isEqualTo("key");
        assertThat(merged.model()).isEqualTo("gpt-4o");
    }

    // ------------------------------------------------------------- validation

    @Test
    void validateRejectsAMissingBaseUrl(@TempDir Path dir) {
        LlmSettingsService service = new LlmSettingsService(props(dir));

        assertThat(service.validate(new AiSettings(AiProvider.CUSTOM, "", "k", "m", 0.7)))
            .contains("No base URL");
    }

    @Test
    void validateRejectsAMissingKeyForAProviderThatNeedsOne(@TempDir Path dir) {
        LlmSettingsService service = new LlmSettingsService(props(dir));

        assertThat(service.validate(new AiSettings(AiProvider.OPENAI,
            AiProvider.OPENAI.defaultBaseUrl(), "", "gpt-4o-mini", 0.7)))
            .contains("requires an API key");
    }

    @Test
    void validateAcceptsALocalProviderWithoutAKey(@TempDir Path dir) {
        LlmSettingsService service = new LlmSettingsService(props(dir));

        assertThat(service.validate(new AiSettings(AiProvider.OLLAMA,
            AiProvider.OLLAMA.defaultBaseUrl(), "", "llama3.2", 0.7))).isNull();
    }

    @Test
    void validateRejectsAMissingModel(@TempDir Path dir) {
        LlmSettingsService service = new LlmSettingsService(props(dir));

        assertThat(service.validate(new AiSettings(AiProvider.OLLAMA,
            AiProvider.OLLAMA.defaultBaseUrl(), "", "  ", 0.7)))
            .contains("No model configured");
    }

    @Test
    void validateEndpointOnlyChecksUrlAndCredentials(@TempDir Path dir) {
        LlmSettingsService service = new LlmSettingsService(props(dir));

        // A missing model is fine for the endpoint check.
        assertThat(service.validateEndpoint(new AiSettings(AiProvider.OLLAMA,
            AiProvider.OLLAMA.defaultBaseUrl(), "", "", 0.7))).isNull();
    }

    // ------------------------------------------------------------- connections

    @Test
    void aFreshServiceHasOneConnectionBuiltFromTheProperties(@TempDir Path dir) {
        AppProperties props = props(dir);
        props.getAi().setProvider("openai");
        props.getAi().setModel("gpt-4o-mini");

        LlmSettingsService service = new LlmSettingsService(props);

        assertThat(service.connections()).hasSize(1);
        assertThat(service.currentConnection()).isEqualTo(AiSettings.DEFAULT_CONNECTION_ID);
        assertThat(service.connections().get(0).model()).isEqualTo("gpt-4o-mini");
    }

    @Test
    void addConnectionStoresASecondEndpointWithoutAKey(@TempDir Path dir) throws Exception {
        LlmSettingsService service = new LlmSettingsService(props(dir));

        service.addConnection(new ConnectionRequest(null, "Local Ollama", "ollama",
            "http://localhost:11434/v1", null, "llama3.2", List.of("llama3.2", "qwen3")));

        assertThat(service.connections()).hasSize(2);
        LlmConnection added = service.connection("local-ollama");
        assertThat(added).isNotNull();
        assertThat(added.baseUrl()).isEqualTo("http://localhost:11434/v1");
        assertThat(added.availableModels()).containsExactly("llama3.2", "qwen3");
        assertThat(Files.readString(dir.resolve("ai-settings.json"))).doesNotContain("apiKey");
    }

    @Test
    void addConnectionRejectsAMissingKeyForAProviderThatNeedsOne(@TempDir Path dir) {
        LlmSettingsService service = new LlmSettingsService(props(dir));

        assertThatThrownBy(() -> service.addConnection(new ConnectionRequest(null, "Second",
            "openai", "http://x/v1", "", "gpt-4o", List.of("gpt-4o"))))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("requires an API key");
        assertThat(service.connections()).hasSize(1);
    }

    @Test
    void addConnectionAcceptsAKeyItDoesNotStore(@TempDir Path dir) throws Exception {
        LlmSettingsService service = new LlmSettingsService(props(dir));

        service.addConnection(new ConnectionRequest(null, "Second", "openai", "http://x/v1",
            "sk-secret-key", "gpt-4o", List.of("gpt-4o")));

        assertThat(service.connections()).hasSize(2);
        assertThat(Files.readString(dir.resolve("ai-settings.json"))).doesNotContain("sk-secret-key");
    }

    @Test
    void updateConnectionKeepsTheIdAndChangesTheModel(@TempDir Path dir) {
        LlmSettingsService service = new LlmSettingsService(props(dir));
        service.addConnection(new ConnectionRequest(null, "Second", "ollama", "http://x/v1",
            null, "llama3.2", List.of("llama3.2")));

        service.updateConnection("second", new ConnectionRequest(null, "Second", "ollama",
            "http://x/v1", null, "qwen3", List.of("qwen3")));

        LlmConnection updated = service.connection("second");
        assertThat(updated.model()).isEqualTo("qwen3");
        assertThat(updated.availableModels()).containsExactly("qwen3");
    }

    @Test
    void theLastConnectionCannotBeDeleted(@TempDir Path dir) {
        LlmSettingsService service = new LlmSettingsService(props(dir));

        assertThatThrownBy(() -> service.deleteConnection(AiSettings.DEFAULT_CONNECTION_ID))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("last connection");
    }

    @Test
    void deletingTheActiveConnectionActivatesAnotherOne(@TempDir Path dir) {
        LlmSettingsService service = new LlmSettingsService(props(dir));
        service.addConnection(new ConnectionRequest(null, "Second", "ollama", "http://x/v1",
            null, "llama3.2", List.of("llama3.2")));

        service.deleteConnection(AiSettings.DEFAULT_CONNECTION_ID);

        assertThat(service.connections()).hasSize(1);
        assertThat(service.currentConnection()).isEqualTo("second");
    }

    @Test
    void activateConnectionSwitchesTheActiveOne(@TempDir Path dir) {
        LlmSettingsService service = new LlmSettingsService(props(dir));
        service.addConnection(new ConnectionRequest(null, "Second", "ollama", "http://x/v1",
            null, "llama3.2", List.of("llama3.2")));

        service.activateConnection("second");

        assertThat(service.currentConnection()).isEqualTo("second");
        assertThat(service.current().baseUrl()).isEqualTo("http://x/v1");
        assertThat(new LlmSettingsService(props(dir)).currentConnection()).isEqualTo("second");
    }

    @Test
    void selectConnectionModelSwitchesConnectionAndModelTogether(@TempDir Path dir) {
        LlmSettingsService service = new LlmSettingsService(props(dir));
        service.addConnection(new ConnectionRequest(null, "Second", "ollama", "http://x/v1",
            null, "llama3.2", List.of("llama3.2", "qwen3")));

        Map<String, Object> view = service.selectConnectionModel("second", "qwen3");

        assertThat(view.get("activeConnection")).isEqualTo("second");
        assertThat(view.get("model")).isEqualTo("qwen3");
        assertThat(service.current().baseUrl()).isEqualTo("http://x/v1");
    }

    @Test
    void selectConnectionModelRejectsAModelOfAnotherConnection(@TempDir Path dir) {
        LlmSettingsService service = new LlmSettingsService(props(dir));
        service.addConnection(new ConnectionRequest(null, "Second", "ollama", "http://x/v1",
            null, "llama3.2", List.of("llama3.2")));

        assertThatThrownBy(() -> service.selectConnectionModel("second", "gpt-4o"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("not in the list of available models");
        assertThat(service.currentConnection()).isEqualTo(AiSettings.DEFAULT_CONNECTION_ID);
    }

    // ------------------------------------------------------------- updateSettings

    @Test
    void updateSettingsAppliesAndPersists(@TempDir Path dir) throws Exception {
        AppProperties props = props(dir);
        LlmSettingsService service = new LlmSettingsService(props);

        Map<String, Object> view = service.updateSettings(
            request("openai", "http://x/v1", "new-key", "gpt-4o", 0.3));

        assertThat(view.get("provider")).isEqualTo("openai");
        assertThat(service.current().temperature()).isEqualTo(0.3);

        JsonNode persisted = new ObjectMapper()
            .readTree(Files.readString(dir.resolve("ai-settings.json")));
        assertThat(persisted.path("temperature").asDouble()).isEqualTo(0.3);
        assertThat(persisted.path("activeConnection").asText()).isEqualTo("default");
        JsonNode conn = persisted.path("connections").get(0);
        assertThat(conn.path("provider").asText()).isEqualTo("openai");
        assertThat(conn.path("baseUrl").asText()).isEqualTo("http://x/v1");
        assertThat(conn.path("model").asText()).isEqualTo("gpt-4o");
        // The key was used to validate the candidate and is not part of the file.
        assertThat(persisted.has("apiKey")).isFalse();
        assertThat(conn.has("apiKey")).isFalse();
    }

    @Test
    void updateSettingsRejectsAnInvalidCandidate(@TempDir Path dir) {
        LlmSettingsService service = new LlmSettingsService(props(dir));

        assertThatThrownBy(() -> service.updateSettings(
            request("openai", "http://x/v1", "", "gpt-4o", null)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("requires an API key");
    }

    /**
     * The key used to be stored, so a host change without re-entering it was refused.
     * With the key living in the browser the server has nothing to protect: the request
     * that talks to the new host brings its own key.
     */
    @Test
    void updateSettingsAcceptsAHostChangeWithoutAKey(@TempDir Path dir) {
        AppProperties props = props(dir);
        props.getAi().setApiKey("fallback-key");
        LlmSettingsService service = new LlmSettingsService(props);

        service.updateSettings(request(null, "http://other/v1", null, null, null));

        assertThat(service.current().baseUrl()).isEqualTo("http://other/v1");
    }

    // ------------------------------------------------------------- persistence

    @Test
    void aPersistedFileWinsOverTheProperties(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("ai-settings.json"), """
            {
              "provider": "openai",
              "baseUrl": "http://persisted/v1",
              "model": "persisted-model",
              "temperature": 0.1
            }
            """);
        AppProperties props = props(dir);
        props.getAi().setProvider("ollama");

        AiSettings current = new LlmSettingsService(props).current();

        assertThat(current.provider()).isEqualTo(AiProvider.OPENAI);
        assertThat(current.baseUrl()).isEqualTo("http://persisted/v1");
        assertThat(current.model()).isEqualTo("persisted-model");
        assertThat(current.temperature()).isEqualTo(0.1);
    }

    /**
     * A file written by an older version still contains the key. It is handed to the
     * browser once — so the user does not have to type it again — and dropped from the
     * file, which is then rewritten without it.
     */
    @Test
    void theKeyOfAnOldSettingsFileIsHandedOverOnceAndThenRemoved(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("ai-settings.json"), """
            {
              "provider": "openai",
              "baseUrl": "http://persisted/v1",
              "apiKey": "persisted-key",
              "model": "persisted-model",
              "temperature": 0.1
            }
            """);
        LlmSettingsService service = new LlmSettingsService(props(dir));

        // The stored settings never carry the key.
        assertThat(service.current().apiKey()).isEmpty();
        assertThat(service.takeoverKey()).isEqualTo("persisted-key");
        // Only once, and the file no longer holds it.
        assertThat(service.takeoverKey()).isNull();
        assertThat(Files.readString(dir.resolve("ai-settings.json")))
            .doesNotContain("persisted-key");
        assertThat(new LlmSettingsService(props(dir)).takeoverKey()).isNull();
    }

    @Test
    void aPersistedFileWithBlankUrlAndModelUsesTheProviderDefaults(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("ai-settings.json"), """
            { "provider": "ollama", "baseUrl": "", "apiKey": "", "model": "" }
            """);

        AiSettings current = new LlmSettingsService(props(dir)).current();

        assertThat(current.baseUrl()).isEqualTo(AiProvider.OLLAMA.defaultBaseUrl());
        assertThat(current.model()).isEqualTo(AiProvider.OLLAMA.defaultModel());
    }

    @Test
    void aCorruptSettingsFileFallsBackToTheProperties(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("ai-settings.json"), "{ not json");
        AppProperties props = props(dir);
        props.getAi().setProvider("openai");
        props.getAi().setApiKey("sk-test");

        AiSettings current = new LlmSettingsService(props).current();

        assertThat(current.provider()).isEqualTo(AiProvider.OPENAI);
        assertThat(current.apiKey()).isEqualTo("sk-test");
    }

    @Test
    void thePersistedFileIsOwnerReadWriteOnly(@TempDir Path dir) throws Exception {
        LlmSettingsService service = new LlmSettingsService(props(dir));

        service.updateSettings(request("openai", "http://x/v1", "k", "gpt-4o", null));

        assertThat(Files.getPosixFilePermissions(dir.resolve("ai-settings.json")))
            .containsExactlyInAnyOrder(java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                java.nio.file.attribute.PosixFilePermission.OWNER_WRITE);
    }

    // ------------------------------------------------------- multiple models

    @Test
    void theModelListIsPersistedAndReloaded(@TempDir Path dir) throws Exception {
        LlmSettingsService service = new LlmSettingsService(props(dir));

        service.updateSettings(new SettingsRequest("openai", "http://x/v1", "k", "gpt-4o", null,
            List.of("gpt-4o", "gpt-4o-mini", "o3")));

        assertThat(service.availableModels()).containsExactly("gpt-4o", "gpt-4o-mini", "o3");

        LlmSettingsService reloaded = new LlmSettingsService(props(dir));
        assertThat(reloaded.availableModels()).containsExactly("gpt-4o", "gpt-4o-mini", "o3");
        assertThat(reloaded.currentModel()).isEqualTo("gpt-4o");
    }

    @Test
    void theActiveModelIsAddedToTheListWhenMissing(@TempDir Path dir) {
        LlmSettingsService service = new LlmSettingsService(props(dir));

        service.updateSettings(new SettingsRequest("openai", "http://x/v1", "k", "gpt-4o", null,
            List.of("gpt-4o-mini")));

        assertThat(service.availableModels()).containsExactly("gpt-4o", "gpt-4o-mini");
        assertThat(service.currentModel()).isEqualTo("gpt-4o");
    }

    @Test
    void theModelListIsDeduplicatedAndTrimmed(@TempDir Path dir) {
        LlmSettingsService service = new LlmSettingsService(props(dir));

        service.updateSettings(new SettingsRequest("openai", "http://x/v1", "k", "gpt-4o", null,
            List.of(" gpt-4o ", "gpt-4o", "", "o3")));

        assertThat(service.availableModels()).containsExactly("gpt-4o", "o3");
    }

    @Test
    void selectModelSwitchesTheActiveModelAndPersistsIt(@TempDir Path dir) {
        LlmSettingsService service = new LlmSettingsService(props(dir));
        service.updateSettings(new SettingsRequest("openai", "http://x/v1", "k", "gpt-4o", null,
            List.of("gpt-4o", "o3")));

        Map<String, Object> view = service.selectModel("o3");

        assertThat(view.get("model")).isEqualTo("o3");
        assertThat(service.currentModel()).isEqualTo("o3");
        assertThat(new LlmSettingsService(props(dir)).currentModel()).isEqualTo("o3");
    }

    @Test
    void selectModelRejectsAModelThatIsNotAvailable(@TempDir Path dir) {
        LlmSettingsService service = new LlmSettingsService(props(dir));
        service.updateSettings(new SettingsRequest("openai", "http://x/v1", "k", "gpt-4o", null,
            List.of("gpt-4o")));

        assertThatThrownBy(() -> service.selectModel("not-in-the-list"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("not in the list of available models");
        assertThat(service.currentModel()).isEqualTo("gpt-4o");
    }

    @Test
    void selectModelRejectsABlankModel(@TempDir Path dir) {
        LlmSettingsService service = new LlmSettingsService(props(dir));

        assertThatThrownBy(() -> service.selectModel("  "))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("No model selected");
    }

    @Test
    void aLegacyFileWithoutAModelListFallsBackToTheActiveModel(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("ai-settings.json"), """
            { "provider": "openai", "baseUrl": "http://x/v1", "apiKey": "k", "model": "gpt-4o" }
            """);

        LlmSettingsService service = new LlmSettingsService(props(dir));

        assertThat(service.availableModels()).containsExactly("gpt-4o");
    }

    // ------------------------------------------------------ per-model settings

    @Test
    void aModelOverrideResolvesBeforeTheConnectionDefaultBeforeTheGlobalValue(@TempDir Path dir) {
        LlmSettingsService service = new LlmSettingsService(props(dir));
        service.updateSettings(request("openai", "http://x/v1", "k", "gpt-4o", 0.9));
        service.addConnection(new ConnectionRequest(null, "Second", "ollama", "http://x/v1",
            null, "llama3.2", List.of("llama3.2", "qwen3"), 0.5,
            null,
            Map.of("qwen3", new ModelSettings(0.2, null, null, null, null, null, null, Map.of()))));
        service.activateConnection("second");

        // The connection default applies to a model without its own layer.
        assertThat(service.current().effectiveTemperature()).isEqualTo(0.5);
        // The model layer wins over the connection default.
        service.selectModel("qwen3");
        assertThat(service.current().effectiveTemperature()).isEqualTo(0.2);
        // The global value is still untouched by the connection's temperature.
        assertThat(service.current().temperature()).isEqualTo(0.9);
    }

    @Test
    void theConnectionTemperatureDoesNotChangeTheGlobalValue(@TempDir Path dir) {
        LlmSettingsService service = new LlmSettingsService(props(dir));
        service.updateSettings(request("openai", "http://x/v1", "k", "gpt-4o", 0.9));

        service.addConnection(new ConnectionRequest(null, "Second", "ollama", "http://x/v1",
            null, "llama3.2", List.of("llama3.2"), 0.3));

        assertThat(service.current().temperature()).isEqualTo(0.9);
        assertThat(service.connection("second").defaults().temperature()).isEqualTo(0.3);
        assertThat(service.connection("default").defaults().temperature()).isNull();
    }

    @Test
    void sendTemperatureFalseRoundTripsThroughTheFile(@TempDir Path dir) throws Exception {
        LlmSettingsService service = new LlmSettingsService(props(dir));
        service.addConnection(new ConnectionRequest(null, "Second", "ollama", "http://x/v1",
            null, "llama3.2", List.of("llama3.2", "qwen3"), null, null,
            Map.of("qwen3", new ModelSettings(null, false, null, null, null, null, null, Map.of()))));

        JsonNode persisted = new ObjectMapper()
            .readTree(Files.readString(dir.resolve("ai-settings.json")));
        JsonNode layer = persisted.path("connections").get(1).path("modelSettings").path("qwen3");
        assertThat(layer.path("sendTemperature").asBoolean(true)).isFalse();

        LlmSettingsService reloaded = new LlmSettingsService(props(dir));
        reloaded.activateConnection("second");
        reloaded.selectModel("qwen3");
        assertThat(reloaded.current().sendsTemperature()).isFalse();
        reloaded.selectModel("llama3.2");
        assertThat(reloaded.current().sendsTemperature()).isTrue();
    }

    @Test
    void perModelToolSwitchesAndRoundsArePersisted(@TempDir Path dir) throws Exception {
        LlmSettingsService service = new LlmSettingsService(props(dir));
        service.addConnection(new ConnectionRequest(null, "Second", "ollama", "http://x/v1",
            null, "llama3.2", List.of("llama3.2"), null, null,
            Map.of("llama3.2", new ModelSettings(null, null, 5, "yes", "no", 4096, 128000,
                Map.of("runShellCommand", false)))));

        LlmSettingsService reloaded = new LlmSettingsService(props(dir));
        reloaded.activateConnection("second");

        ModelSettings layer = reloaded.current().modelSettings();
        assertThat(layer.maxToolRounds()).isEqualTo(5);
        assertThat(layer.imageInput()).isEqualTo("yes");
        assertThat(layer.imageOutput()).isEqualTo("no");
        assertThat(layer.maxOutputTokens()).isEqualTo(4096);
        assertThat(layer.maxContextWindow()).isEqualTo(128000);
        assertThat(layer.toolEnabled("runShellCommand")).isFalse();
        assertThat(layer.toolEnabled("webSearch")).isNull();
        assertThat(reloaded.current().maxToolRounds(12)).isEqualTo(5);
    }

    @Test
    void aModelWithoutRoundsFallsBackToTheGlobalValue(@TempDir Path dir) {
        LlmSettingsService service = new LlmSettingsService(props(dir));

        assertThat(service.current().maxToolRounds(12)).isEqualTo(12);
    }

    @Test
    void validateConnectionRejectsAnOutOfRangeModelTemperature(@TempDir Path dir) {
        LlmSettingsService service = new LlmSettingsService(props(dir));

        assertThatThrownBy(() -> service.addConnection(new ConnectionRequest(null, "Second",
            "ollama", "http://x/v1", null, "llama3.2", List.of("llama3.2"), null, null,
            Map.of("llama3.2", new ModelSettings(5.0, null, null, null, null, null, null, Map.of())))))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Temperature must be between 0 and 2");
    }

    @Test
    void theActiveConnectionAndModelAreRememberedPerMachine(@TempDir Path dir) throws Exception {
        LlmSettingsService service = new LlmSettingsService(props(dir));
        service.addConnection(new ConnectionRequest(null, "Second", "ollama", "http://x/v1",
            null, "llama3.2", List.of("llama3.2", "qwen3")));
        service.selectConnectionModel("second", "qwen3");

        // The host file records the choice; the shared file keeps its own default.
        JsonNode host = new ObjectMapper().readTree(
            Files.readString(dir.resolve("host-settings.testhost.json")));
        assertThat(host.path("activeConnection").asText()).isEqualTo("second");
        assertThat(host.path("model").asText()).isEqualTo("qwen3");
        JsonNode shared = new ObjectMapper()
            .readTree(Files.readString(dir.resolve("ai-settings.json")));
        assertThat(shared.path("activeConnection").asText()).isEqualTo("default");

        // Another host reading the same shared file starts from the shared default.
        AppProperties other = props(dir);
        other.setHostId("otherhost");
        LlmSettingsService otherService = new LlmSettingsService(other);
        assertThat(otherService.currentConnection()).isEqualTo("default");
    }
}
