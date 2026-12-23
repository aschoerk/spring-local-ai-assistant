package de.aschoerk.assistant.service;

import de.aschoerk.assistant.config.AiSettings;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.client.ExchangeStrategies;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeoutException;

/**
 * Sends one {@code stream: true} Responses request and feeds its SSE payloads into a
 * {@link StreamRound}, reporting the request/response/raw traffic to the listener.
 */
final class ResponsesStreamClient {

    /** Raw provider stream kept for the browser log; longer answers are truncated. */
    private static final int RAW_RESPONSE_LIMIT = 200_000;

    private final ProviderHttp http;
    private final StreamEventParser parser;
    private final int streamIdleTimeoutSeconds;
    /**
     * Largest single SSE payload accepted. A generated image is delivered as one base64
     * event, which is far above WebClient's 256 KB default and made the stream fail with
     * {@code DataBufferLimitException}.
     */
    private final int maxBufferBytes;

    ResponsesStreamClient(ProviderHttp http, StreamEventParser parser, int streamIdleTimeoutSeconds,
                          int maxBufferBytes) {
        this.http = http;
        this.parser = parser;
        this.streamIdleTimeoutSeconds = streamIdleTimeoutSeconds;
        this.maxBufferBytes = maxBufferBytes > 0 ? maxBufferBytes : 32 * 1024 * 1024;
    }

    /** Sends one streaming round and forwards its events to the listener. */
    @SuppressWarnings("null")
    void post(ProviderEndpoint endpoint, AiSettings active,
              List<Map<String, Object>> input,
              List<Map<String, Object>> tools,
              StreamRound round, ChatEventListener listener, int step,
              String systemPrompt) {
        post(endpoint, active, input, tools, round, listener, step, systemPrompt, false);
    }

    /**
     * Sends one streaming round. When {@code imageGeneration} is set, the provider's
     * hosted {@code image_generation} tool is offered as well, so an image model can
     * actually produce pictures instead of only describing them.
     *
     * <p>The hosted tool is an OpenAI Responses feature. OpenRouter does not route it:
     * sending it makes the request fail with "No endpoints found that support tool use".
     * OpenRouter's image models (e.g. {@code google/gemini-2.5-flash-image}) produce
     * images natively, so no tool is needed there.</p>
     */
    @SuppressWarnings("null")
    void post(ProviderEndpoint endpoint, AiSettings active,
              List<Map<String, Object>> input,
              List<Map<String, Object>> tools,
              StreamRound round, ChatEventListener listener, int step,
              String systemPrompt, boolean imageGeneration) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", active.model());
        body.put("instructions", systemPrompt);
        body.put("input", input);
        body.put("stream", true);
        // Nothing is kept provider-side: every round carries the whole conversation, so no
        // previous_response_id is needed and no conversation data lingers at the provider.
        body.put("store", false);
        // With store=false the reasoning items are only replayable if the provider hands
        // out their encrypted form; without it the chain of thought of a round is lost
        // and the next round has to re-derive its plan.
        body.put("include", List.of("reasoning.encrypted_content"));
        // The temperature may be set per model; some models must not receive the parameter
        // at all, so it is left out instead of being sent with a placeholder value.
        if (active.sendsTemperature()) {
            body.put("temperature", active.effectiveTemperature());
        }
        // OpenRouter additionally reports the actual charge (including cache discounts).
        // The flag is OpenRouter-specific, so only send it there.
        if (http.isOpenRouter(endpoint.baseUrl())) {
            body.put("usage", Map.of("include", true));
        }
        List<Map<String, Object>> allTools = new ArrayList<>(tools);
        if (imageGeneration && !http.isOpenRouter(endpoint.baseUrl())) {
            allTools.add(Map.of("type", "image_generation"));
        }
        if (!allTools.isEmpty()) {
            body.put("tools", allTools);
            body.put("tool_choice", "auto");
        }

