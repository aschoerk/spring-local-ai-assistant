package de.aschoerk.assistant.service;

import com.github.tomakehurst.wiremock.junit5.WireMockRuntimeInfo;
import com.github.tomakehurst.wiremock.junit5.WireMockTest;
import de.aschoerk.assistant.web.SettingsRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static de.aschoerk.assistant.service.LlmTestSupport.harness;
import static de.aschoerk.assistant.service.LlmTestSupport.request;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * WireMock tests for {@link LlmSettingsService}: applying settings and the rule that a
 * stored API key is never carried over to a different host.
 */
@WireMockTest
class LlmSettingsServiceWireMockTest {

    @Test
    void updateSettingsRequiresTheKeyAgainWhenTheBaseUrlChanges(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        LlmHarness service = harness(wm, tempDir);

        assertThatThrownBy(() -> service.updateSettings(
            new SettingsRequest("custom", "http://other.example/v1", null, "mock-model", 0.0)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("re-enter the API key");

        assertThat(service.current().baseUrl()).isEqualTo(wm.getHttpBaseUrl() + "/v1");
    }

    @Test
    void updateSettingsAcceptsABaseUrlChangeWithANewKey(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        LlmHarness service = harness(wm, tempDir);

        service.updateSettings(
            new SettingsRequest("custom", "http://other.example/v1", "new-key", "mock-model", 0.0));

        assertThat(service.current().baseUrl()).isEqualTo("http://other.example/v1");
        assertThat(service.current().apiKey()).isEqualTo("new-key");
    }

    @Test
    void updateSettingsAppliesTheRequestedModel(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        LlmHarness service = harness(wm, tempDir);

        service.updateSettings(request(wm, "another-model"));

        assertThat(service.current().model()).isEqualTo("another-model");
    }
}
