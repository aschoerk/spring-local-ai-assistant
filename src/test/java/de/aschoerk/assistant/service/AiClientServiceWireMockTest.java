package de.aschoerk.assistant.service;

import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.junit5.WireMockRuntimeInfo;
import com.github.tomakehurst.wiremock.junit5.WireMockTest;
import de.aschoerk.assistant.config.AppProperties;
import de.aschoerk.assistant.history.ChatHistoryService;
import de.aschoerk.assistant.tools.FileTools;
import de.aschoerk.assistant.tools.ShellTools;
import de.aschoerk.assistant.tools.SystemTools;
import de.aschoerk.assistant.tools.WebSearchTools;
import de.aschoerk.assistant.web.SettingsRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.stubFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.verify;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link AiClientService} against WireMock standing in for an
 * OpenAI-compatible provider ({@code /v1/models} and {@code /v1/chat/completions}).
 */
@WireMockTest
class AiClientServiceWireMockTest {

    private static final String CHAT_COMPLETION = """
        {
          "id": "chatcmpl-wiremock",
          "object": "chat.completion",
          "created": 1733260800,
          "model": "mock-model",
          "choices": [
            { "index": 0,
              "message": { "role": "assistant", "content": "OK" },
              "finish_reason": "stop" }
          ],
          "usage": { "prompt_tokens": 1, "completion_tokens": 1, "total_tokens": 2 }
        }
        """;

    /** One complete round: answer "OK", usage 1/1. Used by the blocking {@code chat()} tests. */
    private static final String STREAM_COMPLETE = """
        data: {"choices":[{"index":0,"delta":{"role":"assistant","content":"OK"}}]}

        data: {"choices":[{"index":0,"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":1,"completion_tokens":1}}

        data: [DONE]

        """;

    private static final String STREAM_THINKING_AND_ANSWER = """
        data: {"choices":[{"index":0,"delta":{"role":"assistant","reasoning_content":"thinking "}}]}

        data: {"choices":[{"index":0,"delta":{"content":"Hel"}}]}

        data: {"choices":[{"index":0,"delta":{"content":"lo"}}]}

        data: {"choices":[{"index":0,"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":3,"completion_tokens":2}}

        data: [DONE]

        """;

    private static AiClientService service(WireMockRuntimeInfo wm, Path tempDir) {
        AppProperties props = new AppProperties();
        // Keep the settings file inside the test temp dir so nothing leaks into the repo.
        props.getAi().setSettingsFile(tempDir.resolve("ai-settings.json").toString());
        props.getAi().setTestTimeoutSeconds(5);
        props.getAi().setBaseUrl(wm.getHttpBaseUrl() + "/v1");
        props.getAi().setApiKey("dummy-key");
        props.getAi().setModel("mock-model");

        return new AiClientService(
            props,
            new WebSearchTools(props),
            new SystemTools(),
            new FileTools(props),
            new ShellTools(props));
    }

    private static SettingsRequest request(WireMockRuntimeInfo wm, String model) {
        return new SettingsRequest("custom", wm.getHttpBaseUrl() + "/v1", "dummy-key", model, 0.0);
    }

    /** WireMock response that looks like an OpenAI-compatible SSE stream. */
    private static ResponseDefinitionBuilder sse(String body) {
        return aResponse().withHeader("Content-Type", "text/event-stream").withBody(body);
    }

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

        AiClientService service = service(wm, tempDir);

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

        Map<String, Object> result = service(wm, tempDir).testProvider(request(wm, "mock-model"));