        // The exact request is reported to the UI so the browser-side communication log
        // can show what was really sent (URL, headers, system prompt, history, tools).
        Map<String, Object> requestEvent = new LinkedHashMap<>();
        requestEvent.put("round", step + 1);
        requestEvent.put("method", "POST");
        requestEvent.put("url", endpoint.baseUrl() + endpoint.responsesPath());
        requestEvent.put("headers", http.redactedHeaders(active, endpoint.baseUrl()));
        requestEvent.put("body", body);
        listener.onEvent("request", requestEvent);

        WebClient.Builder builder = WebClient.builder().baseUrl(Objects.requireNonNull(endpoint.baseUrl()))
            // The default 256 KB codec buffer is smaller than one base64 image event.
            .exchangeStrategies(ExchangeStrategies.builder()
                .codecs(c -> c.defaultCodecs().maxInMemorySize(maxBufferBytes))
                .build());
        if (active.hasApiKey()) {
            builder.defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + active.apiKey());
        }
        http.attributeApp(builder, endpoint.baseUrl());

        // The raw SSE payload of this round, reported to the log so the provider's actual
        // answer can be inspected (not just the text this client assembled from it).
        StringBuilder raw = new StringBuilder();

        try {
            // exchangeToFlux keeps the response status and headers, which are reported to
            // the log as well; bodyToFlux would drop them.
            builder.build().post()
                .uri(endpoint.responsesPath())
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.TEXT_EVENT_STREAM)
                .bodyValue(body)
                .exchangeToFlux(response -> {
                    if (response.statusCode().isError()) {
                        return response.bodyToMono(String.class)
                            .defaultIfEmpty("")
                            .flatMapMany(text -> Flux.error(new IllegalStateException(
                                "Provider answered HTTP " + response.statusCode().value()
                                    + ": " + Texts.abbreviate(text))));
                    }
                    if (!round.responseReported) {
                        round.responseReported = true;
                        Map<String, Object> responseEvent = new LinkedHashMap<>();
                        responseEvent.put("round", step + 1);
                        responseEvent.put("status", response.statusCode().value());
                        responseEvent.put("headers", ProviderHttp.responseHeaders(response.headers().asHttpHeaders()));
                        listener.onEvent("response-meta", responseEvent);
                    }
                    return response.bodyToFlux(String.class);
                })
                // Idle timeout, not a total one: it restarts with every chunk. Without it a
                // provider that stops sending makes the chat spin forever with no feedback.
                .timeout(Duration.ofSeconds(streamIdleTimeoutSeconds))
                .toIterable()
                .forEach(chunk -> {
                    if (raw.length() < RAW_RESPONSE_LIMIT) {
                        raw.append(chunk).append('\n');
                    }
                    parser.consume(chunk, round, listener);
                });
        } catch (RuntimeException e) {
            reportRawResponse(step, raw, listener);
            if (Texts.hasCause(e, TimeoutException.class)) {
                throw new IllegalStateException("The provider at " + active.baseUrl()
                    + " sent no data for " + streamIdleTimeoutSeconds + " s, so the request was "
                    + "aborted. Reasoning models may stay silent for a long time before the "
                    + "first token — increase AI_STREAM_IDLE_TIMEOUT_SECONDS if that is expected.", e);
            }
            throw new IllegalStateException(
                "Streaming request to " + active.baseUrl() + " failed: " + Texts.rootMessage(e), e);
        }

        reportRawResponse(step, raw, listener);

        if (!round.receivedAny) {
            throw new IllegalStateException("Provider at " + active.baseUrl()
                + " sent no streaming data — does it support the Responses API with \"stream\": true?");
        }
    }

    /** Reports the raw SSE text of one round to the log (truncated for very long answers). */
    private static void reportRawResponse(int step, StringBuilder raw, ChatEventListener listener) {
        if (raw.isEmpty()) {
            return;
        }
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("round", step + 1);
        event.put("text", raw.toString());
        event.put("truncated", raw.length() >= RAW_RESPONSE_LIMIT);
        listener.onEvent("response-raw", event);
    }
}
