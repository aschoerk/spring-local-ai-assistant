package de.aschoerk.assistant.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.aschoerk.assistant.config.AiProvider;
import de.aschoerk.assistant.config.AiSettings;
import de.aschoerk.assistant.config.AppProperties;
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

    // ------------------------------------------------------------- foreign base URL

    @Test
    void foreignBaseUrlProblemIsNullWhenTheKeyIsReentered(@TempDir Path dir) {
        AppProperties props = props(dir);
        props.getAi().setApiKey("stored-key");
        LlmSettingsService service = new LlmSettingsService(props);

        assertThat(service.foreignBaseUrlProblem(
            request(null, "http://other/v1", "new-key", null, null))).isNull();
    }

    @Test
    void foreignBaseUrlProblemIsNullWhenTheBaseUrlIsUnchanged(@TempDir Path dir) {
        AppProperties props = props(dir);
        props.getAi().setApiKey("stored-key");
        LlmSettingsService service = new LlmSettingsService(props);

        assertThat(service.foreignBaseUrlProblem(
            request(null, service.current().baseUrl(), null, null, null))).isNull();
    }

    @Test
    void foreignBaseUrlProblemIsReportedWhenTheHostChangesWithoutAKey(@TempDir Path dir) {
        AppProperties props = props(dir);
        props.getAi().setApiKey("stored-key");
        LlmSettingsService service = new LlmSettingsService(props);

        assertThat(service.foreignBaseUrlProblem(
            request(null, "http://other/v1", null, null, null)))
            .contains("entering the API key");
    }

    @Test
    void foreignBaseUrlProblemIsNullWithoutAStoredKey(@TempDir Path dir) {
        LlmSettingsService service = new LlmSettingsService(props(dir));

        assertThat(service.foreignBaseUrlProblem(
            request(null, "http://other/v1", null, null, null))).isNull();
    }

    @Test
    void foreignBaseUrlProblemIsNullForANullRequest(@TempDir Path dir) {
        AppProperties props = props(dir);
        props.getAi().setApiKey("stored-key");

        assertThat(new LlmSettingsService(props).foreignBaseUrlProblem(null)).isNull();
    }

    // ------------------------------------------------------------- updateSettings

    @Test
    void updateSettingsAppliesAndPersists(@TempDir Path dir) throws Exception {
        AppProperties props = props(dir);
        LlmSettingsService service = new LlmSettingsService(props);

        Map<String, Object> view = service.updateSettings(
            request("openai", "http://x/v1", "new-key", "gpt-4o", 0.3));

        assertThat(view.get("provider")).isEqualTo("openai");
        assertThat(service.current().apiKey()).isEqualTo("new-key");
        assertThat(service.current().temperature()).isEqualTo(0.3);

        JsonNode persisted = new ObjectMapper()
            .readTree(Files.readString(dir.resolve("ai-settings.json")));
        assertThat(persisted.path("provider").asText()).isEqualTo("openai");
        assertThat(persisted.path("baseUrl").asText()).isEqualTo("http://x/v1");
        assertThat(persisted.path("apiKey").asText()).isEqualTo("new-key");
        assertThat(persisted.path("model").asText()).isEqualTo("gpt-4o");
        assertThat(persisted.path("temperature").asDouble()).isEqualTo(0.3);
    }

    @Test
    void updateSettingsRejectsAnInvalidCandidate(@TempDir Path dir) {
        LlmSettingsService service = new LlmSettingsService(props(dir));

        assertThatThrownBy(() -> service.updateSettings(
            request("openai", "http://x/v1", "", "gpt-4o", null)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("requires an API key");
    }

    @Test
    void updateSettingsRejectsAKeylessHostChange(@TempDir Path dir) {
        AppProperties props = props(dir);
        props.getAi().setApiKey("stored-key");
        LlmSettingsService service = new LlmSettingsService(props);
        String originalBaseUrl = service.current().baseUrl();

        assertThatThrownBy(() -> service.updateSettings(
            request(null, "http://other/v1", null, null, null)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("re-enter the API key");
        // The stored settings are unchanged.
        assertThat(service.current().baseUrl()).isEqualTo(originalBaseUrl);
    }

    // ------------------------------------------------------------- persistence

    @Test
    void aPersistedFileWinsOverTheProperties(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("ai-settings.json"), """
            {
              "provider": "openai",
              "baseUrl": "http://persisted/v1",
              "apiKey": "persisted-key",
              "model": "persisted-model",
              "temperature": 0.1
            }
            """);
        AppProperties props = props(dir);
        props.getAi().setProvider("ollama");

        AiSettings current = new LlmSettingsService(props).current();

        assertThat(current.provider()).isEqualTo(AiProvider.OPENAI);
        assertThat(current.baseUrl()).isEqualTo("http://persisted/v1");
        assertThat(current.apiKey()).isEqualTo("persisted-key");
        assertThat(current.model()).isEqualTo("persisted-model");
        assertThat(current.temperature()).isEqualTo(0.1);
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
}
