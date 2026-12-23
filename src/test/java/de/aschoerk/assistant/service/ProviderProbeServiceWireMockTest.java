package de.aschoerk.assistant.service;

import com.github.tomakehurst.wiremock.junit5.WireMockRuntimeInfo;
import com.github.tomakehurst.wiremock.junit5.WireMockTest;
import de.aschoerk.assistant.web.SettingsRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.stubFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.verify;
import static de.aschoerk.assistant.service.LlmTestSupport.RESPONSE_JSON;
import static de.aschoerk.assistant.service.LlmTestSupport.harness;
import static de.aschoerk.assistant.service.LlmTestSupport.request;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * WireMock tests for {@link ProviderProbeService}: listing models, testing the provider
 * endpoint and sending a test prompt to the model.
 */
@WireMockTest
class ProviderProbeServiceWireMockTest {

    @Test
    void listModelsReturnsSortedModelIds(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        stubFor(get(urlPathEqualTo("/v1/models")).willReturn(okJson("""
            {
              "object": "list",
              "data": [
                { "id": "zeta-model",  "object": "model" },
                { "id": "alpha-model", "object": "model" }
              ]
            }
            """)));

        LlmHarness service = harness(wm, tempDir);

        Map<String, Object> result = service.listModels(request(wm, "mock-model"));

        assertThat(result.get("ok")).isEqualTo(true);
        assertThat(result.get("modelCount")).isEqualTo(2);
        assertThat(result.get("models")).isEqualTo(List.of("alpha-model", "zeta-model"));
    }

    @Test
    void testProviderReportsSuccess(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        stubFor(get(urlPathEqualTo("/v1/models")).willReturn(okJson("""
            { "object": "list", "data": [ { "id": "mock-model" } ] }
            """)));

        Map<String, Object> result = harness(wm, tempDir).testProvider(request(wm, "mock-model"));

        assertThat(result.get("ok")).isEqualTo(true);
        assertThat(result.get("modelCount")).isEqualTo(1);
    }

    @Test
    void testProviderExplainsRejectedApiKey(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        stubFor(get(urlPathEqualTo("/v1/models")).willReturn(aResponse()
            .withStatus(401)
            .withHeader("Content-Type", "application/json")
            .withBody("{\"error\":{\"message\":\"invalid api key\"}}")));

        Map<String, Object> result = harness(wm, tempDir).testProvider(request(wm, "mock-model"));

        assertThat(result.get("ok")).isEqualTo(false);
        assertThat(String.valueOf(result.get("error"))).contains("API key rejected");
    }

    @Test
    void testModelReturnsReply(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        stubFor(post(urlPathEqualTo("/v1/responses")).willReturn(okJson(RESPONSE_JSON)));

        Map<String, Object> result = harness(wm, tempDir).testModel(request(wm, "mock-model"));

        assertThat(result.get("ok")).as("response: %s", result).isEqualTo(true);
        assertThat(result.get("reply")).isEqualTo("OK");

        verify(postRequestedFor(urlPathEqualTo("/v1/responses")));
    }

    /**
     * The server stores no key, so the probe sends the key that came with the request —
     * not the {@code app.ai.api-key} fallback — to the host that request names.
     */
    @Test
    void testProviderSendsTheKeyFromTheRequestToTheRequestedHost(WireMockRuntimeInfo wm,
                                                                 @TempDir Path tempDir) {
        stubFor(get(urlPathEqualTo("/v1/models")).willReturn(okJson("""
            { "object": "list", "data": [ { "id": "mock-model" } ] }
            """)));

        Map<String, Object> result = harness(wm, tempDir).testProvider(
            new SettingsRequest("custom", wm.getHttpBaseUrl() + "/v1", "other-key", "mock-model", 0.0));

        assertThat(result.get("ok")).isEqualTo(true);
        verify(getRequestedFor(urlPathEqualTo("/v1/models"))
            .withHeader("Authorization", equalTo("Bearer other-key")));
    }

    @Test
    void testProviderAcceptsForeignBaseUrlWithItsOwnKey(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        stubFor(get(urlPathEqualTo("/v1/models")).willReturn(okJson("""
            { "object": "list", "data": [ { "id": "mock-model" } ] }
            """)));

        Map<String, Object> result = harness(wm, tempDir).testProvider(
            new SettingsRequest("custom", wm.getHttpBaseUrl() + "/v1", "other-key", "mock-model", 0.0));

        assertThat(result.get("ok")).isEqualTo(true);
    }
}
