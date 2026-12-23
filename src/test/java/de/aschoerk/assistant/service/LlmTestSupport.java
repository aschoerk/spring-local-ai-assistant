package de.aschoerk.assistant.service;

import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.junit5.WireMockRuntimeInfo;
import de.aschoerk.assistant.config.AppProperties;
import de.aschoerk.assistant.history.AttachmentService;
import de.aschoerk.assistant.tools.AttachmentConverter;
import de.aschoerk.assistant.tools.AttachmentTools;
import de.aschoerk.assistant.tools.FileTools;
import de.aschoerk.assistant.tools.GitTools;
import de.aschoerk.assistant.tools.AngularTools;
import de.aschoerk.assistant.tools.MavenTools;
import de.aschoerk.assistant.tools.PlaywrightTools;
import de.aschoerk.assistant.tools.SearchTools;
import de.aschoerk.assistant.tools.ShellTools;
import de.aschoerk.assistant.tools.SystemTools;
import de.aschoerk.assistant.tools.WebFetchTools;
import de.aschoerk.assistant.tools.WebSearchTools;
import de.aschoerk.assistant.web.SettingsRequest;

import java.nio.file.Path;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;

/**
 * Shared fixtures for the WireMock-backed LLM service tests: provider payloads, a
 * {@link LlmHarness} wired against WireMock, and the request/SSE helpers.
 */
final class LlmTestSupport {

    private LlmTestSupport() {
    }

    /** A non-streaming Responses object answering "OK" with usage 1/1. */
    static final String RESPONSE_JSON = """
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
    static final String STREAM_COMPLETE = """
        data: {"type":"response.output_text.delta","output_index":0,"delta":"OK"}

        data: {"type":"response.completed","response":{"id":"resp-1","status":"completed","usage":{"input_tokens":1,"output_tokens":1,"total_tokens":2}}}

        """;

    /** A round with a reasoning delta followed by the answer "Hello". */
    static final String STREAM_THINKING_AND_ANSWER = """
        data: {"type":"response.reasoning_summary_text.delta","output_index":0,"delta":"thinking "}

        data: {"type":"response.output_text.delta","output_index":1,"delta":"Hel"}

        data: {"type":"response.output_text.delta","output_index":1,"delta":"lo"}

        data: {"type":"response.completed","response":{"id":"resp-2","status":"completed","usage":{"input_tokens":3,"output_tokens":2,"total_tokens":5}}}

        """;

    /** AppProperties pointed at WireMock, with the settings file inside the temp dir. */
    static AppProperties props(WireMockRuntimeInfo wm, Path tempDir) {
        AppProperties props = new AppProperties();
        // Keep the settings files inside the test temp dir so nothing leaks into the repo.
        props.getAi().setSettingsFile(tempDir.resolve("ai-settings.json").toString());
        props.setToolsSettingsFile(tempDir.resolve("tool-settings.json").toString());
        props.setHostId("testhost");
        props.getAi().setTestTimeoutSeconds(5);
        props.getAi().setBaseUrl(wm.getHttpBaseUrl() + "/v1");
        props.getAi().setApiKey("dummy-key");
        props.getAi().setModel("mock-model");
        // The real tools run in these tests: keep file/shell access inside the temp dir
        // and point web search at WireMock instead of a local SearXNG.
        props.setAllowedBasePath(tempDir.toString());
        props.getSearch().setBaseUrl(wm.getHttpBaseUrl());
        return props;
    }

    /** A harness wired against WireMock with the default test properties. */
    static LlmHarness harness(WireMockRuntimeInfo wm, Path tempDir) {
        return harness(props(wm, tempDir));
    }

    /** A harness over the given properties, with the real tools. */
    static LlmHarness harness(AppProperties props) {
        return new LlmHarness(
            props,
            new WebSearchTools(props),
            new WebFetchTools(props),
            new SystemTools(),
            new FileTools(props),
            new SearchTools(props),
            new GitTools(props),
            new MavenTools(props),
            new PlaywrightTools(props),
            new AngularTools(props),
            new ShellTools(props),
            new AttachmentTools(new AttachmentService(
                org.mockito.Mockito.mock(de.aschoerk.assistant.history.AttachmentRepository.class), props),
                new AttachmentConverter(props), props));
    }

    static SettingsRequest request(WireMockRuntimeInfo wm, String model) {
        return new SettingsRequest("custom", wm.getHttpBaseUrl() + "/v1", "dummy-key", model, 0.0);
    }

    /** WireMock response that looks like an OpenAI-compatible SSE stream. */
    static ResponseDefinitionBuilder sse(String body) {
        return aResponse().withHeader("Content-Type", "text/event-stream").withBody(body);
    }
}
