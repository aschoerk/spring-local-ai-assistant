package de.aschoerk.assistant.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Recognises a tool call whose arguments were cut off mid-JSON, usually because the
 * generation ran into the output or context limit.
 *
 * <p>llama.cpp's server (and LM Studio, which embeds it) reports that in two ways. It
 * either fails the whole request with HTTP 500 ({@code Failed to parse tool call arguments
 * as JSON: ... unexpected end of input; expected string literal}), in which case nothing of
 * that round reaches the client; or it reports the response as {@code completed} and hands
 * the broken call back, in which case the arguments have to be checked before the tool is
 * run — otherwise the tool fails with a parse error of its own and the user sees
 * {@code Tool 'writeFile' failed: ...} instead of a retry.</p>
 */
final class MalformedToolCalls {

    /**
     * The stable part of the llama.cpp error. The surrounding JSON (code, type, the
     * nlohmann parse position) differs between versions.
     */
    private static final String MARKER = "Failed to parse tool call arguments";

    /** Strict: a second JSON value after the object means the arguments were not one call. */
    private static final ObjectMapper MAPPER = new ObjectMapper()
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private MalformedToolCalls() {
    }

    /**
     * The first tool call of the round whose arguments are not one complete JSON object,
     * or {@code null} when every call of the round can be run.
     */
    static ToolCallDraft unreadableCall(StreamRound round) {
        for (ToolCallDraft draft : round.toolCalls.values()) {
            if (!parses(draft.arguments.toString())) {
                return draft;
            }
        }
        return null;
    }

    /** True when the arguments are one complete JSON object; empty counts as {@code {}}. */
    static boolean parses(String arguments) {
        String json = arguments == null || arguments.isBlank() ? "{}" : arguments;
        try {
            return MAPPER.readTree(json).isObject();
        } catch (JsonProcessingException e) {
            return false;
        }
    }

    /** Short form of a broken call for the log line. */
    static String describe(ToolCallDraft call) {
        return (call.name == null || call.name.isBlank() ? "a tool call" : "tool '" + call.name + "'")
            + " with arguments " + Texts.abbreviate(call.arguments.toString(), 120);
    }

    /**
     * The message shown when a round handed back a tool call with broken arguments and
     * the retry did not help: which call, what it contained, and which knob turns it off.
     * A call whose name never arrived is named as such instead of as {@code ''}.
     */
    static String truncatedExplanation(String baseUrl, ToolCallDraft call) {
        String which = call.name == null || call.name.isBlank()
            ? "a tool call whose name never arrived"
            : "the tool '" + call.name + "'";
        return "The model at " + baseUrl + " asked for " + which
            + " with arguments that are not a complete JSON object: "
            + Texts.abbreviate(call.arguments.toString(), 200)
            + ". That happens when the generation runs into the server's output or context "
            + "limit and the tool call is cut off mid-JSON. Raise them on llama-server "
            + "(n_predict and the context size; in LM Studio \"Max tokens\" and the context "
            + "length), or disable tools the model does not need so the schemas leave room "
            + "for the answer.";
    }

    /** True when the provider refused the round because a generated tool call was unparsable. */
    static boolean reportedBy(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            String message = current.getMessage();
            if (message != null && message.contains(MARKER)) {
                return true;
            }
            if (current.getCause() == current) {
                break;
            }
        }
        return false;
    }

    /**
     * The message shown when the round still fails after the retry: what the server
     * complained about, what causes it, which knob turns it off, and the provider's own
     * words.
     */
    static String explanation(String baseUrl, Throwable failure) {
        return "The model server at " + baseUrl + " answered with an error instead of an answer: "
            + "the tool call the model generated could not be parsed because its arguments "
            + "were cut off mid-JSON. That happens when the generation runs into the server's "
            + "output or context limit. Raise them on llama-server (n_predict and the context "
            + "size; in LM Studio \"Max tokens\" and the context length), or disable tools the "
            + "model does not need so the schemas leave room for the answer. Provider said: "
            + Texts.abbreviate(Texts.rootMessage(failure), 300);
    }
}
