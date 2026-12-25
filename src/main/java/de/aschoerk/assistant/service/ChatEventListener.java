package de.aschoerk.assistant.service;

import java.util.Map;

/**
 * Receives progress events while a streamed chat answer is produced.
 *
 * <p>Event types currently emitted by {@link ChatService#streamChat}:</p>
 * <ul>
 *   <li>{@code request}  – the exact request sent to the provider ({@code round}, {@code method},
 *       {@code url}, {@code headers} with the API key masked, {@code body})</li>
 *   <li>{@code response-meta} – HTTP status and selected headers of the provider's answer
 *       ({@code round}, {@code status}, {@code headers})</li>
 *   <li>{@code response-raw} – the provider's raw SSE text of one round
 *       ({@code round}, {@code text}, {@code truncated})</li>
 *   <li>{@code thinking} – a reasoning/thinking text delta ({@code text})</li>
 *   <li>{@code loop} – the reasoning of this round started repeating itself
 *       ({@code reason}, {@code words}, {@code streak}, {@code distinctRatio},
 *       {@code sample}); emitted at most once per round</li>
 *   <li>{@code loop-question} – the reasoning of the round repeated itself and the user is
 *       asked whether the model is to be told ({@code id}, {@code reason}, {@code words},
 *       {@code streak}, {@code distinctRatio}, {@code sample}, {@code timeoutSeconds});
 *       answer it with {@code POST /api/loop/{id}} and {@code {"decision":"NOTIFY"}} or
 *       {@code {"decision":"IGNORE"}}</li>
 *   <li>{@code delta}    – an answer text delta ({@code text})</li>
 *   <li>{@code tool-call}    – the model asked for a tool ({@code id}, {@code name}, {@code arguments})</li>
 *   <li>{@code tool-result}  – the tool finished ({@code id}, {@code name}, {@code ok},
 *       {@code durationMs}, {@code chars}, {@code result} preview, {@code truncated})</li>
 *   <li>{@code shell-approval} – the shell tool asks whether one part of a command may run
 *       without the timeout ({@code id}, {@code command}, {@code segment},
 *       {@code separator}, {@code prefix}, {@code prefixes}, {@code timeoutSeconds});
 *       answer it with {@code POST /api/shell/approvals/{id}}</li>
 *   <li>{@code steer} – a message the user queued with {@code POST /api/steer/{conversationId}}
 *       was taken into the running answer ({@code text}, {@code skipped} = tool calls of
 *       the round that were answered as not executed)</li>
 * </ul>
 */
@FunctionalInterface
public interface ChatEventListener {

    /** Does nothing; useful when only the final answer is needed. */
    ChatEventListener NOOP = (type, data) -> {
    };

    void onEvent(String type, Map<String, Object> data);

    /**
     * Whether the user can answer a question through this listener (the chat UI can, a
     * blocking API call cannot). Tools that need a decision fall back to a safe default
     * instead of waiting when this is {@code false}.
     */
    default boolean interactive() {
        return false;
    }
}
