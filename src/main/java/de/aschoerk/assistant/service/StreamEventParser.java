package de.aschoerk.assistant.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.util.Map;

/**
 * Parses the Server-Sent-Event payloads of the provider's Responses stream into a
 * {@link StreamRound}: answer text, reasoning, function calls and token usage.
 */
final class StreamEventParser {

    private static final Logger LOG = LoggerFactory.getLogger(StreamEventParser.class);

    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * Parses one Server-Sent-Event payload. The event name is not needed: every Responses
     * event repeats it in its {@code type} field.
     */
    void consume(String payload, StreamRound round, ChatEventListener listener) {
        if (payload == null) {
            return;
        }
        round.chunks++;
        String data = payload.strip();
        if (data.isEmpty() || "[DONE]".equals(data)) {
            return;
        }

        JsonNode node;
        try {
            node = mapper.readTree(data);
        } catch (Exception e) {
            LOG.debug("Ignoring non-JSON stream chunk: {}", Texts.abbreviate(data));
            return;
        }
        round.receivedAny = true;

        String type = node.path("type").asText("");
        switch (type) {
            case "error" -> throw new IllegalStateException(
                "Model error: " + Json.errorText(node.path("error")));
            case "response.failed" -> throw new IllegalStateException(
                "Model error: " + Json.errorText(node.path("response").path("error")));
            // Reasoning models stream their chain of thought separately from the answer.
            case "response.reasoning_summary_text.delta", "response.reasoning_text.delta" -> {
                String reasoning = node.path("delta").asText("");
                if (!reasoning.isEmpty()) {
                    listener.onEvent("thinking", Map.of("text", reasoning));
                }
            }
            case "response.output_text.delta" -> {
                String text = node.path("delta").asText("");
                if (!text.isEmpty()) {
                    round.text.append(text);
                    listener.onEvent("delta", Map.of("text", text));
                }
            }
            case "response.output_item.added" -> trackFunctionCall(
                node.path("output_index").asInt(round.toolCalls.size()), node.path("item"), false, round);
            case "response.function_call_arguments.delta" -> draftFor(
                    node.path("output_index").asInt(round.toolCalls.size()), round)
                .arguments.append(node.path("delta").asText(""));
            case "response.function_call_arguments.done" -> draftFor(
                    node.path("output_index").asInt(round.toolCalls.size()), round)
                .setArguments(node.path("arguments").asText(""));
            case "response.output_item.done" -> {
                JsonNode item = node.path("item");
                trackFunctionCall(node.path("output_index").asInt(round.toolCalls.size()),
                    item, true, round);
                trackReasoningItem(node.path("output_index").asInt(round.reasoningItems.size()),
                    item, round);
                // Images, audio and video arrive as finished output items.
                MediaItems.fromOutputItem(item, round);
            }
            // Audio is streamed as base64 deltas and assembled per round.
            case "response.output_audio.delta", "response.audio.delta" ->
                MediaItems.audioDelta(node, round);
            case "response.output_audio.done", "response.audio.done" -> round.flushAudio();
            case "response.completed", "response.incomplete" ->
                consumeFinalResponse(node.path("response"), round, listener);
            default -> {
                // response.created, response.in_progress, response.content_part.added and
                // unknown events carry nothing this client needs.
            }
        }

        JsonNode usage = node.path("usage");
        if (!usage.isObject()) {
            usage = node.path("response").path("usage");
        }
        consumeUsage(usage, round);
    }

    /**
     * Consumes token usage of one round. The Responses API reports
     * {@code input_tokens}/{@code output_tokens} with an
     * {@code input_tokens_details.cached_tokens} breakdown; the older
     * chat-completions spellings are still accepted for compatible servers.
     */
    private void consumeUsage(JsonNode usage, StreamRound round) {
        if (!usage.isObject()) {
            return;
        }
        Integer prompt = Json.intOrNull(usage.path("input_tokens"));
        if (prompt == null) {
            prompt = Json.intOrNull(usage.path("prompt_tokens"));
        }
        if (prompt != null) {
            round.promptTokens = prompt;
        }
        Integer completion = Json.intOrNull(usage.path("output_tokens"));
        if (completion == null) {
            completion = Json.intOrNull(usage.path("completion_tokens"));
        }
        if (completion != null) {
            round.completionTokens = completion;
        }
        Integer cacheRead = Json.intOrNull(usage.path("input_tokens_details").path("cached_tokens"));
        if (cacheRead == null) {
            cacheRead = Json.cacheReadTokens(usage);
        }
        if (cacheRead != null) {
            round.cacheReadTokens = cacheRead;
        }
        Integer cacheWrite = Json.intOrNull(usage.path("input_tokens_details").path("cache_write_tokens"));
        if (cacheWrite == null) {
            cacheWrite = Json.cacheWriteTokens(usage);
        }
        if (cacheWrite != null) {
            round.cacheWriteTokens = cacheWrite;
        }
        // OpenRouter: the exact charge for this call, cache discounts included.
        BigDecimal reported = Json.decimal(usage.path("cost"));
        if (reported != null) {
            round.providerCost = reported;
        }
    }

