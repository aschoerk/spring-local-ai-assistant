package de.aschoerk.assistant.service;

import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.junit5.WireMockRuntimeInfo;
import com.github.tomakehurst.wiremock.junit5.WireMockTest;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
import de.aschoerk.assistant.config.AppProperties;
import de.aschoerk.assistant.history.ChatHistoryService;
import de.aschoerk.assistant.tools.FileTools;
import de.aschoerk.assistant.tools.ShellTools;
import de.aschoerk.assistant.tools.SystemTools;
import de.aschoerk.assistant.tools.WebFetchTools;
import de.aschoerk.assistant.tools.WebSearchTools;
import de.aschoerk.assistant.web.SettingsRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.notMatching;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.stubFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.verify;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for {@link AiClientService} against WireMock standing in for an
 * OpenAI-compatible provider ({@code /v1/models} and {@code /v1/responses}).
 */
@WireMockTest
class AiClientServiceWireMockTest {

    private static final String RESPONSE_JSON = """
        {
          "id": "resp-wiremock",
          "object": "response",
          "created_at": 1733260800,
          "status": "completed",
          "model": "mock-model",
          "output": [
            { "type": "message", "id": "msg-wiremock", "role": "assistant", "status": "completed",
              "content": [ { "type": "output_text", "text": "OK", "annotations": [] } ] }
          ],
          "usage": { "input_tokens": 1, "output_tokens": 1, "total_tokens": 2,
                     "input_tokens_details": { "cached_tokens": 0 },
                     "output_tokens_details": { "reasoning_tokens": 0 } }
        }
        """;

    /** One complete round: answer "OK", usage 1/1. Used by the blocking {@code chat()} tests. */
    private static final String STREAM_COMPLETE = """
        data: {"type":"response.output_text.delta","output_index":0,"delta":"OK"}

        data: {"type":"response.completed","response":{"id":"resp-1","status":"completed","usage":{"input_tokens":1,"output_tokens":1,"total_tokens":2}}}

        """;

    private static final String STREAM_THINKING_AND_ANSWER = """
        data: {"type":"response.reasoning_summary_text.delta","output_index":0,"delta":"thinking "}

        data: {"type":"response.output_text.delta","output_index":1,"delta":"Hel"}

        data: {"type":"response.output_text.delta","output_index":1,"delta":"lo"}

        data: {"type":"response.completed","response":{"id":"resp-2","status":"completed","usage":{"input_tokens":3,"output_tokens":2,"total_tokens":5}}}

        """;

