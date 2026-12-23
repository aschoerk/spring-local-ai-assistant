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

    /**
     * The model list carries modalities and price per model, so the picker can show what a
     * model reads, writes and costs. Image models are priced per picture, text models per
     * million tokens.
     */
    @Test
    void listModelsReportsModalitiesAndPrice(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        stubFor(get(urlPathEqualTo("/v1/models")).willReturn(okJson("""
            {
              "object": "list",
              "data": [
                { "id": "text-model",
                  "architecture": { "input_modalities": ["text", "image"],
                                    "output_modalities": ["text"] },
                  "pricing": { "prompt": "0.000003", "completion": "0.000015" } },
                { "id": "image-model",
                  "architecture": { "input_modalities": ["text"],
                                    "output_modalities": ["image"] },
                  "pricing": { "image_output": "0.01" } }
              ]
            }
            """)));

        Map<String, Object> result = harness(wm, tempDir).listModels(request(wm, "mock-model"));

        assertThat(result.get("ok")).isEqualTo(true);
        @SuppressWarnings("unchecked")
        Map<String, Map<String, Object>> details =
            (Map<String, Map<String, Object>>) result.get("details");
        assertThat(details.get("text-model").get("input")).isEqualTo(List.of("text", "image"));
        assertThat(details.get("text-model").get("output")).isEqualTo(List.of("text"));
        assertThat(details.get("text-model").get("imageInput")).isEqualTo(true);
        assertThat(details.get("text-model").get("imageOutput")).isEqualTo(false);
        assertThat(details.get("text-model").get("price")).isEqualTo("$3/M in, $15/M out");
        assertThat(details.get("image-model").get("imageOutput")).isEqualTo(true);
        assertThat(details.get("image-model").get("price")).isEqualTo("$0.01 / image");
    }

    /**
     * OpenRouter's default model list holds text-output models only, so the probe asks for
     * all output modalities and additionally reads the dedicated image-model catalog.
     */
    @Test
    void openRouterModelListIncludesImageModels(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        String baseUrl = wm.getHttpBaseUrl() + "/openrouter.ai/v1";
        stubFor(get(urlPathEqualTo("/openrouter.ai/v1/models")).willReturn(okJson("""
            { "data": [ { "id": "text-model",
              "architecture": { "input_modalities": ["text"], "output_modalities": ["text"] } } ] }
            """)));
        stubFor(get(urlPathEqualTo("/openrouter.ai/v1/images/models")).willReturn(okJson("""
            { "data": [ { "id": "meta/muse-image-2",
              "architecture": { "input_modalities": ["text", "image"],
                                "output_modalities": ["image"] } } ] }
            """)));

        Map<String, Object> result = harness(wm, tempDir).listModels(
            new SettingsRequest("custom", baseUrl, "dummy-key", "text-model", 0.0));

        assertThat(result.get("ok")).isEqualTo(true);
        assertThat(result.get("models")).isEqualTo(List.of("meta/muse-image-2", "text-model"));
        verify(getRequestedFor(urlPathEqualTo("/openrouter.ai/v1/models"))
            .withQueryParam("output_modalities", equalTo("all")));
        verify(getRequestedFor(urlPathEqualTo("/openrouter.ai/v1/images/models")));
    }

    /**
     * A missing image catalog must not hide the model list: a provider that answers the
     * second call with an error still lists its models.
     */
    @Test
    void openRouterModelListSurvivesAMissingImageCatalog(WireMockRuntimeInfo wm,
                                                          @TempDir Path tempDir) {
        String baseUrl = wm.getHttpBaseUrl() + "/openrouter.ai/v1";
        stubFor(get(urlPathEqualTo("/openrouter.ai/v1/models")).willReturn(okJson("""
            { "data": [ { "id": "text-model" } ] }
            """)));
        stubFor(get(urlPathEqualTo("/openrouter.ai/v1/images/models")).willReturn(aResponse()
            .withStatus(404)
            .withHeader("Content-Type", "application/json")
            .withBody("{\"error\":{\"message\":\"not found\"}}")));

        Map<String, Object> result = harness(wm, tempDir).listModels(
            new SettingsRequest("custom", baseUrl, "dummy-key", "text-model", 0.0));

        assertThat(result.get("ok")).isEqualTo(true);
        assertThat(result.get("models")).isEqualTo(List.of("text-model"));
    }

    /**
     * The "test model" button asks an image-generation model for a picture on the Image
     * API; the Responses prompt would be answered with HTTP 404 by OpenRouter.
     */
    @Test
    void testModelOfAnImageModelUsesTheImageApi(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        String baseUrl = wm.getHttpBaseUrl() + "/openrouter.ai/v1";
        stubFor(get(urlPathEqualTo("/openrouter.ai/v1/models")).willReturn(okJson("""
            { "data": [ { "id": "image-model",
              "architecture": { "input_modalities": ["text"], "output_modalities": ["image"] } } ] }
            """)));
        stubFor(post(urlPathEqualTo("/openrouter.ai/v1/images")).willReturn(okJson("""
            { "data": [ { "b64_json": "QUJD", "media_type": "image/png" } ] }
            """)));

        Map<String, Object> result = harness(wm, tempDir).testModel(
            new SettingsRequest("custom", baseUrl, "dummy-key", "image-model", 0.0));

        assertThat(result.get("ok")).as("response: %s", result).isEqualTo(true);
        assertThat(String.valueOf(result.get("reply"))).contains("1 image");
        verify(postRequestedFor(urlPathEqualTo("/openrouter.ai/v1/images")));
        verify(0, postRequestedFor(urlPathEqualTo("/openrouter.ai/v1/responses")));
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