        assertThat(result.get("ok")).isEqualTo(true);
        assertThat(result.get("modelCount")).isEqualTo(1);
    }

    @Test
    void testProviderExplainsRejectedApiKey(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        stubFor(get(urlPathEqualTo("/v1/models")).willReturn(aResponse()
            .withStatus(401)
            .withHeader("Content-Type", "application/json")
            .withBody("{\"error\":{\"message\":\"invalid api key\"}}")));

        Map<String, Object> result = service(wm, tempDir).testProvider(request(wm, "mock-model"));

        assertThat(result.get("ok")).isEqualTo(false);
        assertThat(String.valueOf(result.get("error"))).contains("API key rejected");
    }

    @Test
    void testModelReturnsReply(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(okJson(CHAT_COMPLETION)));

        Map<String, Object> result = service(wm, tempDir).testModel(request(wm, "mock-model"));

        assertThat(result.get("ok")).as("response: %s", result).isEqualTo(true);
        assertThat(result.get("reply")).isEqualTo("OK");

        verify(postRequestedFor(urlPathEqualTo("/v1/chat/completions")));
    }

    @Test
    void chatUsesTheCurrentlyAppliedProvider(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(sse(STREAM_COMPLETE)));

        AiClientService service = service(wm, tempDir);
        service.updateSettings(request(wm, "mock-model"));

        assertThat(service.chat("hello").content()).isEqualTo("OK");
    }

    @Test
    void chatReportsTokenUsageAndEstimatedCost(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        stubFor(get(urlPathEqualTo("/v1/models")).willReturn(okJson("""
            {
              "object": "list",
              "data": [
                { "id": "mock-model", "object": "model",
                  "pricing": { "prompt": "0.000001", "completion": "0.000002" } }
              ]
            }
            """)));
        stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(sse(STREAM_COMPLETE)));

        AiClientService service = service(wm, tempDir);
        service.updateSettings(request(wm, "mock-model"));

        ChatAnswer answer = service.chat("hello");

        assertThat(answer.content()).isEqualTo("OK");
        assertThat(answer.model()).isEqualTo("mock-model");
        // The stub reports 1 prompt + 1 completion token.
        assertThat(answer.promptTokens()).isEqualTo(1);
        assertThat(answer.completionTokens()).isEqualTo(1);
        // 1 * 0.000001 + 1 * 0.000002
        assertThat(answer.costUsd()).isEqualByComparingTo("0.00000300");
        assertThat(answer.costSource()).isEqualTo(ChatAnswer.COST_ESTIMATED);
    }

    @Test
    void chatWithoutPublishedPricingReportsNoCost(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        stubFor(get(urlPathEqualTo("/v1/models")).willReturn(okJson("""
            { "object": "list", "data": [ { "id": "mock-model" } ] }
            """)));
        stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(sse(STREAM_COMPLETE)));

        AiClientService service = service(wm, tempDir);
        service.updateSettings(request(wm, "mock-model"));

        ChatAnswer answer = service.chat("hello");

        assertThat(answer.promptTokens()).isEqualTo(1);
        assertThat(answer.costUsd()).isNull();
    }

    @Test
    void chatSendsThePreviousTurnsOfTheConversation(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(sse(STREAM_COMPLETE)));

        AiClientService service = service(wm, tempDir);
        service.updateSettings(request(wm, "mock-model"));

        List<ChatHistoryService.ChatTurn> history = List.of(
            new ChatHistoryService.ChatTurn(ChatHistoryService.ROLE_USER, "first question"),
            new ChatHistoryService.ChatTurn(ChatHistoryService.ROLE_ASSISTANT, "first answer"));

        assertThat(service.chat(history, "follow up").content()).isEqualTo("OK");

        verify(postRequestedFor(urlPathEqualTo("/v1/chat/completions"))
            .withRequestBody(containing("first question"))
            .withRequestBody(containing("first answer"))
            .withRequestBody(containing("follow up")));
    }

    @Test
    void streamChatForwardsThinkingAndAnswerDeltas(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
            .withHeader("Content-Type", "text/event-stream")
            .withBody(STREAM_THINKING_AND_ANSWER)));

        AiClientService service = service(wm, tempDir);
        service.updateSettings(request(wm, "mock-model"));

        List<String> thinking = new ArrayList<>();
        StringBuilder text = new StringBuilder();
        ChatAnswer answer = service.streamChat(List.of(), "hello", (type, data) -> {
            if ("thinking".equals(type)) {
                thinking.add(String.valueOf(data.get("text")));
            } else if ("delta".equals(type)) {
                text.append(data.get("text"));
            }
        });

        assertThat(thinking).containsExactly("thinking ");
        assertThat(text.toString()).isEqualTo("Hello");
        assertThat(answer.content()).isEqualTo("Hello");
        assertThat(answer.promptTokens()).isEqualTo(3);
        assertThat(answer.completionTokens()).isEqualTo(2);

        verify(postRequestedFor(urlPathEqualTo("/v1/chat/completions"))
            .withRequestBody(containing("\"stream\":true"))
            .withRequestBody(containing("include_usage")));
    }

    @Test
    void streamChatExecutesToolCallsAndContinues(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        // First round: the model asks for a tool (and may name its arguments in fragments).
        stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
            .withHeader("Content-Type", "text/event-stream")
            .withBody("""
                data: {"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"getSystemInfo","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}

                data: [DONE]

                """)));
        // Second round (the request now carries the tool result): a plain answer.
        stubFor(post(urlPathEqualTo("/v1/chat/completions"))
            .withRequestBody(containing("\"role\":\"tool\""))
            .willReturn(aResponse()
                .withHeader("Content-Type", "text/event-stream")
                .withBody("""
                    data: {"choices":[{"index":0,"delta":{"content":"system ok"}}]}

                    data: {"choices":[{"index":0,"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":7,"completion_tokens":2}}

                    data: [DONE]

                    """)));

        AiClientService service = service(wm, tempDir);
        service.updateSettings(request(wm, "mock-model"));

        List<String> toolCalls = new ArrayList<>();
        List<String> toolResults = new ArrayList<>();
        ChatAnswer answer = service.streamChat(List.of(), "which system is this?", (type, data) -> {
            if ("tool-call".equals(type)) {
                toolCalls.add(String.valueOf(data.get("name")));
            } else if ("tool-result".equals(type)) {
                toolResults.add(data.get("name") + ":" + data.get("ok"));
            }
        });

        assertThat(toolCalls).containsExactly("getSystemInfo");
        assertThat(toolResults).containsExactly("getSystemInfo:true");
        assertThat(answer.content()).isEqualTo("system ok");
        // Token usage of both rounds is summed.
        assertThat(answer.promptTokens()).isEqualTo(7);
        assertThat(answer.completionTokens()).isEqualTo(2);
    }

    @Test
    void chatBillsPromptCacheHitsAtTheDiscountedPrice(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        stubFor(get(urlPathEqualTo("/v1/models")).willReturn(okJson("""
            { "object": "list", "data": [ { "id": "mock-model", "object": "model",
              "pricing": { "prompt": "0.000003", "completion": "0.000015",
                           "input_cache_read": "0.0000003" } } ] }
            """)));
        stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(sse("""
            data: {"choices":[{"index":0,"delta":{"content":"cached answer"}}]}

            data: {"choices":[{"index":0,"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":1200,"completion_tokens":40,"prompt_tokens_details":{"cached_tokens":1024}}}

            data: [DONE]

            """)));

        AiClientService service = service(wm, tempDir);
        service.updateSettings(request(wm, "mock-model"));

        ChatAnswer answer = service.chat("hello");

        assertThat(answer.promptTokens()).isEqualTo(1200);
        assertThat(answer.cacheReadTokens()).isEqualTo(1024);
        assertThat(answer.costSource()).isEqualTo(ChatAnswer.COST_ESTIMATED);
        // 176 uncached * 0.000003 + 1024 cached * 0.0000003 + 40 * 0.000015
        assertThat(answer.costUsd()).isEqualByComparingTo("0.00143520");
        // Without the cache discount the same call would look 2x as expensive.
        assertThat(answer.costUsd()).isLessThan(new java.math.BigDecimal("0.0030"));
    }

    @Test
    void chatUnderstandsDeepSeekCacheCounters(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(sse("""
            data: {"choices":[{"index":0,"delta":{"content":"ok"}}]}

            data: {"choices":[{"index":0,"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":1000,"completion_tokens":10,"prompt_cache_hit_tokens":900,"prompt_cache_miss_tokens":100}}

            data: [DONE]

            """)));

        AiClientService service = service(wm, tempDir);
        service.updateSettings(request(wm, "mock-model"));

        ChatAnswer answer = service.chat("hello");

        assertThat(answer.promptTokens()).isEqualTo(1000);
        assertThat(answer.cacheReadTokens()).isEqualTo(900);
    }

    @Test
    void chatPrefersTheChargeReportedByTheProvider(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(sse("""
            data: {"choices":[{"index":0,"delta":{"content":"ok"}}]}

            data: {"choices":[{"index":0,"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":10,"completion_tokens":2,"cost":0.00042}}

            data: [DONE]

            """)));

        AiClientService service = service(wm, tempDir);
        service.updateSettings(request(wm, "mock-model"));

        ChatAnswer answer = service.chat("hello");

        // No price list is stubbed: only the provider-reported charge can be used.
        assertThat(answer.costSource()).isEqualTo(ChatAnswer.COST_PROVIDER);
        assertThat(answer.costUsd()).isEqualByComparingTo("0.00042");
    }
}
