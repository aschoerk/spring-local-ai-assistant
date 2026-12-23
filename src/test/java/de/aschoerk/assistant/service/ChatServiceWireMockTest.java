package de.aschoerk.assistant.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.junit5.WireMockRuntimeInfo;
import com.github.tomakehurst.wiremock.junit5.WireMockTest;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
import de.aschoerk.assistant.config.AppProperties;
import de.aschoerk.assistant.config.ModelSettings;
import de.aschoerk.assistant.history.ChatHistoryService;
import de.aschoerk.assistant.web.ConnectionRequest;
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
import static com.github.tomakehurst.wiremock.client.WireMock.findAll;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.notMatching;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.stubFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.verify;
import static de.aschoerk.assistant.service.LlmTestSupport.STREAM_COMPLETE;
import static de.aschoerk.assistant.service.LlmTestSupport.STREAM_THINKING_AND_ANSWER;
import static de.aschoerk.assistant.service.LlmTestSupport.harness;
import static de.aschoerk.assistant.service.LlmTestSupport.props;
import static de.aschoerk.assistant.service.LlmTestSupport.request;
import static de.aschoerk.assistant.service.LlmTestSupport.sse;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * WireMock tests for {@link ChatService}: the blocking and streaming chat paths, the
 * tool loop, provider attribution, tool filtering, persona handling and cost accounting.
 */
@WireMockTest
class ChatServiceWireMockTest {

    @Test
    void chatUsesTheCurrentlyAppliedProvider(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        stubFor(post(urlPathEqualTo("/v1/responses")).willReturn(sse(STREAM_COMPLETE)));

        LlmHarness service = harness(wm, tempDir);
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

        LlmHarness service = harness(wm, tempDir);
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

        LlmHarness service = harness(wm, tempDir);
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

        AppProperties props = props(wm, tempDir);
        // Shell off, web search off (empty SearXNG URL).
        props.setShellEnabled(false);
        props.getSearch().setBaseUrl("");

        LlmHarness service = harness(props);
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

        LlmHarness service = harness(wm, tempDir);
        service.updateSettings(request(wm, "mock-model"));

        assertThat(service.chat("hello").content()).isEqualTo("OK");

        verify(postRequestedFor(urlPathEqualTo("/v1/responses"))
            .withRequestBody(containing("\"name\":\"runShellCommand\""))
            .withRequestBody(containing("\"name\":\"webSearch\"")));
    }

    /** The attachment tools are always offered and advertised in the system prompt. */
    @Test
    void attachmentToolsAreOfferedToTheModel(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        stubFor(post(urlPathEqualTo("/v1/responses")).willReturn(sse(STREAM_COMPLETE)));

        LlmHarness service = harness(wm, tempDir);
        service.updateSettings(request(wm, "mock-model"));

        assertThat(service.chat("hello").content()).isEqualTo("OK");

        verify(postRequestedFor(urlPathEqualTo("/v1/responses"))
            .withRequestBody(containing("\"name\":\"listAttachments\""))
            .withRequestBody(containing("\"name\":\"readAttachment\""))
            .withRequestBody(containing("\"name\":\"convertAttachment\""))
            .withRequestBody(containing("convertAttachment to extract text")));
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

        LlmHarness service = harness(wm, tempDir);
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

        LlmHarness service = harness(wm, tempDir);
        service.updateSettings(request(wm, "mock-model"));

        ChatAnswer answer = service.chat("hello");

        assertThat(answer.promptTokens()).isEqualTo(1);
        assertThat(answer.costUsd()).isNull();
    }

