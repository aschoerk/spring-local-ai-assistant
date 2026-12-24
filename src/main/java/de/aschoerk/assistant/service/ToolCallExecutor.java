package de.aschoerk.assistant.service;

import de.aschoerk.assistant.config.ModelSettings;
import de.aschoerk.assistant.tools.ToolInvocationContext;
import de.aschoerk.assistant.tools.WebSearchTools;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Runs the tools the model asks for, reports each call/result to the UI and appends the
 * {@code function_call_output} item to the conversation.
 */
final class ToolCallExecutor {

    /**
     * At most this many page fetches per answer. Each fetch can add tens of KB of text to
     * the context, so a per-turn budget is cheaper than any token optimisation.
     */
    private static final int MAX_FETCHES_PER_TURN = 3;

    /** Tool output shown in the UI; the model always receives the full result. */
    private static final int TOOL_PREVIEW_CHARS = 4000;

    private final ToolRegistry tools;

    ToolCallExecutor(ToolRegistry tools) {
        this.tools = tools;
    }

    /** Runs one tool, reports it to the UI and appends its result to the conversation. */
    void execute(ToolCallDraft draft, List<Map<String, Object>> input,
                 ChatEventListener listener, int[] fetchCalls, String conversationId,
                 List<ChatAnswer.ToolCallRecord> records) {
        execute(draft, input, listener, fetchCalls, conversationId, records, null);
    }

    /**
     * Runs one tool with the per-model settings in force. A tool the model has switched
     * off is refused here as well: the schema is not sent to the model, but a model that
     * calls it anyway (from an earlier round, or from habit) must not get it executed.
     */
    void execute(ToolCallDraft draft, List<Map<String, Object>> input,
                 ChatEventListener listener, int[] fetchCalls, String conversationId,
                 List<ChatAnswer.ToolCallRecord> records, ModelSettings settings) {
        String id = draft.resolvedId();
        String arguments = draft.arguments.isEmpty() ? "{}" : draft.arguments.toString();

        Map<String, Object> callEvent = new LinkedHashMap<>();
        callEvent.put("id", id);
        callEvent.put("name", draft.name);
        callEvent.put("arguments", Texts.abbreviate(arguments, 2000));
        listener.onEvent("tool-call", callEvent);

        long startNanos = System.nanoTime();
        boolean ok = true;
        String result;
        if (!tools.isEnabled(draft.name, settings)) {
            ok = false;
            result = "Tool '" + draft.name + "' is not available for this model.";
        } else if ("fetchUrl".equals(draft.name) && fetchCalls[0] >= MAX_FETCHES_PER_TURN) {
            ok = false;
            result = "Fetch budget for this answer is used up (" + MAX_FETCHES_PER_TURN
                + " pages). Answer with what you already have, search again for further pages, "
                + "or ask the user for a specific URL.";
        } else {
            if ("fetchUrl".equals(draft.name)) {
                fetchCalls[0]++;
            }
            try {
                // Tools that need to talk to the UI (the shell approval question) read the
                // listener from here; Spring AI cannot pass it as a tool argument. The
                // conversation id lets the attachment tools find the current chat's files.
                result = ToolInvocationContext.withConversation(conversationId,
                    () -> ToolInvocationContext.withListener(listener,
                        () -> tools.execute(draft.name, arguments)));
            } catch (RuntimeException | Error e) {
                ok = false;
                result = "Tool '" + draft.name + "' failed: " + Texts.rootMessage(e);
            }
            // A search that returned hits puts new pages in front of the model, so the
            // fetch budget starts over: the pages of the latest search are the ones worth
            // reading. A search without hits (or a failed one) grants nothing.
            if (ok && "webSearch".equals(draft.name) && WebSearchTools.hasResults(result)) {
                fetchCalls[0] = 0;
            }
        }
        String content = result == null ? "" : result;
        long durationMs = Texts.elapsedMillis(startNanos);

        Map<String, Object> resultEvent = new LinkedHashMap<>();
        resultEvent.put("id", id);
        resultEvent.put("name", draft.name);
        resultEvent.put("ok", ok);
        resultEvent.put("durationMs", durationMs);
        resultEvent.put("chars", content.length());
        resultEvent.put("result", Texts.abbreviate(content, TOOL_PREVIEW_CHARS));
        resultEvent.put("truncated", content.length() > TOOL_PREVIEW_CHARS);
        listener.onEvent("tool-result", resultEvent);

        if (records != null) {
            records.add(new ChatAnswer.ToolCallRecord(id, draft.name, arguments, content, ok, durationMs));
        }

        // The Responses API answers a function call with a function_call_output item.
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("type", "function_call_output");
        output.put("call_id", id);
        output.put("output", content);
        input.add(output);
    }
}