    private static AiClientService service(WireMockRuntimeInfo wm, Path tempDir) {
        AppProperties props = new AppProperties();
        // Keep the settings file inside the test temp dir so nothing leaks into the repo.
        props.getAi().setSettingsFile(tempDir.resolve("ai-settings.json").toString());
        props.getAi().setTestTimeoutSeconds(5);
        props.getAi().setBaseUrl(wm.getHttpBaseUrl() + "/v1");
        props.getAi().setApiKey("dummy-key");
        props.getAi().setModel("mock-model");
        // The real tools run in these tests: keep file/shell access inside the temp dir
        // and point web search at WireMock instead of a local SearXNG.
        props.setAllowedBasePath(tempDir.toString());
        props.getSearch().setBaseUrl(wm.getHttpBaseUrl());

        return new AiClientService(
            props,
            new WebSearchTools(props),
            new WebFetchTools(props),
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
        stubFor(post(urlPathEqualTo("/v1/responses")).willReturn(okJson(RESPONSE_JSON)));

        Map<String, Object> result = service(wm, tempDir).testModel(request(wm, "mock-model"));

        assertThat(result.get("ok")).as("response: %s", result).isEqualTo(true);
        assertThat(result.get("reply")).isEqualTo("OK");

        verify(postRequestedFor(urlPathEqualTo("/v1/responses")));
    }

    /** The stored key must never be sent to a host the user did not configure. */
    @Test
    void testProviderRefusesForeignBaseUrlWithoutItsOwnKey(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        AiClientService service = service(wm, tempDir);

        Map<String, Object> result = service.testProvider(
            new SettingsRequest("custom", "http://evil.example/v1", null, "mock-model", 0.0));

        assertThat(result.get("ok")).isEqualTo(false);
        assertThat(String.valueOf(result.get("error"))).contains("requires entering the API key");
        verify(0, getRequestedFor(urlPathEqualTo("/v1/models")));
    }

    @Test
    void testProviderAcceptsForeignBaseUrlWithItsOwnKey(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        stubFor(get(urlPathEqualTo("/v1/models")).willReturn(okJson("""
            { "object": "list", "data": [ { "id": "mock-model" } ] }
            """)));

        Map<String, Object> result = service(wm, tempDir).testProvider(
            new SettingsRequest("custom", wm.getHttpBaseUrl() + "/v1", "other-key", "mock-model", 0.0));

        assertThat(result.get("ok")).isEqualTo(true);
    }

    @Test
    void updateSettingsRequiresTheKeyAgainWhenTheBaseUrlChanges(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        AiClientService service = service(wm, tempDir);

        assertThatThrownBy(() -> service.updateSettings(
            new SettingsRequest("custom", "http://other.example/v1", null, "mock-model", 0.0)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("re-enter the API key");

        assertThat(service.current().baseUrl()).isEqualTo(wm.getHttpBaseUrl() + "/v1");
    }

    @Test
    void updateSettingsAcceptsABaseUrlChangeWithANewKey(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        AiClientService service = service(wm, tempDir);

        service.updateSettings(
            new SettingsRequest("custom", "http://other.example/v1", "new-key", "mock-model", 0.0));

        assertThat(service.current().baseUrl()).isEqualTo("http://other.example/v1");
        assertThat(service.current().apiKey()).isEqualTo("new-key");
    }

    @Test
    void chatUsesTheCurrentlyAppliedProvider(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        stubFor(post(urlPathEqualTo("/v1/responses")).willReturn(sse(STREAM_COMPLETE)));

        AiClientService service = service(wm, tempDir);
        service.updateSettings(request(wm, "mock-model"));

        assertThat(service.chat("hello").content()).isEqualTo("OK");
    }

    /**
     * OpenRouter only lists an app under its name when the request carries
     * {@code HTTP-Referer} plus a title. The host is faked by adding an
     * {@code openrouter.ai} path segment, which is all the check looks at.
     */
    @Test
    void openRouterRequestsAreAttributedToTheApp(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        String baseUrl = wm.getHttpBaseUrl() + "/openrouter.ai/v1";
        stubFor(post(urlPathEqualTo("/openrouter.ai/v1/responses")).willReturn(sse(STREAM_COMPLETE)));

        AiClientService service = service(wm, tempDir);
        service.updateSettings(new SettingsRequest("custom", baseUrl, "dummy-key", "mock-model", 0.0));

        assertThat(service.chat("hello").content()).isEqualTo("OK");

        verify(postRequestedFor(urlPathEqualTo("/openrouter.ai/v1/responses"))
            .withHeader("HTTP-Referer", equalTo("http://localhost:4300"))
            .withHeader("X-OpenRouter-Title", equalTo("localassi"))
            .withHeader("X-Title", equalTo("localassi")));
    }

    /** Other providers reject unknown headers, so attribution must stay OpenRouter-only. */
    @Test
    void otherProvidersGetNoAttributionHeaders(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        stubFor(post(urlPathEqualTo("/v1/responses")).willReturn(sse(STREAM_COMPLETE)));

        AiClientService service = service(wm, tempDir);
        service.updateSettings(request(wm, "mock-model"));

        assertThat(service.chat("hello").content()).isEqualTo("OK");

        verify(postRequestedFor(urlPathEqualTo("/v1/responses"))
            .withoutHeader("HTTP-Referer")
            .withoutHeader("X-OpenRouter-Title"));
    }

    /**
     * A disabled tool must not be advertised: it is left out of {@code tools[]} and out of
     * the system prompt, so the model cannot try to use it.
     */
    @Test
    void disabledToolsAreNotOfferedToTheModel(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        stubFor(post(urlPathEqualTo("/v1/responses")).willReturn(sse(STREAM_COMPLETE)));

        AppProperties props = new AppProperties();
        props.getAi().setSettingsFile(tempDir.resolve("ai-settings.json").toString());
        props.getAi().setTestTimeoutSeconds(5);
        props.getAi().setBaseUrl(wm.getHttpBaseUrl() + "/v1");
        props.getAi().setApiKey("dummy-key");
        props.getAi().setModel("mock-model");
        props.setAllowedBasePath(tempDir.toString());
        // Shell off, web search off (empty SearXNG URL).
        props.setShellEnabled(false);
        props.getSearch().setBaseUrl("");

        AiClientService service = new AiClientService(props, new WebSearchTools(props),
            new WebFetchTools(props), new SystemTools(), new FileTools(props), new ShellTools(props));
        service.updateSettings(request(wm, "mock-model"));

        assertThat(service.chat("hello").content()).isEqualTo("OK");

        verify(postRequestedFor(urlPathEqualTo("/v1/responses"))
            .withRequestBody(containing("\"name\":\"listFiles\""))
            .withRequestBody(notMatching(".*\"name\":\"runShellCommand\".*"))
            .withRequestBody(notMatching(".*\"name\":\"webSearch\".*"))
            .withRequestBody(notMatching(".*shell tool.*"))
            .withRequestBody(notMatching(".*search the web.*")));
    }

    /** With the shell enabled the tool is offered again — the filter is not a one-way switch. */
    @Test
    void enabledShellToolIsOfferedToTheModel(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        stubFor(post(urlPathEqualTo("/v1/responses")).willReturn(sse(STREAM_COMPLETE)));

        AiClientService service = service(wm, tempDir);
        service.updateSettings(request(wm, "mock-model"));

        assertThat(service.chat("hello").content()).isEqualTo("OK");

        verify(postRequestedFor(urlPathEqualTo("/v1/responses"))
            .withRequestBody(containing("\"name\":\"runShellCommand\""))
            .withRequestBody(containing("\"name\":\"webSearch\"")));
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
        stubFor(post(urlPathEqualTo("/v1/responses")).willReturn(sse(STREAM_COMPLETE)));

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
        stubFor(post(urlPathEqualTo("/v1/responses")).willReturn(sse(STREAM_COMPLETE)));

        AiClientService service = service(wm, tempDir);
        service.updateSettings(request(wm, "mock-model"));

        ChatAnswer answer = service.chat("hello");

        assertThat(answer.promptTokens()).isEqualTo(1);
        assertThat(answer.costUsd()).isNull();
    }

    @Test
    void chatSendsThePreviousTurnsOfTheConversation(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        stubFor(post(urlPathEqualTo("/v1/responses")).willReturn(sse(STREAM_COMPLETE)));

        AiClientService service = service(wm, tempDir);
        service.updateSettings(request(wm, "mock-model"));

        List<ChatHistoryService.ChatTurn> history = List.of(
            new ChatHistoryService.ChatTurn(ChatHistoryService.ROLE_USER, "first question"),
            new ChatHistoryService.ChatTurn(ChatHistoryService.ROLE_ASSISTANT, "first answer"));

        assertThat(service.chat(history, "follow up").content()).isEqualTo("OK");

        verify(postRequestedFor(urlPathEqualTo("/v1/responses"))
            .withRequestBody(containing("first question"))
            .withRequestBody(containing("first answer"))
            .withRequestBody(containing("follow up")));
    }

    /**
     * The persona file is appended to the system prompt but cut at
     * {@code persona-max-chars}, so a runaway file cannot blow up the prompt.
     */
    @Test
    void personaFileIsTruncatedAtTheConfiguredCap(WireMockRuntimeInfo wm, @TempDir Path tempDir)
        throws Exception {
        stubFor(post(urlPathEqualTo("/v1/responses")).willReturn(sse(STREAM_COMPLETE)));

        Path persona = tempDir.resolve("persona.md");
        Files.writeString(persona, "PERSONA-START" + "x".repeat(50) + "PERSONA-END");

        AppProperties props = new AppProperties();
        props.getAi().setSettingsFile(tempDir.resolve("ai-settings.json").toString());
        props.getAi().setTestTimeoutSeconds(5);
        props.getAi().setBaseUrl(wm.getHttpBaseUrl() + "/v1");
        props.getAi().setApiKey("dummy-key");
        props.getAi().setModel("mock-model");
        props.setAllowedBasePath(tempDir.toString());
        props.getSearch().setBaseUrl(wm.getHttpBaseUrl());
        props.setPersonaFile(persona.toString());
        props.setPersonaMaxChars(20);

        AiClientService service = new AiClientService(props, new WebSearchTools(props),
            new WebFetchTools(props), new SystemTools(), new FileTools(props), new ShellTools(props));
        service.updateSettings(request(wm, "mock-model"));

        assertThat(service.chat("hello").content()).isEqualTo("OK");

        verify(postRequestedFor(urlPathEqualTo("/v1/responses"))
            .withRequestBody(containing("PERSONA-START"))
            .withRequestBody(notMatching(".*PERSONA-END.*")));
    }

    @Test
    void streamChatForwardsThinkingAndAnswerDeltas(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        stubFor(post(urlPathEqualTo("/v1/responses")).willReturn(aResponse()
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

        verify(postRequestedFor(urlPathEqualTo("/v1/responses"))
            .withRequestBody(containing("\"stream\":true"))
            .withRequestBody(containing("\"store\":false")));
    }

    @Test
    void streamChatExecutesToolCallsAndContinues(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        // First round: the model announces a function call and sends its arguments.
        stubFor(post(urlPathEqualTo("/v1/responses")).willReturn(aResponse()
            .withHeader("Content-Type", "text/event-stream")
            .withBody("""
                data: {"type":"response.output_item.added","output_index":0,"item":{"type":"function_call","id":"fc_1","call_id":"call_1","name":"getSystemInfo","arguments":""}}

                data: {"type":"response.function_call_arguments.done","output_index":0,"item_id":"fc_1","arguments":"{}"}

                data: {"type":"response.completed","response":{"id":"resp-tool","status":"completed","output":[{"type":"function_call","id":"fc_1","call_id":"call_1","name":"getSystemInfo","arguments":"{}"}]}}

                """)));
        // Second round (the request now carries the function call output): a plain answer.
        stubFor(post(urlPathEqualTo("/v1/responses"))
            .withRequestBody(containing("\"type\":\"function_call_output\""))
            .willReturn(aResponse()
                .withHeader("Content-Type", "text/event-stream")
                .withBody("""
                    data: {"type":"response.output_text.delta","output_index":0,"delta":"system ok"}

                    data: {"type":"response.completed","response":{"id":"resp-tool-2","status":"completed","usage":{"input_tokens":7,"output_tokens":2,"total_tokens":9}}}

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

    /**
     * The complete agent loop: the model thinks, calls a tool, thinks again, calls a
     * second tool and only then answers. WireMock scenarios are used because the rounds
     * are indistinguishable by request body alone.
     */
    @Test
    void streamChatRunsTwoToolRoundsWithThinkingInBetween(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        // Stand-in for the local SearXNG instance the webSearch tool talks to.
        stubFor(get(urlPathEqualTo("/search")).willReturn(okJson("""
            { "results": [ { "title": "Spring Boot", "url": "https://spring.io",
                             "content": "Spring Boot reference" } ] }
            """)));

        // Round 1: think, then ask for the system info.
        stubFor(post(urlPathEqualTo("/v1/responses")).inScenario("two tool rounds")
            .whenScenarioStateIs(Scenario.STARTED)
            .willSetStateTo("system info done")
            .willReturn(sse("""
                data: {"type":"response.reasoning_summary_text.delta","output_index":0,"delta":"First check the machine. "}

                data: {"type":"response.output_item.added","output_index":1,"item":{"type":"function_call","id":"fc_1","call_id":"call_1","name":"getSystemInfo","arguments":"{}"}}

                data: {"type":"response.completed","response":{"id":"resp-a","status":"completed","output":[{"type":"function_call","id":"fc_1","call_id":"call_1","name":"getSystemInfo","arguments":"{}"}]}}

                """)));

        // Round 2: think, then ask for a web search (whose arguments arrive in fragments).
        stubFor(post(urlPathEqualTo("/v1/responses")).inScenario("two tool rounds")
            .whenScenarioStateIs("system info done")
            .willSetStateTo("web search done")
            .willReturn(sse("""
                data: {"type":"response.reasoning_summary_text.delta","output_index":0,"delta":"Now look up the docs. "}

                data: {"type":"response.output_item.added","output_index":1,"item":{"type":"function_call","id":"fc_2","call_id":"call_2","name":"webSearch","arguments":""}}

                data: {"type":"response.function_call_arguments.delta","output_index":1,"delta":"{\\"query\\":\\"sp"}

                data: {"type":"response.function_call_arguments.delta","output_index":1,"delta":"ring boot\\"}"}

                data: {"type":"response.completed","response":{"id":"resp-b","status":"completed"}}

                """)));

        // Round 3: the answer.
        stubFor(post(urlPathEqualTo("/v1/responses")).inScenario("two tool rounds")
            .whenScenarioStateIs("web search done")
            .willReturn(sse("""
                data: {"type":"response.output_text.delta","output_index":0,"delta":"Spring "}

                data: {"type":"response.output_text.delta","output_index":0,"delta":"Boot rocks."}

                data: {"type":"response.completed","response":{"id":"resp-c","status":"completed","usage":{"input_tokens":20,"output_tokens":5,"total_tokens":25}}}

                """)));

        AiClientService service = service(wm, tempDir);
        service.updateSettings(request(wm, "mock-model"));

        List<String> events = new ArrayList<>();
        List<Map<String, Object>> toolResults = new ArrayList<>();
        ChatAnswer answer = service.streamChat(List.of(), "check the system and look up spring", (type, data) -> {
            switch (type) {
                case "thinking", "delta" -> events.add(type + ":" + data.get("text"));
                case "tool-call", "tool-result" -> events.add(type + ":" + data.get("name"));
                // The exact provider payload is reported for the browser-side log.
                case "request" -> { }
                // HTTP status/headers of the provider's answer, also for the log.
                case "response-meta" -> { }
                // The raw provider stream, also for the log.
                case "response-raw" -> { }
                default -> events.add(type);
            }
            if ("tool-result".equals(type)) {
                toolResults.add(data);
            }
        });

        assertThat(events).containsExactly(
            "thinking:First check the machine. ",
            "tool-call:getSystemInfo",
            "tool-result:getSystemInfo",
            "thinking:Now look up the docs. ",
            "tool-call:webSearch",
            "tool-result:webSearch",
            "delta:Spring ",
            "delta:Boot rocks.");

        // Both tools really ran and their output reached the model.
        assertThat(toolResults).allMatch(result -> Boolean.TRUE.equals(result.get("ok")));
        assertThat(String.valueOf(toolResults.get(1).get("result"))).contains("spring.io");

        assertThat(answer.content()).isEqualTo("Spring Boot rocks.");
        assertThat(answer.promptTokens()).isEqualTo(20);
        assertThat(answer.completionTokens()).isEqualTo(5);

        // One request per round, and the last round carried both tool results.
        verify(3, postRequestedFor(urlPathEqualTo("/v1/responses")));
        verify(postRequestedFor(urlPathEqualTo("/v1/responses"))
            .withRequestBody(containing("\"call_id\":\"call_1\""))
            .withRequestBody(containing("\"call_id\":\"call_2\"")));
    }

    /**
     * A model that never stops calling tools must not fail the whole answer: after the
     * round limit the tools are withheld and one final round asks for a summary.
     */
    @Test
    void streamChatAsksForASummaryWhenTheToolRoundLimitIsReached(WireMockRuntimeInfo wm,
                                                                 @TempDir Path tempDir) {
        // Every round with tools: the model asks for the system info again.
        stubFor(post(urlPathEqualTo("/v1/responses"))
            .withRequestBody(containing("\"tools\""))
            .willReturn(sse("""
                data: {"type":"response.output_item.added","output_index":0,"item":{"type":"function_call","id":"fc_loop","call_id":"call_loop","name":"getSystemInfo","arguments":"{}"}}

                data: {"type":"response.completed","response":{"id":"resp-loop","status":"completed"}}

                """)));
        // The final round has no tools and carries the "stop using tools" instruction.
        stubFor(post(urlPathEqualTo("/v1/responses"))
            .withRequestBody(containing("Stop using tools"))
            .willReturn(sse("""
                data: {"type":"response.output_text.delta","output_index":0,"delta":"summary"}

                data: {"type":"response.completed","response":{"id":"resp-final","status":"completed","usage":{"input_tokens":5,"output_tokens":1,"total_tokens":6}}}

                """)));

        AiClientService service = service(wm, tempDir);
        service.updateSettings(request(wm, "mock-model"));

        ChatAnswer answer = service.streamChat(List.of(), "loop forever", (type, data) -> { });

        assertThat(answer.content()).isEqualTo("summary");
        assertThat(answer.promptTokens()).isEqualTo(5);
        // 12 tool rounds plus the final summary round.
        verify(13, postRequestedFor(urlPathEqualTo("/v1/responses")));
    }

    @Test
    void chatBillsPromptCacheHitsAtTheDiscountedPrice(WireMockRuntimeInfo wm, @TempDir Path tempDir) {        stubFor(get(urlPathEqualTo("/v1/models")).willReturn(okJson("""
            { "object": "list", "data": [ { "id": "mock-model", "object": "model",
              "pricing": { "prompt": "0.000003", "completion": "0.000015",
                           "input_cache_read": "0.0000003" } } ] }
            """)));
        stubFor(post(urlPathEqualTo("/v1/responses")).willReturn(sse("""
            data: {"type":"response.output_text.delta","output_index":0,"delta":"cached answer"}

            data: {"type":"response.completed","response":{"id":"resp-cache","status":"completed","usage":{"input_tokens":1200,"output_tokens":40,"total_tokens":1240,"input_tokens_details":{"cached_tokens":1024}}}}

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
    void chatFallsBackToDeepSeekCacheCounters(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        stubFor(post(urlPathEqualTo("/v1/responses")).willReturn(sse("""
            data: {"type":"response.output_text.delta","output_index":0,"delta":"ok"}

            data: {"type":"response.completed","response":{"id":"resp-ds","status":"completed","usage":{"input_tokens":1000,"output_tokens":10,"total_tokens":1010,"prompt_cache_hit_tokens":900,"prompt_cache_miss_tokens":100}}}

            """)));

        AiClientService service = service(wm, tempDir);
        service.updateSettings(request(wm, "mock-model"));

        ChatAnswer answer = service.chat("hello");

        assertThat(answer.promptTokens()).isEqualTo(1000);
        assertThat(answer.cacheReadTokens()).isEqualTo(900);
    }

    @Test
    void chatPrefersTheChargeReportedByTheProvider(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        stubFor(post(urlPathEqualTo("/v1/responses")).willReturn(sse("""
            data: {"type":"response.output_text.delta","output_index":0,"delta":"ok"}

            data: {"type":"response.completed","response":{"id":"resp-cost","status":"completed","usage":{"input_tokens":10,"output_tokens":2,"total_tokens":12,"cost":0.00042}}}

            """)));

        AiClientService service = service(wm, tempDir);
        service.updateSettings(request(wm, "mock-model"));

        ChatAnswer answer = service.chat("hello");

        // No price list is stubbed: only the provider-reported charge can be used.
        assertThat(answer.costSource()).isEqualTo(ChatAnswer.COST_PROVIDER);
        assertThat(answer.costUsd()).isEqualByComparingTo("0.00042");
    }
}