    /**
     * Fallback for providers that only send the final {@code response} object instead of
     * per-token events: pulls text and function calls out of its {@code output[]} array.
     */
    private void consumeFinalResponse(JsonNode response, StreamRound round, ChatEventListener listener) {
        if (!response.isObject()) {
            return;
        }
        String status = response.path("status").asText("");
        if (!status.isEmpty()) {
            round.finishReason = status;
        }
        if (!response.path("output").isArray()) {
            return;
        }
        StringBuilder fallbackText = new StringBuilder();
        int index = 0;
        for (JsonNode item : response.path("output")) {
            String itemType = item.path("type").asText("");
            if ("function_call".equals(itemType)) {
                trackFunctionCall(index, item, true, round);
            } else if ("reasoning".equals(itemType)) {
                trackReasoningItem(index, item, round);
            } else if ("message".equals(itemType)) {
                for (JsonNode part : item.path("content")) {
                    String piece = part.path("text").asText("");
                    if (!piece.isEmpty()) {
                        fallbackText.append(piece);
                    }
                }
            }
            // The final response repeats the media items that already streamed; the
            // round's de-duplication keeps them from being collected twice.
            MediaItems.fromOutputItem(item, round);
            index++;
        }
        round.flushAudio();
        // Only when the deltas never arrived, otherwise the text would be doubled.
        if (round.text.isEmpty() && fallbackText.length() > 0) {
            String text = fallbackText.toString();
            round.text.append(text);
            listener.onEvent("delta", Map.of("text", text));
        }
    }

    /** Records a {@code function_call} output item the provider announced (or finished). */
    private static void trackFunctionCall(int index, JsonNode item, boolean complete, StreamRound round) {
        if (!"function_call".equals(item.path("type").asText(""))) {
            return;
        }
        // "call_id" is what a function_call_output has to reference; "id" is the fallback.
        String callId = Texts.firstNonBlank(item.path("call_id").asText(""), item.path("id").asText(""));
        // A final response repeats the calls that already streamed as events, so look
        // them up by id instead of creating a second draft for the same call.
        ToolCallDraft draft = callId.isEmpty() ? null : findByCallId(callId, round);
        if (draft == null) {
            draft = draftFor(index, round);
        }
        if (!callId.isEmpty()) {
            draft.id = callId;
        }
        String name = item.path("name").asText("");
        if (!name.isEmpty()) {
            draft.name = name;
        }
        if (complete) {
            draft.setArguments(item.path("arguments").asText(""));
        }
    }

    /**
     * Records a {@code reasoning} output item as received, so the next round can replay
     * it. The item is kept verbatim: with {@code store: false} the provider returns the
     * chain of thought only as {@code encrypted_content}, and any field dropped here
     * would make the replay invalid.
     *
     * <p>The final {@code response} repeats the item that already streamed, so an item
     * with a known id replaces its earlier version instead of being added twice.</p>
     */
    private void trackReasoningItem(int index, JsonNode item, StreamRound round) {
        if (!"reasoning".equals(item.path("type").asText(""))) {
            return;
        }
        Map<String, Object> asMap;
        try {
            asMap = mapper.convertValue(item, new TypeReference<Map<String, Object>>() { });
        } catch (IllegalArgumentException e) {
            LOG.debug("Ignoring unreadable reasoning item: {}", e.toString());
            return;
        }
        String id = item.path("id").asText("");
        String key = id.isEmpty() ? "index-" + index : id;
        round.reasoningItems.put(key, asMap);
    }

    private static ToolCallDraft findByCallId(String callId, StreamRound round) {
        for (ToolCallDraft draft : round.toolCalls.values()) {
            if (callId.equals(draft.id)) {
                return draft;
            }
        }
        return null;
    }

    private static ToolCallDraft draftFor(int index, StreamRound round) {
        return round.toolCalls.computeIfAbsent(index, key -> new ToolCallDraft());
    }
}
