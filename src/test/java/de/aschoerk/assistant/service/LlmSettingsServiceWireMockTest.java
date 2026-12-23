package de.aschoerk.assistant.service;

import com.github.tomakehurst.wiremock.junit5.WireMockRuntimeInfo;
import com.github.tomakehurst.wiremock.junit5.WireMockTest;
import de.aschoerk.assistant.config.ModelSettings;
import de.aschoerk.assistant.web.ConnectionRequest;
import de.aschoerk.assistant.web.SettingsRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.notMatching;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.stubFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.verify;
import static de.aschoerk.assistant.service.LlmTestSupport.harness;
import static de.aschoerk.assistant.service.LlmTestSupport.request;
import static de.aschoerk.assistant.service.LlmTestSupport.sse;
import static de.aschoerk.assistant.service.LlmTestSupport.STREAM_COMPLETE;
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

    // ------------------------------------------------------ per-model settings

    @Test
    void thePostedBodyCarriesTheTemperatureOfTheModelOverride(WireMockRuntimeInfo wm,
                                                              @TempDir Path tempDir) {
        stubFor(post(urlPathEqualTo("/v1/responses")).willReturn(sse(STREAM_COMPLETE)));
        LlmHarness service = harness(wm, tempDir);
        // Installation-wide 0.9, connection default 0.5, this model 0.2.
        service.updateSettings(new SettingsRequest("custom", wm.getHttpBaseUrl() + "/v1",
            "dummy-key", "mock-model", 0.9));
        service.settings().addConnection(new ConnectionRequest(null, "Second", "custom",
            wm.getHttpBaseUrl() + "/v1", null, "mock-model", List.of("mock-model"), 0.5,
            null, Map.of("mock-model",
                new ModelSettings(0.2, null, null, null, null, null, null, Map.of()))));
        service.settings().activateConnection("second");

        assertThat(service.chat("hello").content()).isEqualTo("OK");

        verify(postRequestedFor(urlPathEqualTo("/v1/responses"))
            .withRequestBody(matchingJsonPath("$.temperature", equalTo("0.2"))));
    }

    @Test
    void sendTemperatureFalseLeavesTheKeyOutOfTheBody(WireMockRuntimeInfo wm,
                                                      @TempDir Path tempDir) {
        stubFor(post(urlPathEqualTo("/v1/responses")).willReturn(sse(STREAM_COMPLETE)));
        LlmHarness service = harness(wm, tempDir);
        service.updateSettings(new SettingsRequest("custom", wm.getHttpBaseUrl() + "/v1",
            "dummy-key", "mock-model", 0.9));
        service.settings().addConnection(new ConnectionRequest(null, "Second", "custom",
            wm.getHttpBaseUrl() + "/v1", null, "mock-model", List.of("mock-model"), null,
            null, Map.of("mock-model",
                new ModelSettings(null, false, null, null, null, null, null, Map.of()))));
        service.settings().activateConnection("second");

        assertThat(service.chat("hello").content()).isEqualTo("OK");

        verify(postRequestedFor(urlPathEqualTo("/v1/responses"))
            .withRequestBody(notMatching(".*\"temperature\".*")));
    }

    /** Without an override the connection default is sent, not the installation-wide value. */
    @Test
    void theConnectionDefaultIsSentWhenTheModelHasNoOverride(WireMockRuntimeInfo wm,
                                                             @TempDir Path tempDir) {
        stubFor(post(urlPathEqualTo("/v1/responses")).willReturn(sse(STREAM_COMPLETE)));
        LlmHarness service = harness(wm, tempDir);
        service.updateSettings(new SettingsRequest("custom", wm.getHttpBaseUrl() + "/v1",
            "dummy-key", "mock-model", 0.9));
        service.settings().addConnection(new ConnectionRequest(null, "Second", "custom",
            wm.getHttpBaseUrl() + "/v1", null, "mock-model", List.of("mock-model"), 0.5));
        service.settings().activateConnection("second");

        assertThat(service.chat("hello").content()).isEqualTo("OK");

        verify(postRequestedFor(urlPathEqualTo("/v1/responses"))
            .withRequestBody(matchingJsonPath("$.temperature", equalTo("0.5"))));
    }
}