    @Test
    void chatSendsThePreviousTurnsOfTheConversation(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        stubFor(post(urlPathEqualTo("/v1/responses")).willReturn(sse(STREAM_COMPLETE)));

        LlmHarness service = harness(wm, tempDir);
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
     * Every {@code input[]} item needs a {@code type}: llama-server answers an item that
     * carries only {@code role} and {@code content} with HTTP 400 "Cannot determine type
     * of 'item'", which made the second message of a conversation fail before a single
     * token was generated. OpenAI and OpenRouter accept the typeless form, so only a
     * local llama.cpp server showed the problem.
     */
    @Test
    void everyInputItemOfARequestCarriesAType(WireMockRuntimeInfo wm, @TempDir Path tempDir) throws Exception {
        stubFor(post(urlPathEqualTo("/v1/responses")).willReturn(sse(STREAM_COMPLETE)));

        LlmHarness service = harness(wm, tempDir);
        service.updateSettings(request(wm, "mock-model"));

        List<ChatHistoryService.ChatTurn> history = List.of(
            new ChatHistoryService.ChatTurn(ChatHistoryService.ROLE_USER, "first question"),
            new ChatHistoryService.ChatTurn(ChatHistoryService.ROLE_ASSISTANT, "first answer"));

        assertThat(service.chat(history, "follow up").content()).isEqualTo("OK");

        String body = findAll(postRequestedFor(urlPathEqualTo("/v1/responses")))
            .get(0).getBodyAsString();
        JsonNode input = new ObjectMapper().readTree(body).path("input");

        assertThat(input.isArray()).isTrue();
        for (JsonNode item : input) {
            assertThat(item.path("type").asText(""))
                .as("input item %s has no type", item)
                .isNotEmpty();
        }
        // The replayed assistant turn is a message item that still carries its text.
        JsonNode assistant = null;
        for (JsonNode item : input) {
            if ("assistant".equals(item.path("role").asText(""))) {
                assistant = item;
            }
        }
        assertThat(assistant).as("assistant turn of the history is replayed").isNotNull();
        assertThat(assistant.path("type").asText()).isEqualTo("message");
        assertThat(assistant.path("content").toString()).contains("first answer");
    }

    /**
     * Tool calls and their results of earlier answers are replayed to the model, so it
     * does not have to call the same tools again (the Responses equivalent of Anthropic's
     * tool_use/tool_result history blocks).
     */
    @Test
    void previousToolCallsAndResultsAreReplayedToTheModel(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        stubFor(post(urlPathEqualTo("/v1/responses")).willReturn(sse(STREAM_COMPLETE)));

        LlmHarness service = harness(wm, tempDir);
        service.updateSettings(request(wm, "mock-model"));

        List<ChatHistoryService.ChatTurn> history = List.of(
            new ChatHistoryService.ChatTurn(ChatHistoryService.ROLE_USER, "which cpu?"),
            new ChatHistoryService.ChatTurn(ChatHistoryService.ROLE_ASSISTANT, "8 cores", List.of(), List.of(),
                List.of(new ChatAnswer.ToolCallRecord("call_1", "getSystemInfo", "{}",
                    "cpuModel=Mock CPU", true, 7L))));

        assertThat(service.chat(history, "and the memory?").content()).isEqualTo("OK");

        verify(postRequestedFor(urlPathEqualTo("/v1/responses"))
            .withRequestBody(containing("\"type\":\"function_call\""))
            .withRequestBody(containing("\"call_id\":\"call_1\""))
            .withRequestBody(containing("\"name\":\"getSystemInfo\""))
            .withRequestBody(containing("\"type\":\"function_call_output\""))
            .withRequestBody(containing("cpuModel=Mock CPU")));
    }

    /** The tool calls of an answer are returned so the controller can persist them. */
    @Test
    void streamChatReportsTheToolCallsItMade(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        stubFor(post(urlPathEqualTo("/v1/responses"))
            .withRequestBody(containing("\"name\":\"getSystemInfo\""))
            .willReturn(sse("""
                data: {"type":"response.output_item.added","output_index":0,"item":{"type":"function_call","id":"fc_1","call_id":"call_1","name":"getSystemInfo","arguments":"{}"}}

                data: {"type":"response.completed","response":{"id":"resp-tool","status":"completed"}}

                """)));
        stubFor(post(urlPathEqualTo("/v1/responses"))
            .withRequestBody(containing("\"call_id\":\"call_1\""))
            .willReturn(sse("""
                data: {"type":"response.output_text.delta","output_index":0,"delta":"system ok"}

                data: {"type":"response.completed","response":{"id":"resp-tool-2","status":"completed","usage":{"input_tokens":7,"output_tokens":2,"total_tokens":9}}}

                """)));

        LlmHarness service = harness(wm, tempDir);
        service.updateSettings(request(wm, "mock-model"));

        ChatAnswer answer = service.streamChat(List.of(), "which system?", (type, data) -> { });

        assertThat(answer.toolCalls()).hasSize(1);
        ChatAnswer.ToolCallRecord call = answer.toolCalls().get(0);
        assertThat(call.callId()).isEqualTo("call_1");
        assertThat(call.name()).isEqualTo("getSystemInfo");
        assertThat(call.arguments()).isEqualTo("{}");
        assertThat(call.ok()).isTrue();
        assertThat(call.result()).isNotBlank();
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

        AppProperties props = props(wm, tempDir);
        props.setPersonaFile(persona.toString());
        props.setPersonaMaxChars(20);

        LlmHarness service = harness(props);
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

        LlmHarness service = harness(wm, tempDir);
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

        LlmHarness service = harness(wm, tempDir);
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

        LlmHarness service = harness(wm, tempDir);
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
     * The attachment tools read the conversation id from the invocation context, so the
     * model can list the files of the current chat without knowing its id.
     */
    @Test
    void attachmentToolsSeeTheConversationId(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        stubFor(post(urlPathEqualTo("/v1/responses"))
            .withRequestBody(containing("\"name\":\"listAttachments\""))
            .willReturn(sse("""
                data: {"type":"response.output_item.added","output_index":0,"item":{"type":"function_call","id":"fc_att","call_id":"call_att","name":"listAttachments","arguments":"{}"}}

                data: {"type":"response.completed","response":{"id":"resp-att","status":"completed"}}

                """)));
        stubFor(post(urlPathEqualTo("/v1/responses"))
            .withRequestBody(containing("\"call_id\":\"call_att\""))
            .willReturn(sse("""
                data: {"type":"response.output_text.delta","output_index":0,"delta":"no files"}

                data: {"type":"response.completed","response":{"id":"resp-att2","status":"completed","usage":{"input_tokens":5,"output_tokens":1,"total_tokens":6}}}

                """)));

        LlmHarness service = harness(wm, tempDir);
        service.updateSettings(request(wm, "mock-model"));

        List<Map<String, Object>> toolResults = new ArrayList<>();
        ChatAnswer answer = service.streamChat(List.of(), "what did I attach?", (type, data) -> {
            if ("tool-result".equals(type)) {
                toolResults.add(data);
            }
        }, "conv-42");

        assertThat(answer.content()).isEqualTo("no files");
        assertThat(toolResults).hasSize(1);
        // The tool found the conversation (no "No conversation is active" message).
        assertThat(String.valueOf(toolResults.get(0).get("result")))
            .doesNotContain("No conversation")
            .contains("no attachments");
    }

    /**
     * Images attached to the current message are sent as multimodal {@code input_image}
     * parts, so a vision-capable model actually sees them instead of only their names.
     */
    @Test
    void imagesAreSentAsMultimodalInput(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        stubFor(post(urlPathEqualTo("/v1/responses")).willReturn(sse(STREAM_COMPLETE)));

        LlmHarness service = harness(wm, tempDir);
        service.updateSettings(request(wm, "mock-model"));

        List<de.aschoerk.assistant.history.AttachmentService.AttachmentImage> images = List.of(
            new de.aschoerk.assistant.history.AttachmentService.AttachmentImage(
                "shot.png", "image/png", "QUJD"));

        assertThat(service.streamChat(List.of(), "what is in this picture?", (type, data) -> { },
            "conv-1", images).content()).isEqualTo("OK");

        verify(postRequestedFor(urlPathEqualTo("/v1/responses"))
            .withRequestBody(containing("\"type\":\"input_image\""))
            .withRequestBody(containing("data:image/png;base64,QUJD"))
            .withRequestBody(containing("\"type\":\"input_text\"")));
    }

    /**
     * OpenRouter does not serve image-generation models on {@code /responses} at all: the
     * request is answered with HTTP 404 and "…is an image generation model and cannot be
     * used with the chat/completions endpoint. Use the /api/v1/images endpoint instead."
     * The answer is therefore one call to the Image API, whose {@code data[].b64_json} is
     * collected as media and whose {@code usage.cost} is the provider-reported charge.
     */
    @Test
    void openRouterImageModelUsesTheImageApi(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        String baseUrl = wm.getHttpBaseUrl() + "/openrouter.ai/v1";
        stubFor(get(urlPathEqualTo("/openrouter.ai/v1/models")).willReturn(okJson("""
            { "data": [ { "id": "image-model",
              "architecture": { "input_modalities": ["text", "image"],
                                "output_modalities": ["image"] } } ] }
            """)));
        stubFor(post(urlPathEqualTo("/openrouter.ai/v1/images")).willReturn(okJson("""
            { "created": 1733260800,
              "data": [ { "b64_json": "QUJD", "media_type": "image/png" } ],
              "usage": { "prompt_tokens": 12, "completion_tokens": 0, "cost": 0.04 } }
            """)));

        LlmHarness service = harness(wm, tempDir);
        service.updateSettings(new SettingsRequest("custom", baseUrl, "dummy-key",
            "image-model", 0.0));

        ChatAnswer answer = service.streamChat(List.of(), "draw a cat", (type, data) -> { });

        assertThat(answer.content()).isEmpty();
        assertThat(answer.media()).hasSize(1);
        assertThat(answer.media().get(0).mimeType()).isEqualTo("image/png");
        assertThat(answer.media().get(0).base64()).isEqualTo("QUJD");
        assertThat(answer.costUsd()).isEqualByComparingTo("0.04");
        assertThat(answer.costSource()).isEqualTo(ChatAnswer.COST_PROVIDER);

        // The prompt went to the Image API; the Responses endpoint was never called.
        verify(postRequestedFor(urlPathEqualTo("/openrouter.ai/v1/images"))
            .withRequestBody(containing("\"model\":\"image-model\""))
            .withRequestBody(containing("\"prompt\":\"draw a cat\"")));
        verify(0, postRequestedFor(urlPathEqualTo("/openrouter.ai/v1/responses")));
    }

    /**
     * An image attached to the message reaches an image model as an
     * {@code input_references} entry, which is how the Image API takes a reference image.
     */
    @Test
    void openRouterImageModelGetsAttachedImagesAsInputReferences(WireMockRuntimeInfo wm,
                                                                 @TempDir Path tempDir) {
        String baseUrl = wm.getHttpBaseUrl() + "/openrouter.ai/v1";
        stubFor(get(urlPathEqualTo("/openrouter.ai/v1/models")).willReturn(okJson("""
            { "data": [ { "id": "image-model",
              "architecture": { "input_modalities": ["text", "image"],
                                "output_modalities": ["image"] } } ] }
            """)));
        stubFor(post(urlPathEqualTo("/openrouter.ai/v1/images")).willReturn(okJson("""
            { "data": [ { "b64_json": "QUJD", "media_type": "image/png" } ] }
            """)));

        LlmHarness service = harness(wm, tempDir);
        service.updateSettings(new SettingsRequest("custom", baseUrl, "dummy-key",
            "image-model", 0.0));

        List<de.aschoerk.assistant.history.AttachmentService.AttachmentImage> images = List.of(
            new de.aschoerk.assistant.history.AttachmentService.AttachmentImage(
                "shot.png", "image/png", "QUJD"));

        service.streamChat(List.of(), "make it blue", (type, data) -> { }, "conv-1", images);

        verify(postRequestedFor(urlPathEqualTo("/openrouter.ai/v1/images"))
            .withRequestBody(containing("\"input_references\""))
            .withRequestBody(containing("data:image/png;base64,QUJD")));
    }

    /**
     * An image model outside OpenRouter keeps the hosted {@code image_generation} tool: it
     * is offered no chat tools ("No endpoints found that support tool use") and the
     * returned data-URL image is collected as media.
     */
    @Test
    void hostedImageToolIsUsedOutsideOpenRouter(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        stubFor(get(urlPathEqualTo("/v1/models")).willReturn(okJson("""
            { "data": [ { "id": "image-model",
              "architecture": { "input_modalities": ["text", "image"],
                                "output_modalities": ["image", "text"] } } ] }
            """)));
        stubFor(post(urlPathEqualTo("/v1/responses")).willReturn(sse("""
            data: {"type":"response.output_text.delta","output_index":0,"delta":"here you go"}

            data: {"type":"response.output_item.done","output_index":1,"item":{"type":"image_generation_call","id":"ig_1","status":"completed","result":"data:image/png;base64,QUJD"}}

            data: {"type":"response.completed","response":{"id":"resp-img","status":"completed","usage":{"input_tokens":5,"output_tokens":7,"total_tokens":12}}}

            """)));

        LlmHarness service = harness(wm, tempDir);
        service.updateSettings(request(wm, "image-model"));

        ChatAnswer answer = service.streamChat(List.of(), "draw a cat", (type, data) -> { });

        assertThat(answer.content()).isEqualTo("here you go");
        assertThat(answer.media()).hasSize(1);
        assertThat(answer.media().get(0).mimeType()).isEqualTo("image/png");
        assertThat(answer.media().get(0).base64()).isEqualTo("QUJD");
        // The hosted image tool is sent, the chat tools are not.
        verify(postRequestedFor(urlPathEqualTo("/v1/responses"))
            .withRequestBody(containing("\"type\":\"image_generation\""))
            .withRequestBody(notMatching(".*getSystemInfo.*")));
    }

    /**
     * A generated image arrives as one base64 SSE event. WebClient's default codec buffer
     * is 256 KB, so a real image made the stream fail with {@code DataBufferLimitException}.
     * The stream client must accept payloads well above that.
     */
    @Test
    void largeImagePayloadsAreNotRejectedByTheBufferLimit(WireMockRuntimeInfo wm,
                                                          @TempDir Path tempDir) {
        String base64 = "A".repeat(600_000);
        stubFor(post(urlPathEqualTo("/v1/responses")).willReturn(sse("""
            data: {"type":"response.output_item.done","output_index":0,"item":{"type":"image_generation_call","id":"ig_big","status":"completed","result":"data:image/png;base64,%s"}}

            data: {"type":"response.completed","response":{"id":"resp-big","status":"completed","usage":{"input_tokens":1,"output_tokens":1,"total_tokens":2}}}

            """.formatted(base64))));

        LlmHarness service = harness(wm, tempDir);
        service.updateSettings(request(wm, "mock-model"));

        ChatAnswer answer = service.streamChat(List.of(), "draw", (type, data) -> { });

        assertThat(answer.media()).hasSize(1);
        assertThat(answer.media().get(0).base64()).hasSize(600_000);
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

        LlmHarness service = harness(wm, tempDir);
        service.updateSettings(request(wm, "mock-model"));

        ChatAnswer answer = service.streamChat(List.of(), "loop forever", (type, data) -> { });

        assertThat(answer.content()).isEqualTo("summary");
        assertThat(answer.promptTokens()).isEqualTo(5);
        // 12 tool rounds plus the final summary round.
        verify(13, postRequestedFor(urlPathEqualTo("/v1/responses")));
    }

    /**
     * In the chat UI the round limit asks the user instead of silently summarizing: an
     * answer of CONTINUE raises the bound and the loop keeps going until the model stops
     * asking for tools.
     */
    @Test
    void streamChatAsksTheUserForMoreRoundsAndContinues(WireMockRuntimeInfo wm,
                                                         @TempDir Path tempDir) {
        stubFor(post(urlPathEqualTo("/v1/responses"))
            .withRequestBody(containing("\"tools\""))
            .willReturn(sse("""
                data: {"type":"response.output_item.added","output_index":0,"item":{"type":"function_call","id":"fc_loop","call_id":"call_loop","name":"getSystemInfo","arguments":"{}"}}

                data: {"type":"response.completed","response":{"id":"resp-loop","status":"completed"}}

                """)));
        // The round after the user allowed more has no tools only when the model stops
        // asking; here it answers with text instead of another call.
        stubFor(post(urlPathEqualTo("/v1/responses"))
            .withRequestBody(containing("Stop using tools"))
            .willReturn(sse("""
                data: {"type":"response.output_text.delta","output_index":0,"delta":"summary"}

                data: {"type":"response.completed","response":{"id":"resp-final","status":"completed","usage":{"input_tokens":5,"output_tokens":1,"total_tokens":6}}}

                """)));

        AppProperties props = props(wm, tempDir);
        props.setMaxToolRounds(2);
        props.setRoundLimitExtraRounds(1);
        LlmHarness service = harness(props);
        service.updateSettings(request(wm, "mock-model"));

        List<Map<String, Object>> events = new ArrayList<>();
        ChatEventListener listener = new ChatEventListener() {
            @Override
            public void onEvent(String type, Map<String, Object> data) {
                events.add(Map.of("type", type, "data", data));
                if ("round-limit".equals(type)) {
                    String id = String.valueOf(data.get("id"));
                    java.util.concurrent.CompletableFuture.runAsync(
                        () -> service.roundLimit().answer(id, "CONTINUE", null));
                }
            }

            @Override
            public boolean interactive() {
                return true;
            }
        };

        ChatAnswer answer = service.streamChat(List.of(), "loop forever", listener);

        assertThat(answer.content()).isEqualTo("summary");
        assertThat(events).anyMatch(e -> "round-limit".equals(e.get("type")));
        // 2 rounds, then 1 extra round, then the final summary round.
        verify(4, postRequestedFor(urlPathEqualTo("/v1/responses")));
    }

    @Test
    void chatBillsPromptCacheHitsAtTheDiscountedPrice(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        stubFor(get(urlPathEqualTo("/v1/models")).willReturn(okJson("""
            { "object": "list", "data": [ { "id": "mock-model", "object": "model",
              "pricing": { "prompt": "0.000003", "completion": "0.000015",
                           "input_cache_read": "0.0000003" } } ] }
            """)));
        stubFor(post(urlPathEqualTo("/v1/responses")).willReturn(sse("""
            data: {"type":"response.output_text.delta","output_index":0,"delta":"cached answer"}

            data: {"type":"response.completed","response":{"id":"resp-cache","status":"completed","usage":{"input_tokens":1200,"output_tokens":40,"total_tokens":1240,"input_tokens_details":{"cached_tokens":1024}}}}

            """)));

        LlmHarness service = harness(wm, tempDir);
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

        LlmHarness service = harness(wm, tempDir);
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

        LlmHarness service = harness(wm, tempDir);
        service.updateSettings(request(wm, "mock-model"));

        ChatAnswer answer = service.chat("hello");

        // No price list is stubbed: only the provider-reported charge can be used.
        assertThat(answer.costSource()).isEqualTo(ChatAnswer.COST_PROVIDER);
        assertThat(answer.costUsd()).isEqualByComparingTo("0.00042");
    }

    /**
     * A per-message model override sends this one message to another model (e.g. an
     * image-generation model) without changing the persisted active model.
     */
    @Test
    void perMessageModelOverrideIsUsedForOneAnswerOnly(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        stubFor(post(urlPathEqualTo("/v1/responses")).willReturn(sse(STREAM_COMPLETE)));

        LlmHarness service = harness(wm, tempDir);
        service.updateSettings(new SettingsRequest("custom", wm.getHttpBaseUrl() + "/v1",
            "dummy-key", "mock-model", 0.0, List.of("mock-model", "image-model")));

        ChatAnswer answer = service.streamChat(List.of(), "draw a cat", (type, data) -> { },
            null, List.of(), "image-model");

        assertThat(answer.model()).isEqualTo("image-model");
        verify(postRequestedFor(urlPathEqualTo("/v1/responses"))
            .withRequestBody(containing("\"model\":\"image-model\"")));
        // The active model is untouched, so the next message uses it again.
        assertThat(service.current().model()).isEqualTo("mock-model");
    }

    /** An unknown override is rejected instead of being sent to the provider. */
    @Test
    void unknownPerMessageModelOverrideIsRejected(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        LlmHarness service = harness(wm, tempDir);
        service.updateSettings(request(wm, "mock-model"));

        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                service.streamChat(List.of(), "hello", (type, data) -> { }, null, List.of(), "nope"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("not in the list of available models");
    }

    /**
     * The chain of thought of a round is replayed into the next request. With
     * {@code store: false} the only replayable form is the encrypted one, so the request
     * has to ask for it and the item has to be passed through unchanged.
     */
    @Test
    void reasoningOfARoundIsReplayedIntoTheNextRequest(WireMockRuntimeInfo wm,
                                                       @TempDir Path tempDir) {
        stubFor(post(urlPathEqualTo("/v1/responses"))
            .withRequestBody(containing("\"name\":\"getSystemInfo\""))
            .willReturn(sse("""
                data: {"type":"response.reasoning_summary_text.delta","output_index":0,"delta":"check the machine first "}

                data: {"type":"response.output_item.done","output_index":0,"item":{"type":"reasoning","id":"rs_1","summary":[{"type":"summary_text","text":"check the machine first"}],"encrypted_content":"ENCRYPTED-BLOB"}}

                data: {"type":"response.output_item.added","output_index":1,"item":{"type":"function_call","id":"fc_1","call_id":"call_1","name":"getSystemInfo","arguments":"{}"}}

                data: {"type":"response.completed","response":{"id":"resp-r1","status":"completed"}}

                """)));
        stubFor(post(urlPathEqualTo("/v1/responses"))
            .withRequestBody(containing("\"call_id\":\"call_1\""))
            .willReturn(sse("""
                data: {"type":"response.output_text.delta","output_index":0,"delta":"8 cores"}

                data: {"type":"response.completed","response":{"id":"resp-r2","status":"completed","usage":{"input_tokens":5,"output_tokens":2,"total_tokens":7}}}

                """)));

        LlmHarness service = harness(wm, tempDir);
        service.updateSettings(request(wm, "mock-model"));

        assertThat(service.streamChat(List.of(), "which cpu?", (type, data) -> { }).content())
            .isEqualTo("8 cores");

        verify(postRequestedFor(urlPathEqualTo("/v1/responses"))
            .withRequestBody(containing("\"include\":[\"reasoning.encrypted_content\"]")));
        // The second request replays the reasoning item verbatim, ahead of the call.
        verify(postRequestedFor(urlPathEqualTo("/v1/responses"))
            .withRequestBody(containing("\"type\":\"reasoning\""))
            .withRequestBody(containing("\"encrypted_content\":\"ENCRYPTED-BLOB\""))
            .withRequestBody(containing("\"id\":\"rs_1\"")));
    }

    /**
     * A reasoning item whose content array is empty is not replayed: llama-server answers
     * one with HTTP 400 ("item['content'] is empty") and sends such an item whenever a
     * round's reasoning produced no text. An item that does carry content is still
     * replayed, so the chain of thought is not lost.
     */
    @Test
    void aReasoningItemWithoutContentIsNotReplayed(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        stubFor(post(urlPathEqualTo("/v1/responses"))
            .withRequestBody(containing("\"name\":\"getSystemInfo\""))
            .willReturn(sse("""
                data: {"type":"response.output_item.done","output_index":0,"item":{"type":"reasoning","id":"rs_empty","summary":[],"content":[],"encrypted_content":"","status":"completed"}}

                data: {"type":"response.output_item.done","output_index":1,"item":{"type":"reasoning","id":"rs_full","summary":[],"content":[{"type":"reasoning_text","text":"check the machine"}],"encrypted_content":"","status":"completed"}}

                data: {"type":"response.output_item.added","output_index":2,"item":{"type":"function_call","id":"fc_1","call_id":"call_1","name":"getSystemInfo","arguments":"{}"}}

                data: {"type":"response.completed","response":{"id":"resp-r1","status":"completed"}}

                """)));
        stubFor(post(urlPathEqualTo("/v1/responses"))
            .withRequestBody(containing("\"call_id\":\"call_1\""))
            .willReturn(sse("""
                data: {"type":"response.output_text.delta","output_index":0,"delta":"8 cores"}

                data: {"type":"response.completed","response":{"id":"resp-r2","status":"completed","usage":{"input_tokens":5,"output_tokens":2,"total_tokens":7}}}

                """)));

        LlmHarness service = harness(wm, tempDir);
        service.updateSettings(request(wm, "mock-model"));

        assertThat(service.streamChat(List.of(), "which cpu?", (type, data) -> { }).content())
            .isEqualTo("8 cores");

        String followUp = findAll(postRequestedFor(urlPathEqualTo("/v1/responses")))
            .stream().map(request -> request.getBodyAsString())
            .filter(body -> body.contains("\"call_id\":\"call_1\""))
            .findFirst().orElseThrow();
        assertThat(followUp).doesNotContain("rs_empty");
        assertThat(followUp).contains("rs_full");
    }

    /**
     * A message the user sends while the answer is running cuts the tool round short: the
     * call in progress is executed, the remaining calls of that round are answered as
     * skipped, and the next round reads the steer instead of the plan the model made
     * before it.
     */
    @Test
    void aSteerSkipsTheRemainingCallsOfTheRoundAndReachesTheModel(WireMockRuntimeInfo wm,
                                                                 @TempDir Path tempDir) {
        stubFor(post(urlPathEqualTo("/v1/responses"))
            .withRequestBody(containing("\"name\":\"getSystemInfo\""))
            .willReturn(sse("""
                data: {"type":"response.output_item.added","output_index":0,"item":{"type":"function_call","id":"fc_1","call_id":"call_1","name":"getSystemInfo","arguments":"{}"}}

                data: {"type":"response.output_item.added","output_index":1,"item":{"type":"function_call","id":"fc_2","call_id":"call_2","name":"getSystemInfo","arguments":"{}"}}

                data: {"type":"response.completed","response":{"id":"resp-s1","status":"completed"}}

                """)));
        stubFor(post(urlPathEqualTo("/v1/responses"))
            .withRequestBody(containing("stop, look at the memory instead"))
            .willReturn(sse("""
                data: {"type":"response.output_text.delta","output_index":0,"delta":"memory is fine"}

                data: {"type":"response.completed","response":{"id":"resp-s2","status":"completed","usage":{"input_tokens":9,"output_tokens":3,"total_tokens":12}}}

                """)));

        LlmHarness service = harness(wm, tempDir);
        service.updateSettings(request(wm, "mock-model"));

        List<String> events = new ArrayList<>();
        ChatEventListener listener = new ChatEventListener() {
            @Override
            public void onEvent(String type, Map<String, Object> data) {
                events.add(type);
                if ("tool-result".equals(type)) {
                    // The user types while the first tool runs.
                    service.steers().steer("conv-steer", "stop, look at the memory instead");
                }
            }

            @Override
            public boolean interactive() {
                return true;
            }
        };

        ChatAnswer answer = service.streamChat(List.of(), "which cpu?", listener, "conv-steer");

        assertThat(answer.content()).isEqualTo("memory is fine");
        // Only the call that was already running was executed.
        assertThat(answer.toolCalls()).hasSize(1);
        assertThat(answer.toolCalls().get(0).callId()).isEqualTo("call_1");
        assertThat(events).contains("steer");
        // The skipped call is answered so the next request stays valid, and the steer is
        // in the input the model reads.
        verify(postRequestedFor(urlPathEqualTo("/v1/responses"))
            .withRequestBody(containing("\"call_id\":\"call_2\""))
            .withRequestBody(containing("Not executed"))
            .withRequestBody(containing("stop, look at the memory instead")));
    }

    /**
     * A steer that arrives while the model is writing its final answer is not dropped: it
     * gets one more round, and the text already written stays in the conversation.
     */
    @Test
    void aSteerDuringTheFinalAnswerGetsAnotherRound(WireMockRuntimeInfo wm,
                                                    @TempDir Path tempDir) {
        stubFor(post(urlPathEqualTo("/v1/responses"))
            .withRequestBody(containing("\"name\":\"getSystemInfo\""))
            .willReturn(sse("""
                data: {"type":"response.output_item.added","output_index":0,"item":{"type":"function_call","id":"fc_1","call_id":"call_1","name":"getSystemInfo","arguments":"{}"}}

                data: {"type":"response.completed","response":{"id":"resp-l1","status":"completed"}}

                """)));
        stubFor(post(urlPathEqualTo("/v1/responses"))
            .withRequestBody(containing("\"call_id\":\"call_1\""))
            .willReturn(sse("""
                data: {"type":"response.output_text.delta","output_index":0,"delta":"8 cores, "}

                data: {"type":"response.completed","response":{"id":"resp-l2","status":"completed","usage":{"input_tokens":4,"output_tokens":2,"total_tokens":6}}}

                """)));
        stubFor(post(urlPathEqualTo("/v1/responses"))
            .withRequestBody(containing("and the memory?"))
            .willReturn(sse("""
                data: {"type":"response.output_text.delta","output_index":0,"delta":"64 GB"}

                data: {"type":"response.completed","response":{"id":"resp-l3","status":"completed","usage":{"input_tokens":6,"output_tokens":2,"total_tokens":8}}}

                """)));

        LlmHarness service = harness(wm, tempDir);
        service.updateSettings(request(wm, "mock-model"));

        boolean[] steered = {false};
        ChatEventListener listener = (type, data) -> {
            // The user types while the final answer is streaming.
            if ("delta".equals(type) && !steered[0]) {
                steered[0] = true;
                service.steers().steer("conv-late", "and the memory?");
            }
        };

        ChatAnswer answer = service.streamChat(List.of(), "which cpu?", listener, "conv-late");

        assertThat(answer.content()).isEqualTo("8 cores, 64 GB");
        verify(3, postRequestedFor(urlPathEqualTo("/v1/responses")));
        // The text the model had already written is replayed before the steer.
        verify(postRequestedFor(urlPathEqualTo("/v1/responses"))
            .withRequestBody(containing("8 cores, "))
            .withRequestBody(containing("and the memory?")));
    }

    /**
     * llama-server answers HTTP 500 when the tool call it generated was cut off mid-JSON
     * ("Failed to parse tool call arguments as JSON ... unexpected end of input"). The round
     * produced nothing, so it is sent once more — with a hint, since the model never saw
     * the failed attempt.
     */
    @Test
    void aToolCallTheServerCouldNotParseIsRetriedAndRecovers(WireMockRuntimeInfo wm,
                                                             @TempDir Path tempDir) {
        stubFor(post(urlPathEqualTo("/v1/responses"))
            .inScenario("truncated tool call")
            .whenScenarioStateIs(Scenario.STARTED)
            .willSetStateTo("retried")
            .willReturn(aResponse().withStatus(500)
                .withHeader("Content-Type", "application/json")
                .withBody(TRUNCATED_TOOL_CALL_ERROR)));
        stubFor(post(urlPathEqualTo("/v1/responses"))
            .inScenario("truncated tool call")
            .whenScenarioStateIs("retried")
            .willReturn(sse(STREAM_COMPLETE)));

        LlmHarness service = harness(wm, tempDir);
        service.updateSettings(request(wm, "mock-model"));

        assertThat(service.chat("what is new with Lutnick?").content()).isEqualTo("OK");

        verify(2, postRequestedFor(urlPathEqualTo("/v1/responses")));
        // The retry tells the model what was wrong with the call it never saw rejected.
        verify(postRequestedFor(urlPathEqualTo("/v1/responses"))
            .withRequestBody(containing("arguments were cut off before the JSON was complete")));
    }

    /**
     * When the retry hits the same limit, the user gets an explanation of the truncation
     * and the knob that fixes it, not just the provider's JSON error.
     */
    @Test
    void aRepeatedlyTruncatedToolCallIsExplained(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        stubFor(post(urlPathEqualTo("/v1/responses")).willReturn(aResponse().withStatus(500)
            .withHeader("Content-Type", "application/json")
            .withBody(TRUNCATED_TOOL_CALL_ERROR)));

        LlmHarness service = harness(wm, tempDir);
        service.updateSettings(request(wm, "mock-model"));

        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> service.chat("what is new with Lutnick?"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("cut off mid-JSON")
            .hasMessageContaining("n_predict")
            .hasMessageContaining("Failed to parse tool call arguments as JSON");

        verify(2, postRequestedFor(urlPathEqualTo("/v1/responses")));
    }

    /**
     * llama-server does not always fail the request: when the generation runs into the
     * output limit it reports the response as completed and hands the tool call back with
     * its arguments cut off mid-JSON. Running that call fails inside the tool and shows
     * "Tool 'webSearch' failed: ...", so the round is treated like the HTTP 500 case: the
     * call is not executed and the round is sent once more with the hint.
     */
    @Test
    void aCompletedRoundWithBrokenToolCallArgumentsIsRetriedAndRecovers(WireMockRuntimeInfo wm,
                                                                       @TempDir Path tempDir) {
        stubFor(post(urlPathEqualTo("/v1/responses"))
            .inScenario("broken arguments")
            .whenScenarioStateIs(Scenario.STARTED)
            .willSetStateTo("retried")
            .willReturn(sse("""
                data: {"type":"response.output_item.added","output_index":0,"item":{"type":"function_call","id":"fc_1","call_id":"call_1","name":"webSearch","arguments":""}}

                data: {"type":"response.output_item.done","output_index":0,"item":{"type":"function_call","id":"fc_1","call_id":"call_1","name":"webSearch","arguments":"{\\"query\\":\\""}}

                data: {"type":"response.completed","response":{"id":"resp-broken","status":"completed"}}

                """)));
        stubFor(post(urlPathEqualTo("/v1/responses"))
            .inScenario("broken arguments")
            .whenScenarioStateIs("retried")
            .willReturn(sse(STREAM_COMPLETE)));

        LlmHarness service = harness(wm, tempDir);
        service.updateSettings(request(wm, "mock-model"));

        List<String> events = new ArrayList<>();
        assertThat(service.streamChat(List.of(), "what is new with Lutnick?",
            (type, data) -> events.add(type)).content()).isEqualTo("OK");

        verify(2, postRequestedFor(urlPathEqualTo("/v1/responses")));
        verify(postRequestedFor(urlPathEqualTo("/v1/responses"))
            .withRequestBody(containing("arguments were cut off before the JSON was complete")));
        // The broken call never reached the tool.
        assertThat(events).doesNotContain("tool-call");
    }

    /**
     * When the retry produces broken arguments again, the user gets an explanation naming
     * the call and the knob that fixes the truncation, not "Tool 'webSearch' failed".
     */
    @Test
    void aRepeatedlyBrokenToolCallIsExplained(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        stubFor(post(urlPathEqualTo("/v1/responses")).willReturn(sse("""
            data: {"type":"response.output_item.done","output_index":0,"item":{"type":"function_call","id":"fc_1","call_id":"call_1","name":"webSearch","arguments":"{\\"query\\":\\""}}

            data: {"type":"response.completed","response":{"id":"resp-broken","status":"completed"}}

            """)));

        LlmHarness service = harness(wm, tempDir);
        service.updateSettings(request(wm, "mock-model"));

        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> service.chat("what is new with Lutnick?"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("webSearch")
            .hasMessageContaining("not a complete JSON object")
            .hasMessageContaining("n_predict");

        verify(2, postRequestedFor(urlPathEqualTo("/v1/responses")));
    }

    /**
     * llama-server sends no {@code output_index} at all: the call is announced on
     * {@code output_item.added} (with {@code call_id}), its arguments arrive as deltas
     * that name only {@code item_id}, and {@code output_item.done} repeats the call. All
     * three belong to one call — the name must not stay on a draft of its own while the
     * arguments land on a nameless one.
     */
    @Test
    void aToolCallStreamedWithoutOutputIndexStaysOneCall(WireMockRuntimeInfo wm,
                                                         @TempDir Path tempDir) {
        stubFor(post(urlPathEqualTo("/v1/responses"))
            .withRequestBody(containing("\"name\":\"getSystemInfo\""))
            .willReturn(sse("""
                data: {"type":"response.output_item.added","item":{"id":"fc_1","type":"function_call","call_id":"call_1","name":"getSystemInfo","arguments":"","status":"in_progress"}}

                data: {"type":"response.function_call_arguments.delta","item_id":"fc_1","delta":"{"}

                data: {"type":"response.function_call_arguments.delta","item_id":"fc_1","delta":"}"}

                data: {"type":"response.output_item.done","item":{"id":"fc_1","type":"function_call","call_id":"call_1","name":"getSystemInfo","arguments":"{}","status":"completed"}}

                data: {"type":"response.completed","response":{"id":"resp-a","status":"completed"}}

                """)));
        stubFor(post(urlPathEqualTo("/v1/responses"))
            .withRequestBody(containing("\"type\":\"function_call_output\""))
            .willReturn(sse("""
                data: {"type":"response.output_text.delta","delta":"system ok"}

                data: {"type":"response.completed","response":{"id":"resp-b","status":"completed"}}

                """)));

        LlmHarness service = harness(wm, tempDir);
        service.updateSettings(request(wm, "mock-model"));

        List<String> toolCalls = new ArrayList<>();
        assertThat(service.streamChat(List.of(), "which system is this?", (type, data) -> {
            if ("tool-call".equals(type)) {
                toolCalls.add(String.valueOf(data.get("name")));
            }
        }).content()).isEqualTo("system ok");

        assertThat(toolCalls).containsExactly("getSystemInfo");
        // One call, one output: the follow-up request must not carry a nameless second call.
        String followUp = findAll(postRequestedFor(urlPathEqualTo("/v1/responses")))
            .stream().map(request -> request.getBodyAsString())
            .filter(body -> body.contains("\"type\":\"function_call_output\""))
            .findFirst().orElseThrow();
        assertThat(followUp.split("\"type\":\"function_call\"", -1)).hasSize(2);
        assertThat(followUp).doesNotContain("\"name\":\"\"");
    }

    /**
     * The same stream shape with the arguments cut off: the explanation has to name the
     * tool the model asked for, not an empty name.
     */
    @Test
    void aTruncatedCallWithoutOutputIndexIsNamedInTheExplanation(WireMockRuntimeInfo wm,
                                                                 @TempDir Path tempDir) {
        stubFor(post(urlPathEqualTo("/v1/responses")).willReturn(sse("""
            data: {"type":"response.output_item.added","item":{"id":"fc_1","type":"function_call","call_id":"call_1","name":"webSearch","arguments":"","status":"in_progress"}}

            data: {"type":"response.function_call_arguments.delta","item_id":"fc_1","delta":"{"}

            data: {"type":"response.completed","response":{"id":"resp-a","status":"completed"}}

            """)));

        LlmHarness service = harness(wm, tempDir);
        service.updateSettings(request(wm, "mock-model"));

        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> service.chat("what is new with Lutnick?"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("the tool 'webSearch'")
            .hasMessageContaining("not a complete JSON object")
            .hasMessageNotContaining("tool ''");

        verify(2, postRequestedFor(urlPathEqualTo("/v1/responses")));
    }

    /**
     * A tool switched off for one model is left out of {@code tools[]} and out of the
     * system prompt for that model, while another model of the same connection keeps it.
     */
    @Test
    void aToolSwitchedOffForOneModelIsNotOfferedToIt(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        stubFor(post(urlPathEqualTo("/v1/responses")).willReturn(sse(STREAM_COMPLETE)));

        LlmHarness service = harness(wm, tempDir);
        service.updateSettings(new SettingsRequest("custom", wm.getHttpBaseUrl() + "/v1",
            "dummy-key", "mock-model", 0.0));
        service.settings().addConnection(new ConnectionRequest(null, "Second", "custom",
            wm.getHttpBaseUrl() + "/v1", null, "mock-model",
            List.of("mock-model", "other-model"), null, null,
            Map.of("mock-model", new ModelSettings(null, null, null, null, null, null, null,
                Map.of("runShellCommand", false)))));
        service.settings().activateConnection("second");

        assertThat(service.chat("hello").content()).isEqualTo("OK");

        verify(postRequestedFor(urlPathEqualTo("/v1/responses"))
            .withRequestBody(notMatching(".*\"name\":\"runShellCommand\".*")));
        // The shell capability is not advertised in the prompt either.
        verify(postRequestedFor(urlPathEqualTo("/v1/responses"))
            .withRequestBody(notMatching(".*You can run shell commands.*")));

        // The other model of the same connection still gets the shell tool.
        service.settings().selectModel("other-model");
        assertThat(service.chat("hello").content()).isEqualTo("OK");
        verify(postRequestedFor(urlPathEqualTo("/v1/responses"))
            .withRequestBody(containing("\"name\":\"runShellCommand\"")));
    }

    /** The error a llama-server returns when the generated tool call arguments are `{`. */
    private static final String TRUNCATED_TOOL_CALL_ERROR = """
        {"error":{"code":500,"message":"Failed to parse tool call arguments as JSON: [json.exception.parse_error.101] parse error at line 1, column 2: syntax error while parsing object key - unexpected end of input; expected string literal","type":"server_error"}}
        """;
}
