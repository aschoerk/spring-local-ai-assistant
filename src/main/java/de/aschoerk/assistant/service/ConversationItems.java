package de.aschoerk.assistant.service;

import de.aschoerk.assistant.history.AttachmentService;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds and trims the {@code input[]} items of a Responses request: assistant text,
 * echoed function calls, and the cutting of old tool outputs.
 */
final class ConversationItems {

    /**
     * Marks an output that was cut before. The marker is removed again before a second
     * cut, so repeated cuts always work on the full text instead of on the previous cut.
     */
    private static final String TRUNCATION_MARKER = "[... truncated, ";

    private ConversationItems() {
    }

    /**
     * An assistant message item, used to keep intermediate text in the conversation and
     * to replay the assistant turns of the history. The {@code type} field is required:
     * llama-server answers an item that carries only {@code role} and {@code content}
     * with HTTP 400 "Cannot determine type of 'item'".
     */
    static Map<String, Object> assistantTextItem(String text) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("type", "message");
        message.put("role", "assistant");
        message.put("content", List.of(Map.of("type", "output_text", "text", text)));
        return message;
    }

    /**
     * A user message item. When {@code images} is non-empty the content becomes a list of
     * parts — the text plus one {@code input_image} per image — so a multimodal model
     * actually sees the pictures instead of only their file names.
     */
    static Map<String, Object> userMessageItem(String text,
                                               List<AttachmentService.AttachmentImage> images) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("type", "message");
        message.put("role", "user");
        if (images == null || images.isEmpty()) {
            message.put("content", text);
            return message;
        }
        List<Map<String, Object>> parts = new ArrayList<>();
        if (text != null && !text.isBlank()) {
            parts.add(Map.of("type", "input_text", "text", text));
        }
        for (AttachmentService.AttachmentImage image : images) {
            parts.add(Map.of(
                "type", "input_image",
                "image_url", "data:" + image.mimeType() + ";base64," + image.base64()));
        }
        message.put("content", parts);
        return message;
    }

    /** Echoes one tool call back to the model as a {@code function_call} input item. */
    static Map<String, Object> functionCallItem(ToolCallDraft draft) {
        Map<String, Object> call = new LinkedHashMap<>();
        call.put("type", "function_call");
        call.put("call_id", draft.resolvedId());
        call.put("name", draft.name);
        call.put("arguments", draft.arguments.isEmpty() ? "{}" : draft.arguments.toString());
        return call;
    }

    /**
     * True when a reasoning item can be replayed as an input item. llama-server answers a
     * reasoning item whose {@code content} array is empty with HTTP 400 ({@code item
     * ['content'] is empty}, or {@code Cannot determine type of 'item'} when the summary
     * is empty as well), and it sends exactly such an item as the first, still
     * {@code in_progress} version of every reasoning item. An item that carries
     * {@code encrypted_content} is kept regardless: that is the form OpenAI returns with
     * {@code store: false}, where the content is empty by design and the encrypted blob is
     * the only replayable part.
     */
    static boolean replayableReasoning(Map<String, Object> item) {
        if (item.get("content") instanceof List<?> content && !content.isEmpty()) {
            return true;
        }
        return item.get("encrypted_content") instanceof String encrypted && !encrypted.isBlank();
    }

    /**
     * Replays a reasoning item of an earlier round. The item is passed through as the
     * provider returned it: with {@code store: false} its {@code encrypted_content} is
     * the only replayable form of the chain of thought, and the provider rejects a
     * reasoning item whose fields were altered. Callers check
     * {@link #replayableReasoning(Map)} first.
     */
    static Map<String, Object> reasoningItem(Map<String, Object> item) {
        return new LinkedHashMap<>(item);
    }

    /**
     * The output of a tool call that was not executed because the user steered the answer
     * in another direction. The call still has to be answered — an unanswered
     * {@code function_call} makes the next request invalid — so it gets an output saying
     * that it was skipped.
     */
    static Map<String, Object> skippedCallOutput(ToolCallDraft draft, String steer) {
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("type", "function_call_output");
        output.put("call_id", draft.resolvedId());
        output.put("output", "Not executed: the user interrupted this answer and said: " + steer);
        return output;
    }

    /** A stored tool call replayed as a {@code function_call} input item. */
    static Map<String, Object> functionCallItem(ChatAnswer.ToolCallRecord record) {
        Map<String, Object> call = new LinkedHashMap<>();
        call.put("type", "function_call");
        call.put("call_id", record.callId());
        call.put("name", record.name());
        call.put("arguments", record.arguments() == null || record.arguments().isBlank()
            ? "{}" : record.arguments());
        return call;
    }

    /** A stored tool result replayed as a {@code function_call_output} input item. */
    static Map<String, Object> functionCallOutputItem(ChatAnswer.ToolCallRecord record) {
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("type", "function_call_output");
        output.put("call_id", record.callId());
        output.put("output", record.result() == null ? "" : record.result());
        return output;
    }

    /**
     * Cuts a {@code function_call_output} down to {@code keepChars} characters, keeping the
     * first and last half and noting how much was dropped in between. A cut made before is
     * undone first, so the result is the same whether the output is cut once or three
     * times, and a cut to a smaller size never eats into the note of the previous one.
     *
     * @return the cut item, or {@code null} when the output already fits
     */
    static Map<String, Object> truncatedToolOutput(Map<String, Object> item, int keepChars) {
        if (!(item.get("output") instanceof String raw)) {
            return null;
        }
        String content = withoutPreviousCut(raw);
        if (content.length() <= keepChars) {
            return null;
        }
        int head = keepChars / 2;
        int tail = keepChars - head;
        int omitted = content.length() - head - tail;
        String truncated = content.substring(0, head)
            + "\n" + TRUNCATION_MARKER + omitted
            + " chars omitted — re-read a narrower line range if needed]"
            + content.substring(content.length() - tail);
        Map<String, Object> copy = new LinkedHashMap<>(item);
        copy.put("output", truncated);
        return copy;
    }

    /** The text of an output without the note a previous cut inserted. */
    private static String withoutPreviousCut(String content) {
        int start = content.indexOf(TRUNCATION_MARKER);
        if (start < 0) {
            return content;
        }
        int end = content.indexOf(']', start);
        if (end < 0) {
            return content;
        }
        int from = start > 0 && content.charAt(start - 1) == '\n' ? start - 1 : start;
        return content.substring(0, from) + content.substring(end + 1);
    }
}
