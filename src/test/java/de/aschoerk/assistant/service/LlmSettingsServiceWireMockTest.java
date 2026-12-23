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

/**
 * WireMock tests for {@link LlmSettingsService}: applying settings and the rule that the
 * server stores no API key, so a key sent with a request is used for that request only.
 */
@WireMockTest
class LlmSettingsServiceWireMockTest {

    /**
     * The key used to live in the settings file and was therefore refused for a new host.
     * Now the browser sends the key with every request, so changing the base URL needs no
     * key at all — the fallback from {@code app.ai.api-key} keeps the candidate valid.
     */
    @Test
    void updateSettingsAcceptsABaseUrlChangeWithoutAKey(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        LlmHarness service = harness(wm, tempDir);

        service.updateSettings(
            new SettingsRequest("custom", "http://other.example/v1", null, "mock-model", 0.0));

        assertThat(service.current().baseUrl()).isEqualTo("http://other.example/v1");
    }

    /** A key sent with the update is used to validate it and is not kept. */
    @Test
    void updateSettingsDoesNotKeepTheKeyItWasGiven(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        LlmHarness service = harness(wm, tempDir);

        service.updateSettings(
            new SettingsRequest("custom", "http://other.example/v1", "new-key", "mock-model", 0.0));

        // The fallback from the properties, not the key from the request.
        assertThat(service.current().apiKey()).isEqualTo("dummy-key");
    }

    @Test
    void updateSettingsAppliesTheRequestedModel(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        LlmHarness service = harness(wm, tempDir);

        service.updateSettings(request(wm, "another-model"));

        assertThat(service.current().model()).isEqualTo("another-model");
    }
}
